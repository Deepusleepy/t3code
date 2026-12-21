package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Downgrade
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.WrongHost
import dev.deepu.fast.core.auth.kind
import dev.deepu.fast.core.auth.routeAddress
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.HostHandle
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.HostRoute
import dev.deepu.fast.core.runtime.RouteEdit
import dev.deepu.fast.core.runtime.RouteKind
import dev.deepu.fast.core.runtime.RouteState
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalAtomicApi::class)
internal class HostRoutes(
  registration: Registration,
  private val auth: SessionAuthority,
  private val store: UserStore,
  private val platform: CorePlatform,
  private val scope: CoroutineScope,
  private val wake: () -> Unit,
) : HostHandle, SessionConnector, FillPort {
  private val owner = registration.owner
  private val paired = registration.origin
  private fun row(origin: Origin) = HostRoute(origin.value, origin.kind, origin.value == paired)
  private val state = MutableStateFlow(HostModel(registration.routes.map { row(requireNotNull(routeAddress(it))) }, null))
  private val writes = Mutex()
  @Volatile private var preferred = registration.preferred
  override val model = state.asStateFlow()
  override val unauthorized get() = auth.unauthorized

  private class Attempt(val job: Job) {
    @Volatile var session: SessionPort? = null
    @Volatile var fills: FillPort? = null
  }

  private val current = AtomicReference<Attempt?>(null)

  override fun networkChanged() {
    val old = current.exchange(null) ?: return
    old.job.cancel()
    old.session?.close()
    inactive()
  }

  override fun reconnect() = wake()

  private fun inactive() {
    state.update { model ->
      if (model.activeOrigin == null) model
      else model.copy(activeOrigin = null, routes = model.routes.map { if (it.state == RouteState.Active) it.copy(state = RouteState.Standby) else it })
    }
  }

  override fun addRoute(address: String) = edit {
    val origin = routeAddress(address) ?: return@edit RouteEdit.InvalidAddress
    if (state.value.routes.any { it.origin == origin.value }) return@edit RouteEdit.Duplicate
    try {
      withTimeoutOrNull(5000) { auth.verify(origin) } ?: return@edit RouteEdit.Unreachable
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: WrongHost) {
      return@edit RouteEdit.WrongHost
    } catch (_: Downgrade) {
      return@edit RouteEdit.WouldDowngrade
    } catch (_: Exception) {
      return@edit RouteEdit.Unreachable
    }
    writes.withLock {
      val next = state.value.routes.map { it.origin } + origin.value
      store.saveRoutes(owner, next, preferred)
      state.update { it.copy(routes = it.routes + row(origin)) }
    }
    if (state.value.activeOrigin == null) reconnect()
    RouteEdit.Added
  }

  override fun removeRoute(origin: String) = edit {
    writes.withLock {
      val routes = state.value.routes.map { it.origin }
      if (origin !in routes) return@edit RouteEdit.Missing
      if (routes.size == 1) return@edit RouteEdit.LastRoute
      val next = routes - origin
      val winner = if (preferred == origin) next.first() else preferred
      store.saveRoutes(owner, next, winner)
      preferred = winner
      state.update { model -> model.copy(routes = model.routes.filterNot { it.origin == origin }) }
    }
    if (state.value.activeOrigin == null || state.value.activeOrigin == origin) reconnect()
    RouteEdit.Removed
  }

  private fun edit(block: suspend () -> RouteEdit) {
    while (true) {
      val old = state.value
      if (old.edit == RouteEdit.Checking) return
      if (state.compareAndSet(old, old.copy(edit = RouteEdit.Checking))) break
    }
    scope.launch {
      val result = try {
        block()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        platform.onError(failure)
        RouteEdit.StorageFailed
      }
      state.update { it.copy(edit = result) }
    }
  }

  override suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String {
    val fills = current.load()?.fills ?: throw FillFailed("No verified route")
    return fills.history(thread, cursor, optIns)
  }

  override suspend fun connect(ackWindow: Int): SessionPort {
    try {
      return coroutineScope {
        val attempt = Attempt(coroutineContext.job)
        current.store(attempt)
        try {
          open(attempt, ackWindow)
        } finally {
          if (attempt.session == null) current.compareAndSet(attempt, null)
        }
      }
    } catch (cancelled: CancellationException) {
      currentCoroutineContext().ensureActive()
      throw ConnectFailure(ConnectFailureKind.Unreachable)
    }
  }

  private class Won(val route: HostRoute, val origin: Origin, val verified: SessionAuthority.Verified, val session: SessionPort)

  private suspend fun open(attempt: Attempt, ackWindow: Int): SessionPort {
    val first = preferred
    val saved = state.value.routes
    val routes = if (saved.first().origin == first) saved else saved.sortedBy { it.origin != first }
    val won =
      if (routes.size == 1) {
        dial(attempt, routes[0], 15_000L, alternatives = false, ackWindow) ?: throw ConnectFailure(ConnectFailureKind.Unreachable)
      } else {
        race(attempt, routes, ackWindow)
      }
    val session = won.session
    attempt.session = session
    if (current.load() !== attempt) {
      session.close()
      throw ConnectFailure(ConnectFailureKind.Unreachable)
    }
    attempt.fills = HttpFillPort(won.verified, won.origin)
    mark(won.route.origin, RouteState.Active)
    val identityWatch =
      scope.launch {
        val info =
          try {
            session.info.await()
          } catch (_: Exception) {
            return@launch
          }
        if (info.environmentId != null && info.environmentId != owner.env.value) {
          mark(won.route.origin, RouteState.WrongHost)
          if (current.compareAndSet(attempt, null)) inactive()
          session.close()
        }
      }
    session.ended.invokeOnCompletion {
      identityWatch.cancel()
      if (current.compareAndSet(attempt, null)) inactive()
    }
    remember(won.route.origin)
    return session
  }

  private suspend fun race(attempt: Attempt, routes: List<HostRoute>, ackWindow: Int): Won = coroutineScope {
    val winner = CompletableDeferred<Won>()
    val jobs = ArrayList<Job>(routes.size)
    val unauthorized = AtomicReference<ConnectFailure?>(null)
    val launcher =
      launch {
        for ((index, route) in routes.withIndex()) {
          if (winner.isCompleted) break
          val timeout =
            when {
              index == routes.lastIndex -> 15_000L
              route.kind == RouteKind.Lan -> 300L
              else -> 1500L
            }
          val finished = CompletableDeferred<Unit>()
          val job =
            launch {
              try {
                val won = dial(attempt, route, timeout, alternatives = true, ackWindow)
                if (won != null && !winner.complete(won)) won.session.close()
              } catch (failure: ConnectFailure) {
                if (failure.kind == ConnectFailureKind.Unauthorized) unauthorized.store(failure)
              } finally {
                finished.complete(Unit)
              }
            }
          jobs += job
          if (index < routes.lastIndex) {
            val headStart = if (route.kind == RouteKind.Lan) LAN_HEAD_START_MS else OTHER_HEAD_START_MS
            withTimeoutOrNull(headStart) { finished.await() }
          }
        }
        for (job in jobs) job.join()
        if (!winner.isCompleted) winner.completeExceptionally(unauthorized.load() ?: ConnectFailure(ConnectFailureKind.Unreachable))
      }
    try {
      winner.await()
    } finally {
      launcher.cancel()
      for (job in jobs) job.cancel()
    }
  }

  private suspend fun dial(attempt: Attempt, route: HostRoute, timeout: Long, alternatives: Boolean, ackWindow: Int): Won? {
    currentCoroutineContext().ensureActive()
    val origin = requireNotNull(routeAddress(route.origin))
    val failed =
      try {
        val verified =
          auth.route(origin, alternatives = alternatives) {
            current.load() === attempt && state.value.routes.any { it.origin == route.origin }
          }
        val connector = WireConnector(platform.sockets, origin, verified, scope, platform.elapsedMs, Liveness(openTimeoutMs = timeout))
        val session =
          withTimeoutOrNull(timeout) { connector.connect(ackWindow) }
            ?: throw ConnectFailure(ConnectFailureKind.Unreachable)
        return Won(route, origin, verified, session)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: WrongHost) {
        RouteState.WrongHost
      } catch (_: Downgrade) {
        RouteState.Blocked
      } catch (failure: ConnectFailure) {
        if (failure.kind == ConnectFailureKind.Unauthorized) throw failure
        RouteState.Unreachable
      } catch (_: Exception) {
        RouteState.Unreachable
      }
    mark(route.origin, failed)
    return null
  }

  private companion object {
    const val LAN_HEAD_START_MS = 120L
    const val OTHER_HEAD_START_MS = 250L
  }

  private fun mark(origin: String, status: RouteState) {
    state.update { model ->
      model.copy(
        routes = model.routes.map { if (it.origin == origin) it.copy(state = status) else it },
        activeOrigin = if (status == RouteState.Active) origin else model.activeOrigin,
      )
    }
  }

  private fun remember(origin: String) {
    if (preferred == origin) return
    scope.launch {
      writes.withLock {
        val routes = state.value.routes.map { it.origin }
        if (origin !in routes) return@withLock
        preferred = origin
        try {
          store.saveRoutes(owner, routes, origin)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          platform.onError(failure)
        }
      }
    }
  }
}
