package dev.deepu.fast.core.engine

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.withTimeoutOrNull

internal interface LinkEvents {
  /** [session] carries requests from now on. What the host is becomes known with its info. */
  fun up(session: SessionPort)

  fun down(session: SessionPort)
}

/**
 * Keeps one session to the host. It dials until one opens, holds it, and checks it when something says it may be dead:
 * the return to the app, a touch, something sent, a long silence. A check that is not answered at once dials a spare
 * beside the held session, and whichever of the two answers first carries on alone.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class Link(
  private val connector: SessionConnector,
  private val bounds: EngineBounds,
  private val nowMs: () -> Long,
  private val scope: CoroutineScope,
  networkAvailable: Boolean,
  private val events: LinkEvents,
) {
  private sealed interface Dialled {
    class Opened(val session: SessionPort) : Dialled

    class Failed(val reason: String, val hostAnswered: Boolean) : Dialled

    data object Unauthorized : Dialled
  }

  private sealed interface Checked {
    data object Alive : Checked

    class Replaced(val session: SessionPort) : Checked

    data object Dead : Checked
  }

  private enum class News { Ended, Unauthorized, Proven, CheckAsked, Silent }

  private val published = MutableStateFlow<LinkState>(LinkState.Connecting)
  private val hurried = Channel<Unit>(Channel.CONFLATED)
  private val checks = Channel<Unit>(Channel.CONFLATED)
  private var job: Job? = null

  val state: StateFlow<LinkState> = published.asStateFlow()

  @Volatile var ackWindow: Lazy<Int> = lazyOf(1)
  @Volatile var networkAvailable = networkAvailable
    private set

  /** Whether the app is in front. Behind it the link checks nothing on its own and its tries grow far apart. */
  @Volatile var inFront = true

  /** Whether a thread of this host is on screen. An outage nobody watches is tried less often once it is long. */
  @Volatile var isWatched = false

  @Volatile private var networkBecameAvailable = false
  @Volatile private var held: SessionPort? = null
  @Volatile private var dialledAtMs = 0L
  @Volatile private var checkEvenWhileLoading = false
  private val touchPending = AtomicBoolean(false)
  private var answersInMs = 0L
  @Volatile private var unowned: SessionPort? = null

  val isRunning: Boolean
    get() = job?.isActive == true

  fun start() {
    if (isRunning) return
    job = scope.launch {
      try {
        run()
      } finally {
        unowned?.close()
        unowned = null
      }
    }
  }

  fun pause() {
    job?.cancel()
    job = null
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
    hurried.trySend(Unit)
  }

  /** The session may have died while nobody listened. Leaving ended every stream, so one that is loading now does not excuse a late answer. */
  fun checkAfterAbsence() {
    checkEvenWhileLoading = true
    checks.trySend(Unit)
  }

  /** Something was sent and its sender waits. */
  fun checkAfterSend() {
    checks.trySend(Unit)
  }

  /** The user acts, so what the screen says must be true now. Called for every touch, it does nothing while the host is being heard. */
  fun touched() {
    val session = held
    val now = nowMs()
    if (session == null) {
      if (now - dialledAtMs >= bounds.retryMs) hurried.trySend(Unit)
    } else if (now - session.heardAtMs >= bounds.touchQuietMs && touchPending.compareAndSet(expectedValue = false, newValue = true)) {
      checks.trySend(Unit)
    }
  }

  private suspend fun run() {
    var failures = 0
    var setbacks = 0
    var lostAtMs = nowMs()
    while (true) {
      if (!networkAvailable) {
        published.value = LinkState.Offline("no network", null)
        hurried.receive()
        while (!networkAvailable) hurried.receive()
        failures = 0
        setbacks = 0
        lostAtMs = nowMs()
        networkBecameAvailable = false
      }
      if (failures == 0) published.value = LinkState.Connecting
      dialledAtMs = nowMs()
      val reason: String
      var waitMs: Long
      when (val dialled = dial { true }) {
        Dialled.Unauthorized -> {
          published.value = LinkState.Unauthorized
          return
        }
        is Dialled.Failed -> {
          failures++
          if (dialled.hostAnswered) setbacks++
          reason = dialled.reason
          waitMs = if (dialled.hostAnswered) backoffMs(setbacks) else untilNextTryMs(failures, lostAtMs)
        }
        is Dialled.Opened -> {
          failures = 0
          hurried.tryReceive()
          networkBecameAvailable = false
          val upAtMs = nowMs()
          reason =
            hold(dialled.session) ?: run {
              published.value = LinkState.Unauthorized
              return
            }
          lostAtMs = nowMs()
          setbacks = if (lostAtMs - upAtMs >= bounds.healthyMs) 0 else setbacks + 1
          waitMs = backoffMs(setbacks)
        }
      }
      if (!networkAvailable) continue
      if (networkBecameAvailable) {
        networkBecameAvailable = false
        failures = 0
        setbacks = 0
        waitMs = 0
      }
      if (hurried.tryReceive().isSuccess) waitMs = 0
      published.value = LinkState.Offline(reason, waitMs)
      if (waitMs > 0) withTimeoutOrNull(waitMs) { hurried.receive() }
    }
  }

  private fun backoffMs(times: Int): Long = if (times == 0) 0 else minOf(bounds.connectBaseMs shl minOf(times - 1, 16), bounds.connectMaxMs)

  /** In front a try starts a fixed time after the last one started, so a host that comes back is found within that time however long it was away. */
  private fun untilNextTryMs(failures: Int, lostAtMs: Long): Long {
    if (!inFront) return backoffMs(failures)
    val now = nowMs()
    val everyMs =
      when {
        failures == 1 -> bounds.connectBaseMs
        isWatched || now - lostAtMs < bounds.longOutageMs -> bounds.retryMs
        else -> bounds.longOutageRetryMs
      }
    return (dialledAtMs + everyMs - now).coerceAtLeast(0)
  }

  private suspend fun dial(claim: () -> Boolean): Dialled =
    try {
      Dialled.Opened(connector.connect(ackWindow.value, claim).also { unowned = it })
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: ConnectFailure) {
      if (failure.kind == ConnectFailureKind.Unauthorized) Dialled.Unauthorized else Dialled.Failed("unreachable", failure.kind == ConnectFailureKind.Declined)
    } catch (failure: Exception) {
      Dialled.Failed(failure.message ?: "unreachable", hostAnswered = false)
    }

  /** Returns why no session is left, or null once the host refused the grant. */
  private suspend fun hold(first: SessionPort): String? {
    var session = first
    var proven = false
    var askedAtMs = nowMs()
    begin(session)
    try {
      while (true) {
        when (nextNews(session, proven)) {
          News.Ended -> return session.ended.await().reason
          News.Unauthorized -> return null
          News.Proven -> {
            proven = true
            if (session.info.isCancelled) return "the host did not prove who it is"
            answersInMs = nowMs() - askedAtMs
            published.value = LinkState.Online
          }
          News.Silent -> if (inFront && nowMs() - session.heardAtMs >= bounds.silentMs) checks.trySend(Unit)
          News.CheckAsked -> {
            val checked = check(session)
            touchPending.store(false)
            when (checked) {
              Checked.Alive -> Unit
              Checked.Dead -> {
                abandon(session)
                return "the host stopped answering"
              }
              is Checked.Replaced -> {
                abandon(session)
                session = checked.session
                proven = false
                askedAtMs = nowMs()
                begin(session)
              }
            }
          }
        }
      }
    } finally {
      finish(session)
    }
  }

  private fun begin(session: SessionPort) {
    held = session
    touchPending.store(false)
    unowned = null
    events.up(session)
  }

  private fun finish(session: SessionPort) {
    if (held !== session) return
    held = null
    session.close()
    events.down(session)
  }

  private fun abandon(session: SessionPort) {
    session.abandon()
    finish(session)
  }

  private suspend fun nextNews(session: SessionPort, proven: Boolean): News = select {
    session.ended.onJoin { News.Ended }
    connector.unauthorized?.let { refused -> refused.onJoin { News.Unauthorized } }
    if (!proven) session.info.onJoin { News.Proven }
    checks.onReceive { News.CheckAsked }
    if (inFront) onTimeout((session.heardAtMs + bounds.silentMs - nowMs()).coerceAtLeast(1)) { News.Silent }
  }

  private suspend fun check(session: SessionPort): Checked = coroutineScope {
    val afterAbsence = checkEvenWhileLoading
    checkEvenWhileLoading = false
    if (session.isLoading && !afterAbsence) return@coroutineScope if (session.probe(bounds.loadingProbeMs)) Checked.Alive else Checked.Dead
    val askedAtMs = nowMs()
    val answer = async { session.probe(bounds.probeMs).also { alive -> if (alive) answersInMs = nowMs() - askedAtMs } }
    val spareAfterMs = (2 * answersInMs).coerceIn(bounds.spareAfterMs, bounds.spareAfterMostMs)
    when (withTimeoutOrNull(spareAfterMs) { answer.await() }) {
      true -> return@coroutineScope Checked.Alive
      false -> return@coroutineScope Checked.Dead
      null -> Unit
    }
    val won = AtomicBoolean(false)
    val claim = { won.compareAndSet(expectedValue = false, newValue = true) }
    val spare = async { dial(claim) }
    val answered = select {
      spare.onJoin { false }
      answer.onAwait { it }
    }
    if (answered && claim()) {
      spare.cancel()
      return@coroutineScope Checked.Alive
    }
    if (answer.isCompleted && !answer.await()) {
      abandon(session)
      published.value = LinkState.Connecting
    }
    val dialled = spare.await()
    if (dialled is Dialled.Opened) {
      answer.cancel()
      Checked.Replaced(dialled.session)
    } else if (answer.await()) Checked.Alive else Checked.Dead
  }
}
