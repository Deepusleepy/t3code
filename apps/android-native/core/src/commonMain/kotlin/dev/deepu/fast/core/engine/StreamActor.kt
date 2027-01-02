package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Seq
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal abstract class StreamActor<S : Any, V, M : Any>(protected val spec: StreamSpec<S, V>, protected val parts: EngineParts) : SubscriptionHost {
  private sealed interface Turn<out V, out M> {
    class Own<M>(val message: M) : Turn<Nothing, M>

    class Decoded<V>(val attempt: Long, val values: List<V>, val chars: Int) : Turn<V, Nothing>

    class Attach(val session: SessionPort, val epoch: Long, val info: ServerInfo, val durable: ResumeCursor?) : Turn<Nothing, Nothing>

    data object Detach : Turn<Nothing, Nothing>

    class SessionLost(val epoch: Long) : Turn<Nothing, Nothing>

    class Ask(val ask: (StreamAsk) -> Unit, val durable: ResumeCursor?) : Turn<Nothing, Nothing>

    class Doubted(val epoch: Long, val isDoubted: Boolean) : Turn<Nothing, Nothing>

    class Undecodable(val attempt: Long, val detail: String, val form: OptIn?) : Turn<Nothing, Nothing>

    class Overflowed(val attempt: Long, val pendingChars: Long) : Turn<Nothing, Nothing>

    class Ended(val attempt: Long, val end: StreamEnd) : Turn<Nothing, Nothing>

    class DeadlineTick(val token: Long) : Turn<Nothing, Nothing>

    class Retry(val token: Long) : Turn<Nothing, Nothing>
  }

  private val job = SupervisorJob(parts.scope.coroutineContext[Job])
  protected val actorScope = CoroutineScope(parts.scope.coroutineContext + job + parts.dispatchers.owners)
  private val scope = actorScope

  private val reads = CoroutineScope(scope.coroutineContext + parts.dispatchers.decode)
  private val backgroundReads = CoroutineScope(scope.coroutineContext + parts.dispatchers.background)
  protected val subscription = Subscription(spec, this, parts.owner, parts.forms, parts.ids, parts.limits)
  private val mailbox =
    object : Mailbox<Turn<V, M>>(scope, parts.onError) {
      override fun handle(message: Turn<V, M>) = dispatch(message)

      override fun turnEnded(inPlace: Boolean) {
        try {
          turnEnded(subscription.takeChanges(), inPlace)
        } finally {
          ending?.let { last ->
            ending = null
            end(last)
          }
        }
      }

      override fun undelivered(message: Turn<V, M>, cause: Throwable?) {
        if (message is Turn.Own) this@StreamActor.undelivered(message.message, cause)
      }
    }

  private var session: SessionPort? = null
  protected val activeSession: SessionPort?
    get() = session
  private var sessionEpoch = Subscription.NO_SESSION
  private var heldAttach: Turn.Attach? = null
  private var heldAsk: Turn.Ask? = null
  private var lane: DecodeLane<V>? = null
  private var laneAttempt = NO_ATTEMPT
  private var deadlineAttempt = NO_ATTEMPT
  private var deadlineAtMs = 0L
  private var deadlineToken = 0L
  private var deadlineTimer: Job? = null
  private var retryTimer: Job? = null
  @Volatile private var live = false

  /** See [Subscription.servedOn]. */
  @Volatile var servedOn = Subscription.NO_SESSION
    private set
  private var ending: M? = null

  fun discard() {
    job.cancel()
  }

  fun attach(session: SessionPort, epoch: Long, info: ServerInfo, durable: ResumeCursor? = null) {
    mailbox.deliverOffMain(Turn.Attach(session, epoch, info, durable))
  }

  fun detach() {
    mailbox.post(Turn.Detach)
  }

  fun sessionLost(epoch: Long) {
    mailbox.post(Turn.SessionLost(epoch))
  }

  /** A socket opened whose host is not known yet. What this stream would ask it goes out now, and is taken over once it is attached. */
  fun askAhead(ask: (StreamAsk) -> Unit, durable: ResumeCursor? = null) {
    mailbox.post(Turn.Ask(ask, durable))
  }

  fun doubted(epoch: Long, isDoubted: Boolean) {
    mailbox.post(Turn.Doubted(epoch, isDoubted))
  }

  fun post(message: M): Boolean = mailbox.post(Turn.Own(message))

  protected fun deliverOffMain(message: M): Boolean = mailbox.deliverOffMain(Turn.Own(message))

  protected fun postLater(afterMs: Long, message: M): Job = later(afterMs, Turn.Own(message))

  protected open val preferBackgroundDecode: Boolean
    get() = false

  protected fun fetch(failed: (Exception) -> M, work: suspend () -> M) {
    (if (preferBackgroundDecode) backgroundReads else reads).launch {
      val message =
        try {
          work()
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          failed(failure)
        }
      post(message)
    }
  }

  protected open val holdsAttach: Boolean
    get() = false

  protected fun releaseAttach() {
    heldAsk?.let(::askNow)
    heldAsk = null
    val held = heldAttach ?: return
    heldAttach = null
    attachNow(held)
  }

  protected abstract fun receive(message: M)

  protected abstract fun turnEnded(changes: Changes, inPlace: Boolean)

  protected open fun undelivered(message: M, cause: Throwable?) = Unit

  protected open fun received(values: List<V>, chars: Int) = Unit

  protected open fun onAttached() = Unit

  protected fun endAfterTurn(message: M) {
    ending = message
    mailbox.stop()
  }

  protected open fun finish(message: M) = Unit

  private fun end(last: M) {
    try {
      finish(last)
    } catch (failure: Throwable) {
      parts.onError(failure)
      undelivered(last, failure)
    } finally {
      stop()
    }
  }

  protected fun stop() {
    closeLane()
    mailbox.stop()
    job.cancel()
  }

  protected fun dropStream() {
    subscription.detach()
    closeLane()
  }

  private fun dispatch(message: Turn<V, M>) {
    when (message) {
      is Turn.Decoded -> if (subscription.isOn(message.attempt)) {
        received(message.values, message.chars)
        subscription.values(message.attempt, message.values)
        if (message.attempt == laneAttempt) lane?.applied(message.chars)
      }
      is Turn.Own -> receive(message.message)
      is Turn.Attach -> if (holdsAttach) heldAttach = message else attachNow(message)
      Turn.Detach -> {
        heldAttach = null
        dropStream()
      }
      is Turn.SessionLost -> {
        if (heldAttach?.epoch == message.epoch) heldAttach = null
        if (message.epoch == sessionEpoch) {
          session = null
          closeLane()
        }
        subscription.sessionLost(message.epoch)
      }
      is Turn.Ask -> if (holdsAttach) heldAsk = message else askNow(message)
      is Turn.Doubted -> if (message.epoch == sessionEpoch) subscription.isDoubted = message.isDoubted
      is Turn.Undecodable -> subscription.undecodable(message.attempt, message.detail, message.form)
      is Turn.Overflowed -> subscription.overflow(message.attempt, message.pendingChars)
      is Turn.Ended -> subscription.ended(message.attempt, message.end)
      is Turn.DeadlineTick -> deadlineTick(message.token)
      is Turn.Retry -> subscription.retry(message.token)
    }
    val nowLive = subscription.isLive
    if (nowLive != live) live = nowLive
    val nowServedOn = subscription.servedOn
    if (nowServedOn != servedOn) {
      servedOn = nowServedOn
      if (nowServedOn != Subscription.NO_SESSION) parts.toEngine(EngineMessage.Served)
    }
  }

  private fun askNow(turn: Turn.Ask) {
    turn.durable?.let { subscription.durable(it.seq, it.log) }
    subscription.nextPayload()?.let { turn.ask(StreamAsk(spec.tag, it)) }
  }

  private fun attachNow(turn: Turn.Attach) {
    if (turn.epoch != sessionEpoch) closeLane()
    session = turn.session
    sessionEpoch = turn.epoch
    turn.durable?.let { subscription.durable(it.seq, it.log) }
    onAttached()
    subscription.attach(turn.epoch, turn.info)
  }

  private fun later(afterMs: Long, message: Turn<V, M>): Job =
    scope.launch {
      delay(afterMs)
      mailbox.deliverOffMain(message)
    }

  private fun closeLane() {
    lane?.close()
    lane = null
    laneAttempt = NO_ATTEMPT
  }

  private fun deadlineTick(token: Long) {
    if (token != deadlineToken) return
    deadlineTimer = null
    val attempt = deadlineAttempt
    if (attempt == NO_ATTEMPT) return
    val left = deadlineAtMs - parts.elapsedMs()
    if (left > 0) {
      val next = ++deadlineToken
      deadlineTimer = later(left, Turn.DeadlineTick(next))
    } else {
      deadlineAttempt = NO_ATTEMPT
      subscription.deadline(attempt)
    }
  }

  private inner class Output(private val attempt: Long) : LaneOutput<V> {
    override fun decoded(values: List<V>, chars: Int) {
      val message = Turn.Decoded(attempt, values, chars)
      if (canDrainInPlace(values, chars)) mailbox.deliverOffMain(message) else mailbox.post(message)
    }

    override fun undecodable(detail: String, form: OptIn?) {
      mailbox.post(Turn.Undecodable(attempt, detail, form))
    }

    override fun overflow(pendingChars: Long) {
      mailbox.post(Turn.Overflowed(attempt, pendingChars))
    }

    override fun ended(end: StreamEnd) {
      mailbox.post(Turn.Ended(attempt, end))
    }
  }

  private fun canDrainInPlace(values: List<V>, chars: Int): Boolean {
    if (!live || chars > DecodeLane.INLINE_CHARS || values.isEmpty() || values.size > INLINE_DRAIN_VALUES) return false
    for (index in values.indices) if (!spec.isFastDelta(values[index])) return false
    return true
  }

  final override fun subscribe(attempt: Long, payload: String): StreamHandle {
    closeLane()
    val decodeScope = if (preferBackgroundDecode) parts.backgroundDecodeScope else parts.decodeScope
    val next = DecodeLane(spec.decoder(), decodeScope, Output(attempt), parts.bounds.softPendingChars, parts.bounds.hardPendingChars)
    lane = next
    laneAttempt = attempt
    val handle = checkNotNull(session) { "subscribe without a session" }.subscribe(spec.tag, payload, next)
    next.bind(handle)
    return handle
  }

  final override fun armDeadline(attempt: Long, afterMs: Long) {
    deadlineAttempt = attempt
    deadlineAtMs = parts.elapsedMs() + afterMs
    if (deadlineTimer == null) {
      val token = ++deadlineToken
      deadlineTimer = later(afterMs, Turn.DeadlineTick(token))
    }
  }

  final override fun disarmDeadline() {
    deadlineAttempt = NO_ATTEMPT
    deadlineToken++
    deadlineTimer?.cancel()
    deadlineTimer = null
  }

  final override fun retryLater(token: Long, afterMs: Long) {
    retryTimer?.cancel()
    retryTimer = later(afterMs, Turn.Retry(token))
  }

  final override fun report(fault: StreamFault) = parts.faults.report(spec.key, fault)

  final override fun nowMs(): Long = parts.nowMs()

  final override fun elapsedMs(): Long = parts.elapsedMs()

  private companion object {
    const val NO_ATTEMPT = 0L
    const val INLINE_DRAIN_VALUES = 4
  }
}
