package dev.deepu.fast.core.engine

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

internal interface LinkEvents {
  /** A socket to the host opened. What the engine will want first may already be asked for through [ask]. */
  fun opening(ask: (StreamAsk) -> Unit)

  /** [session] is on the paired host and carries requests from now on. */
  fun up(session: SessionPort)

  /** Whether [session], which still carries requests, may be dead. */
  fun doubted(session: SessionPort, isDoubted: Boolean)

  fun down(session: SessionPort)
}

/**
 * Keeps one session to the host. It dials until one is there, holds it, and checks it when something says it may be dead: the
 * return to the app, a touch, something sent, a long silence. A check that gets no answer proves nothing, since a slow network
 * looks the same. It only makes the link dial a spare beside the held session and takes back the word "online". The held one
 * goes when a spare proved itself first, when it ended, or after a long silence.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class Link(
  private val connector: SessionConnector,
  private val bounds: EngineBounds,
  private val nowMs: () -> Long,
  private val scope: CoroutineScope,
  networkAvailable: Boolean,
  private val events: LinkEvents,
  metered: () -> Boolean = { false },
) {
  private sealed interface Dialled {
    class Opened(val session: SessionPort) : Dialled

    class Failed(val reason: String, val hostAnswered: Boolean) : Dialled

    data object Unauthorized : Dialled
  }

  private sealed interface Found {
    class Another(val session: SessionPort) : Found

    data object Same : Found

    data object Unauthorized : Found
  }

  /** Asks whether [session] is alive. What it was carrying when asked goes before the answer, and [patienceMs] allows for it. */
  private class Check(val session: SessionPort, val patienceMs: Long) {
    val heardBeforeMs = session.heardAtMs
  }

  private sealed interface Watched {
    data object Ended : Watched

    data object Unauthorized : Watched

    class Asked(val check: Check) : Watched

    data object Silent : Watched
  }

  private enum class News { Answered, Gone, Dialled, Unauthorized, Doubt, Dial }

  private val published = MutableStateFlow<LinkState>(LinkState.Connecting)
  private val hurried = Channel<Unit>(Channel.CONFLATED)
  private val checks = Channel<Check>(Channel.CONFLATED)
  private val pace = RetryPace(bounds, nowMs, metered)
  private var job: Job? = null

  val state: StateFlow<LinkState> = published.asStateFlow()

  @Volatile var ackWindow: Lazy<Int> = lazyOf(1)
  @Volatile var networkAvailable = networkAvailable
    private set

  /** Whether the app is in front. Behind it the link checks nothing on its own and its tries grow far apart. */
  @Volatile var inFront = true

  /** Whether a thread of this host is on screen. Only then does a touch look for a lost host. */
  @Volatile var isWatched = false

  @Volatile private var networkBecameAvailable = false
  @Volatile private var held: SessionPort? = null
  private val touchPending = AtomicBoolean(false)
  private var heldSinceMs = 0L
  private var answersInMs = 0L
  @Volatile private var unowned: SessionPort? = null

  val isRunning: Boolean
    get() = job?.isActive == true

  fun start() {
    if (isRunning) return
    val before = job
    job = scope.launch {
      before?.join()
      connector.insisted()
      pace.startOver()
      try {
        run()
      } finally {
        held?.let(::finish)
        unowned?.close()
        unowned = null
      }
    }
  }

  fun pause() {
    job?.cancel()
    if (published.value != LinkState.Unauthorized) published.value = LinkState.Offline("paused in the background", null)
  }

  fun setNetwork(available: Boolean) {
    val changed = networkAvailable != available
    networkAvailable = available
    if (available) networkBecameAvailable = true
    if (changed || available) {
      connector.networkChanged()
      hurried.trySend(Unit)
    }
  }

  fun hurry() {
    connector.insisted()
    hurried.trySend(Unit)
  }

  /** The session may have died while nobody listened, or something was sent and its sender waits. */
  fun check() {
    val session = held ?: return
    checks.trySend(Check(session, session.extraPatienceMs))
  }

  /**
   * The user acts, so what the screen says must be true now. Called for every touch, it does nothing while the host is being
   * heard. While something loads, silence may only mean that the network is slow, and another session would start the load over.
   */
  fun touched() {
    val session = held
    val now = nowMs()
    if (session == null) {
      if (isWatched && !pace.isHostsWait && now - pace.dialledAtMs >= bounds.retryMs) hurried.trySend(Unit)
    } else if (now - session.heardAtMs >= bounds.touchQuietMs && !session.isLoading && touchPending.compareAndSet(expectedValue = false, newValue = true)) {
      check()
    }
  }

  private suspend fun run() {
    var check: Check? = null
    var reason = "not connected yet"
    while (true) {
      when (val found = seek(check, reason)) {
        Found.Unauthorized -> {
          published.value = LinkState.Unauthorized
          return
        }
        Found.Same -> touchPending.store(false)
        is Found.Another -> begin(found.session)
      }
      val session = checkNotNull(held)
      check =
        when (val watched = watch(session)) {
          Watched.Ended -> {
            reason = session.ended.await().reason
            lose(session)
            null
          }
          Watched.Unauthorized -> {
            published.value = LinkState.Unauthorized
            return
          }
          is Watched.Asked -> watched.check
          Watched.Silent -> Check(session, session.extraPatienceMs)
        }
    }
  }

  private suspend fun watch(session: SessionPort): Watched {
    while (true) {
      val news = select {
        session.ended.onJoin { Watched.Ended }
        connector.unauthorized?.onJoin { Watched.Unauthorized }
        checks.onReceive { Watched.Asked(it) }
        if (inFront) onTimeout((session.heardAtMs + bounds.silentMs - nowMs()).coerceAtLeast(1)) { Watched.Silent }
      }
      when (news) {
        is Watched.Asked -> if (news.check.session === session) return news
        Watched.Silent -> if (inFront && nowMs() - session.heardAtMs >= bounds.silentMs) return news
        else -> return news
      }
    }
  }

  private fun begin(session: SessionPort) {
    held?.let(::abandon)
    pace.startOver()
    heldSinceMs = nowMs()
    answersInMs = session.firstAnswerMs
    held = session
    unowned = null
    touchPending.store(false)
    hurried.tryReceive()
    networkBecameAvailable = false
    published.value = LinkState.Online
    events.up(session)
  }

  private fun lose(session: SessionPort) {
    pace.lost(nowMs() - heldSinceMs)
    finish(session)
  }

  private fun finish(session: SessionPort) {
    held = null
    session.close()
    events.down(session)
  }

  private fun abandon(session: SessionPort) {
    session.abandon()
    finish(session)
  }

  /** Dials until a session is there. The one [check] is about, if any, stays held meanwhile and ends the search by answering first. */
  private suspend fun seek(check: Check?, lostFor: String): Found = coroutineScope { search(check, lostFor) }

  private suspend fun CoroutineScope.search(check: Check?, lostFor: String): Found {
    val askedAtMs = nowMs()
    var old = check?.session
    val answer = old?.let { asked -> async { asked.probe(Long.MAX_VALUE) } }
    val patienceMs = check?.patienceMs ?: 0
    val doubtAtMs = askedAtMs + (3 * answersInMs).coerceIn(bounds.probeMs, bounds.probeMostMs)
    val giveUpAtMs = askedAtMs + bounds.giveUpMs + patienceMs
    var isDoubted = false
    var reason = lostFor
    var spare: Deferred<Dialled>? = null
    var isClaimed = AtomicBoolean(false)
    var dialAtMs = askedAtMs + if (old == null) nextTryMs() else (2 * answersInMs).coerceIn(bounds.spareAfterMs, bounds.spareAfterMostMs) + patienceMs
    if (dialAtMs > askedAtMs && old == null) published.value = LinkState.Offline(reason, dialAtMs - askedAtMs)
    while (true) {
      if (old == null && spare == null && !networkAvailable) {
        published.value = LinkState.Offline("no network", null)
        while (!networkAvailable) hurried.receive()
        dialAtMs = nowMs() + nextTryMs()
      }
      val news = select {
        answer?.takeIf { old != null }?.onAwait { answered -> if (answered) News.Answered else News.Gone }
        connector.unauthorized?.onJoin { News.Unauthorized }
        spare?.onJoin { News.Dialled }
        if (spare == null) {
          hurried.onReceive { News.Dial }
          if (networkAvailable) onTimeout((dialAtMs - nowMs()).coerceAtLeast(0)) { News.Dial }
        }
        if (old != null) onTimeout(((if (isDoubted) giveUpAtMs else doubtAtMs) - nowMs()).coerceAtLeast(0)) { if (isDoubted) News.Gone else News.Doubt }
      }
      when (news) {
        News.Answered -> {
          val session = checkNotNull(old)
          if (isClaimed.compareAndSet(expectedValue = false, newValue = true)) {
            if (patienceMs == 0L && askedAtMs - checkNotNull(check).heardBeforeMs >= bounds.touchQuietMs) answersInMs = nowMs() - askedAtMs
            pace.recovered()
            if (isDoubted) {
              published.value = LinkState.Online
              events.doubted(session, false)
            }
            spare?.cancel()
            return Found.Same
          }
          val dialled = checkNotNull(spare).await()
          return if (dialled is Dialled.Opened) Found.Another(dialled.session) else Found.Same
        }
        News.Gone -> {
          val session = checkNotNull(old)
          old = null
          pace.lost(nowMs() - heldSinceMs)
          abandon(session)
          published.value = LinkState.Connecting
          if (spare == null) dialAtMs = nowMs() + nextTryMs()
        }
        News.Doubt -> {
          isDoubted = true
          published.value = if (pace.isFailing) LinkState.Offline(reason, (dialAtMs - nowMs()).coerceAtLeast(0)) else LinkState.Connecting
          events.doubted(checkNotNull(old), true)
        }
        News.Unauthorized -> {
          spare?.cancel()
          answer?.cancel()
          return Found.Unauthorized
        }
        News.Dial -> if (networkAvailable) {
          if (old == null && !pace.isFailing) published.value = LinkState.Connecting
          pace.dialled()
          val claim = AtomicBoolean(false)
          isClaimed = claim
          spare = async { dial { claim.compareAndSet(expectedValue = false, newValue = true) } }
        }
        News.Dialled -> {
          val dialled = checkNotNull(spare).await()
          spare = null
          when (dialled) {
            Dialled.Unauthorized -> {
              answer?.cancel()
              return Found.Unauthorized
            }
            is Dialled.Opened -> {
              answer?.cancel()
              return Found.Another(dialled.session)
            }
            is Dialled.Failed -> {
              pace.failed(dialled.hostAnswered)
              reason = dialled.reason
              val waitMs = if (hurried.tryReceive().isSuccess) 0 else nextTryMs()
              dialAtMs = nowMs() + waitMs
              if (old == null || isDoubted) published.value = LinkState.Offline(reason, waitMs)
            }
          }
        }
      }
    }
  }

  private fun nextTryMs(): Long {
    if (networkBecameAvailable && networkAvailable) {
      networkBecameAvailable = false
      pace.newNetwork()
    }
    return pace.waitMs(inFront)
  }

  private suspend fun dial(claim: () -> Boolean): Dialled =
    try {
      Dialled.Opened(connector.connect(ackWindow.value, events::opening, claim).also { unowned = it })
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: ConnectFailure) {
      if (failure.kind == ConnectFailureKind.Unauthorized) Dialled.Unauthorized else Dialled.Failed("unreachable", failure.kind == ConnectFailureKind.Declined)
    } catch (failure: Exception) {
      Dialled.Failed(failure.message ?: "unreachable", hostAnswered = false)
    }
}
