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

/**
 * One stream's owner: a mailbox, the subscription machine, and the effects the machine asks for.
 * Everything that touches the stream's state arrives as a message and runs in the owner's turn, so
 * nothing in it is shared. [M] is what the subclass adds to the stream's own messages. After the
 * messages of a turn the subclass publishes once.
 */
internal abstract class StreamActor<S : Any, V, M : Any>(protected val spec: StreamSpec<S, V>, protected val parts: EngineParts) : SubscriptionHost {
  private sealed interface Turn<out V, out M> {
    class Own<M>(val message: M) : Turn<Nothing, M>

    class Decoded<V>(val attempt: Long, val values: List<V>, val chars: Int) : Turn<V, Nothing>

    class Attach(val session: SessionPort, val epoch: Long, val info: ServerInfo?, val durable: Seq?) : Turn<Nothing, Nothing>

    data object Detach : Turn<Nothing, Nothing>

    class SessionLost(val epoch: Long) : Turn<Nothing, Nothing>

    class Info(val epoch: Long, val info: ServerInfo) : Turn<Nothing, Nothing>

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
  private class HeldAttach(val session: SessionPort, val epoch: Long, var info: ServerInfo?, val durable: Seq?)

  private var session: SessionPort? = null
  private var sessionEpoch = Subscription.NO_SESSION
  private var heldAttach: HeldAttach? = null
  private var lane: DecodeLane<V>? = null
  private var laneAttempt = NO_ATTEMPT
  private var deadlineAttempt = NO_ATTEMPT
  private var deadlineAtMs = 0L
  private var deadlineToken = 0L
  private var deadlineTimer: Job? = null
  private var retryTimer: Job? = null
  @Volatile private var live = false
  private var ending: M? = null

  /** For an owner that lost the race to exist and never got a message. */
  fun discard() {
    job.cancel()
  }

  /**
   * Asks for the stream on [session], on the calling thread when the owner is idle, so the subscribe
   * is on the wire before this returns. Never call it from the main thread. [durable] is the cursor
   * of the base on disk, [Seq.None] when there is none, or null when the owner tracks it itself.
   */
  fun attach(session: SessionPort, epoch: Long, info: ServerInfo?, durable: Seq? = null) {
    mailbox.deliverOffMain(Turn.Attach(session, epoch, info, durable))
  }

  fun detach() {
    mailbox.post(Turn.Detach)
  }

  fun sessionLost(epoch: Long) {
    mailbox.post(Turn.SessionLost(epoch))
  }

  fun serverInfo(epoch: Long, info: ServerInfo) {
    mailbox.post(Turn.Info(epoch, info))
  }

  /** False once the owner has stopped. The message then went to [undelivered]. */
  protected fun post(message: M): Boolean = mailbox.post(Turn.Own(message))

  /** As [post], but an idle owner handles [message] on the calling thread, which must not be the main thread. */
  protected fun deliverOffMain(message: M): Boolean = mailbox.deliverOffMain(Turn.Own(message))

  /** Posts [message] after [afterMs], unless the owner stopped first or the returned job was cancelled. */
  protected fun postLater(afterMs: Long, message: M): Job = later(afterMs, Turn.Own(message))

  /**
   * Runs [work] beside the turn and posts what it returns, or what [failed] makes of what it threw.
   * This is the only way an owner waits on a read or a fetch, so a turn never suspends and every
   * such wait ends as a message. The work means nothing once the owner is gone and ends with it.
   */
  protected fun fetch(failed: (Exception) -> M, work: suspend () -> M) {
    reads.launch {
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

  /**
   * While true, a session is not attached but held as one value: a newer attach replaces it, the
   * host's answer for its epoch fills it in, and its loss or a detach clears it. [releaseAttach]
   * attaches what is held once this turns false.
   */
  protected open val holdsAttach: Boolean
    get() = false

  /** Attaches the session [holdsAttach] kept, with the newest answer its host gave, if one is kept. Call it inside a turn. */
  protected fun releaseAttach() {
    val held = heldAttach ?: return
    heldAttach = null
    attachNow(held.session, held.epoch, held.info, held.durable)
  }

  /** A message of the subclass. It runs inside the turn, alone, and never waits. */
  protected abstract fun receive(message: M)

  /** Called once per turn with what the subscription collected in it. [inPlace]: the turn ran on the socket reader. */
  protected abstract fun turnEnded(changes: Changes, inPlace: Boolean)

  /** [message] will never be handled. Whoever waits on it is answered here, on any thread. */
  protected open fun undelivered(message: M, cause: Throwable?) = Unit

  /** [values] weighing [chars] of wire text reached the machine in this turn. */
  protected open fun received(values: List<V>, chars: Int) = Unit

  /**
   * Ends the owner with [message]: no later message runs, and [finish] gets it once this turn's
   * changes went through [turnEnded], so what the turn changed is written or sent before the end.
   */
  protected fun endAfterTurn(message: M) {
    ending = message
    mailbox.stop()
  }

  /** The last work of an owner [endAfterTurn] ended, inside its last turn. */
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

  /** Ends the owner after the message being handled. Its timers, reads and fetches end with it. */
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
      is Turn.Decoded -> {
        received(message.values, message.chars)
        subscription.values(message.attempt, message.values)
        if (message.attempt == laneAttempt) lane?.applied(message.chars)
      }
      is Turn.Own -> receive(message.message)
      is Turn.Attach ->
        if (holdsAttach) heldAttach = HeldAttach(message.session, message.epoch, message.info, message.durable)
        else attachNow(message.session, message.epoch, message.info, message.durable)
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
      is Turn.Info -> {
        heldAttach?.let { if (it.epoch == message.epoch) it.info = message.info }
        subscription.serverInfo(message.epoch, message.info)
      }
      is Turn.Undecodable -> subscription.undecodable(message.attempt, message.detail, message.form)
      is Turn.Overflowed -> subscription.overflow(message.attempt, message.pendingChars)
      is Turn.Ended -> subscription.ended(message.attempt, message.end)
      is Turn.DeadlineTick -> deadlineTick(message.token)
      is Turn.Retry -> subscription.retry(message.token)
    }
    val nowLive = subscription.isLive
    if (nowLive != live) live = nowLive
  }

  private fun attachNow(session: SessionPort, epoch: Long, info: ServerInfo?, durable: Seq?) {
    if (epoch != sessionEpoch) closeLane()
    this.session = session
    sessionEpoch = epoch
    durable?.let(subscription::durable)
    subscription.attach(epoch, info)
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
    val next = DecodeLane(spec.decoder(), parts.decodeScope, Output(attempt), parts.bounds.softPendingChars, parts.bounds.hardPendingChars)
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
