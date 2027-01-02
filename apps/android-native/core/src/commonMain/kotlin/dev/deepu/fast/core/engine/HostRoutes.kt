package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Downgrade
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.WrongHost
import dev.deepu.fast.core.auth.kind
import dev.deepu.fast.core.auth.routeAddress
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.ConnectTunnel
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.cloud.reachableFromDevice
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.persist.connectOnly
import dev.deepu.fast.core.pulls.MAX_REPLY
import dev.deepu.fast.core.pulls.PullRequestDiffRequest
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.HostHandle
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.HostRoute
import dev.deepu.fast.core.runtime.RouteEdit
import dev.deepu.fast.core.runtime.RouteKind
import dev.deepu.fast.core.runtime.RouteState
import dev.deepu.fast.core.runtime.SessionModel
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalAtomicApi::class)
internal class HostRoutes(
  registration: Registration,
  private val auth: SessionAuthority,
  private val store: UserStore,
  private val platform: CorePlatform,
  private val scope: CoroutineScope,
  private val configMemory: ConfigMemory,
  private val wake: () -> Unit,
) : HostHandle, SessionConnector, FillPort {
  private val owner = registration.owner
  val connectOnly = registration.connectOnly
  private val credential = registration.credential
  @Volatile var tunnel: ConnectTunnel? = null
    private set

  fun savedRoutes() = buildList {
    if (!connectOnly) for (address in model.value.routes) {
      add(ConnectRoute(owner.env, checkNotNull(Origin.parse(address.origin)), Provenance.Direct, credential = credential))
    }
    tunnel?.let { add(it.route) }
  }

  suspend fun setTunnel(next: ConnectTunnel?) = writes.withLock {
    val old = tunnel
    withContext(NonCancellable) {
      store.selectConnect(owner, next?.marker, next?.route?.membership?.linkedAtMs, resumeOnly = next?.resumeOnly == true)
      tunnel = next
    }
    if (old != null && held.load()?.tunnel === old) networkChanged()
    if (held.load() == null && (next != null || !connectOnly)) reconnect()
  }

  private fun canonical(address: String) =
    if (address.any { it.code > 127 }) requireNotNull(Origin.parse(address)).value else address
  private val paired = canonical(registration.origin)
  private fun row(origin: Origin) = HostRoute(origin.value, origin.kind, origin.value == paired)
  private val state = MutableStateFlow(HostModel(registration.routes.mapNotNull { address ->
    routeAddress(address)?.takeIf { it.reachableFromDevice() }?.let(::row)
  }, null))
  private val writes = Mutex()
  @Volatile private var preferred = canonical(registration.preferred)
  override val model = state.asStateFlow()
  private val tunnelAuthorization = CompletableDeferred<SessionModel.SignedOut>()
  override val unauthorized get() = if (tunnel == null) auth.unauthorized else tunnelAuthorization
  val session get() = if (tunnel == null) auth.session else SessionModel.Renewing

  private class Attempt(val job: Job) {
    val winner = AtomicReference<Won?>(null)
    @Volatile var foundNobody = false
  }

  /** An address that refused [times] in a row and is left alone [untilMs], while the others are tried as often as ever. */
  private class Refusal(val times: Int, val untilMs: Long)

  private val refusals = MutableStateFlow(emptyMap<String, Refusal>())
  private val failover = AtomicBoolean(false)
  private val dialing = AtomicReference<Attempt?>(null)
  private val held = AtomicReference<Won?>(null)

  private fun isSaved(origin: Origin) = state.value.routes.any { it.origin == origin.value }

  private fun isCurrent(attempt: Attempt) = dialing.load() === attempt || held.load()?.attempt === attempt

  override fun insisted() {
    refusals.value = emptyMap()
  }

  override fun networkChanged() {
    insisted()
    dialing.exchange(null)?.job?.cancel()
    tunnel?.networkChanged()
    platform.http.evictIdle()
    val old = held.exchange(null) ?: return
    old.session.abandon()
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
    if (connectOnly) return@edit RouteEdit.InvalidAddress
    val origin = routeAddress(address)?.takeIf { it.reachableFromDevice() } ?: return@edit RouteEdit.InvalidAddress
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
      val winner = preferred.takeIf { it in next } ?: next.first()
      store.saveRoutes(owner, next, winner)
      preferred = winner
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
      val winner = preferred.takeIf { it in next } ?: next.first()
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

  fun activeHttp(session: SessionPort): Pair<Origin, HttpTransport>? {
    val winner = held.load()?.takeIf { it.session === session } ?: return null
    return winner.origin to HttpTransport { request ->
      check(held.load() === winner && !session.ended.isCompleted)
      require(request.url.startsWith(winner.origin.value + "/"))
      winner.execute(request).also { check(held.load() === winner && !session.ended.isCompleted) }
    }
  }

  suspend fun diff(request: PullRequestDiffRequest): String {
    val winner = checkNotNull(held.load())
    val response = winner.execute(request.post(winner.origin).copy(maxResponseBytes = MAX_REPLY.toLong()))
    check(response.code == 200 && held.load() === winner && !winner.session.ended.isCompleted)
    return response.body
  }

  override suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String {
    val won = held.load() ?: throw FillFailed("No route")
    return HttpFillPort(won, won.origin).history(thread, cursor, optIns)
  }

  override suspend fun connect(ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit, claim: () -> Boolean): SessionPort {
    var attempt: Attempt? = null
    try {
      return coroutineScope { open(Attempt(coroutineContext.job).also { attempt = it }, ackWindow, opened, claim) }
    } catch (cancelled: CancellationException) {
      attempt?.let(::giveUp)
      currentCoroutineContext().ensureActive()
      throw ConnectFailure(ConnectFailureKind.Unreachable)
    }
  }

  private fun giveUp(attempt: Attempt) {
    dialing.compareAndSet(attempt, null)
    val won = attempt.winner.load() ?: return
    won.session.close()
    if (held.compareAndSet(won, null)) inactive()
  }

  /** The first route whose host proved to be the paired one carries on. The others are closed, however far they came. */
  private suspend fun open(attempt: Attempt, ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit, claim: () -> Boolean): SessionPort {
    dialing.store(attempt)
    try {
      val first = preferred
      val path = tunnel
      val saved = state.value.routes
      val useTunnel = failover.exchange(false) && path != null
      if (connectOnly || saved.isEmpty() || useTunnel || path != null && auth.unauthorized.isCompleted) {
        if (path == null) throw ConnectFailure(ConnectFailureKind.Unreachable)
        dialTunnel(attempt, path, ackWindow, opened)
      } else if (saved.size == 1 && path == null) {
        dial(attempt, saved.single(), false, ackWindow, opened)
      } else {
        val now = platform.elapsedMs()
        val willing = saved.filter { route -> refusals.value[route.origin].let { it == null || it.untilMs <= now } }
        val ordered = willing.ifEmpty { saved }.sortedWith(compareBy({ it.state == RouteState.WrongHost }, { it.origin != first }))
        val early = path?.takeIf { it.first }
        val late = path?.takeIf { early == null }
        race(attempt, ordered, early, late, ackWindow, opened)
        if (attempt.winner.load() == null && early == null && late != null) dialTunnel(attempt, late, ackWindow, opened)
      }
      val won = attempt.winner.load() ?: throw ConnectFailure(if (attempt.foundNobody) ConnectFailureKind.Unreachable else ConnectFailureKind.Declined)
      currentCoroutineContext().ensureActive()
      if (dialing.load() !== attempt || won.session.ended.isCompleted || !valid(won) || !claim()) throw ConnectFailure(ConnectFailureKind.Unreachable)
      held.store(won)
      dialing.compareAndSet(attempt, null)
      refusals.update { it - won.origin.value }
      mark(won.origin.value, RouteState.Active)
      if (!valid(won)) throw ConnectFailure(ConnectFailureKind.Unreachable)
      auth.useTunnel((won.verified as? ConnectTunnel.Authority)?.scopes)
      if (won.tunnel == null) remember(won.origin.value)
      won.session.ended.invokeOnCompletion {
        if (held.compareAndSet(won, null)) inactive()
      }
      return won.session
    } catch (failure: Throwable) {
      giveUp(attempt)
      throw failure
    }
  }

  private inner class Won(val attempt: Attempt, val origin: Origin, val verified: SessionAuthority.Verified, val session: SessionPort, val tunnel: ConnectTunnel? = null) : HttpTransport {
    override suspend fun execute(request: HttpRequest) =
      try {
        verified.execute(request)
      } catch (failure: ConnectFailure) {
        if ((failure.kind == ConnectFailureKind.RouteRefused || failure.kind == ConnectFailureKind.Unauthorized) && tunnel == null && this@HostRoutes.tunnel != null && held.load() === this && failover.compareAndSet(false, true)) {
          reconnect()
        }
        throw failure
      }
  }

  private fun valid(won: Won) = if (won.tunnel == null) isSaved(won.origin) else tunnel === won.tunnel

  private suspend fun dialTunnel(attempt: Attempt, path: ConnectTunnel, ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit): Boolean {
    var pending: SessionPort? = null
    try {
      val won = untilOpen { isOpen ->
        val verified = path.authority { isCurrent(attempt) && tunnel === path }
        val origin = verified.origin
        val connector = WireConnector(platform.sockets, origin, verified, scope, platform.elapsedMs, configMemory = configMemory)
        suspend fun connect(send: ((StreamAsk) -> Unit) -> Unit) =
          connector.connect(ackWindow, { ask -> isOpen(); send(ask) }, { tunnel === path }).also { pending = it }
        val session = verified.preload()?.open(opened, ::connect) ?: connect(opened)
        Won(attempt, origin, verified, session, path)
      }
      if (won != null && !won.session.ended.isCompleted && tunnel === path && attempt.winner.compareAndSet(null, won)) {
        pending = null
        return true
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
    } finally {
      pending?.close()
    }
    attempt.foundNobody = true
    return false
  }

  private suspend fun race(
    attempt: Attempt,
    routes: List<HostRoute>,
    early: ConnectTunnel?,
    late: ConnectTunnel?,
    ackWindow: Int,
    opened: (ask: (StreamAsk) -> Unit) -> Unit,
  ) = coroutineScope {
    val ready = CompletableDeferred<Unit>()
    val refused = AtomicBoolean(false)
    val launcher = launch {
      coroutineScope {
        if (early != null) {
          val job = launch { if (dialTunnel(attempt, early, ackWindow, opened)) ready.complete(Unit) }
          withTimeoutOrNull(OTHER_HEAD_START_MS) { job.join() }
        }
        for ((index, route) in routes.withIndex()) {
          if (ready.isCompleted) break
          val job = launch {
            try {
              if (dial(attempt, route, true, ackWindow, opened)) ready.complete(Unit)
            } catch (failure: ConnectFailure) {
              if (failure.kind != ConnectFailureKind.RouteRefused && !(failure.kind == ConnectFailureKind.Unauthorized && tunnel != null)) throw failure
              refused.store(true)
            }
          }
          if (index < routes.lastIndex || late != null) {
            val headStart = if (route.kind == RouteKind.Lan) LAN_HEAD_START_MS else OTHER_HEAD_START_MS
            withTimeoutOrNull(headStart) { job.join() }
          }
        }
        if (late != null && !ready.isCompleted) {
          launch { if (dialTunnel(attempt, late, ackWindow, opened)) ready.complete(Unit) }
        }
      }
      if (refused.load() && tunnel == null && attempt.winner.load() == null && isCurrent(attempt)) auth.grantRefused()
      ready.complete(Unit)
    }
    ready.await()
    launcher.cancel()
  }

  /** Null when no socket opened in time. Once one is open its session watches over the rest, for as long as the host is heard. */
  private suspend fun <T : Any> untilOpen(dial: suspend (isOpen: () -> Unit) -> T): T? = coroutineScope {
    val open = CompletableDeferred<Unit>()
    val dialled = async { dial { open.complete(Unit) } }
    val inTime = withTimeoutOrNull(OPEN_MS) {
      select {
        open.onJoin {}
        dialled.onJoin {}
      }
    }
    if (inTime == null) dialled.cancelAndJoin()
    if (dialled.isCancelled) null else dialled.await()
  }

  private suspend fun dial(attempt: Attempt, route: HostRoute, alternatives: Boolean, ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit): Boolean {
    val origin = requireNotNull(routeAddress(route.origin))
    var pending: SessionPort? = null
    val failed =
      try {
        val won = untilOpen { isOpen ->
          val verified = auth.route(origin, alternatives, hasTunnel = { tunnel != null }) {
            val winner = attempt.winner.load()
            isCurrent(attempt) && (winner == null || winner.origin == origin) && isSaved(origin)
          }
          val session =
            WireConnector(platform.sockets, origin, verified, scope, platform.elapsedMs, configMemory = configMemory)
              .connect(
                ackWindow,
                opened = { ask ->
                  isOpen()
                  if (route.state != RouteState.WrongHost) opened(ask)
                },
                claim = { true },
              )
          pending = session
          Won(attempt, origin, verified, session)
        }
        if (won != null) {
          if (!isSaved(origin)) {
            attempt.foundNobody = true
            return false
          }
          if (won.session.ended.isCompleted || !attempt.winner.compareAndSet(null, won)) return false
          pending = null
          return true
        }
        attempt.foundNobody = true
        RouteState.Unreachable
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: WrongHost) {
        RouteState.WrongHost
      } catch (_: WireFault) {
        RouteState.WrongHost
      } catch (_: Downgrade) {
        RouteState.Blocked
      } catch (failure: ConnectFailure) {
        when (failure.kind) {
          ConnectFailureKind.Unreachable -> attempt.foundNobody = true
          ConnectFailureKind.Declined ->
            refusals.update { known ->
              val times = (known[route.origin]?.times ?: 0) + 1
              known + (route.origin to Refusal(times, platform.elapsedMs() + platform.bounds.backoffMs(times)))
            }
          ConnectFailureKind.RouteRefused, ConnectFailureKind.Unauthorized -> throw failure
        }
        RouteState.Unreachable
      } catch (_: Exception) {
        attempt.foundNobody = true
        RouteState.Unreachable
      } finally {
        pending?.close()
      }
    if (held.load()?.origin != origin) mark(route.origin, failed)
    return false
  }

  private companion object {
    const val OPEN_MS = 15_000L
    const val LAN_HEAD_START_MS = 120L
    const val OTHER_HEAD_START_MS = 250L
  }

  private fun mark(origin: String, status: RouteState) {
    state.update { model ->
      model.copy(
        routes =
          model.routes.map {
            when {
              it.origin == origin -> it.copy(state = status)
              status == RouteState.Active && it.state == RouteState.Active -> it.copy(state = RouteState.Standby)
              else -> it
            }
          },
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
