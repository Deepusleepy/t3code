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
import dev.deepu.fast.core.runtime.RouteState
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableJob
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

  private class Attempt(val job: CompletableJob) {
    @Volatile var session: SessionPort? = null
    @Volatile var fills: FillPort? = null
  }

  private val current = AtomicReference<Attempt?>(null)

  fun invalidate() {
    val old = current.exchange(null) ?: return
    old.job.cancel()
    old.session?.close()
    inactive()
  }

  override fun reconnect() {
    invalidate()
    wake()
  }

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
    val attempt = Attempt(Job(currentCoroutineContext().job))
    current.store(attempt)
    try {
      return kotlinx.coroutines.withContext(attempt.job) {
        val first = preferred
        val routes = state.value.routes.sortedBy { it.origin != first }
        for ((index, route) in routes.withIndex()) {
          ensureActive()
          val origin = requireNotNull(routeAddress(route.origin))
          val timeout = if (index < routes.lastIndex) 1500L else 15_000L
          val failed = try {
            val verified = withTimeoutOrNull(timeout) { auth.verify(origin) { current.load() === attempt } }
              ?: throw ConnectFailure(ConnectFailureKind.Unreachable)
            val connector = WireConnector(platform.sockets, origin, verified, scope, platform.elapsedMs, Liveness(openTimeoutMs = timeout))
            val session = connector.connect(ackWindow)
            attempt.session = session
            attempt.fills = HttpFillPort(verified, origin)
            ensureActive()
            mark(route.origin, RouteState.Active)
            session.ended.invokeOnCompletion {
              if (current.compareAndSet(attempt, null)) inactive()
            }
            remember(route.origin)
            return@withContext session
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
        }
        throw ConnectFailure(ConnectFailureKind.Unreachable)
      }
    } catch (cancelled: CancellationException) {
      attempt.session?.close()
      currentCoroutineContext().ensureActive()
      throw ConnectFailure(ConnectFailureKind.Unreachable)
    } finally {
      attempt.job.complete()
      if (attempt.session == null) current.compareAndSet(attempt, null)
    }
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
