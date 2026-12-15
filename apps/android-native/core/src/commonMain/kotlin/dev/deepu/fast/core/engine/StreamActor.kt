package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.OptIn
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One stream's owner: a mailbox drained by a single coroutine, the subscription machine, and the
 * effects the machine asks for. Everything that touches the stream's state arrives as a message and
 * runs here, so nothing in it is shared. A turn drains what is queued and then lets the subclass
 * publish once.
 */
internal abstract class StreamActor<S : Any, V>(protected val spec: StreamSpec<S, V>, protected val parts: EngineParts) : SubscriptionHost {
  private class Attach(val session: SessionPort, val epoch: Long, val info: ServerInfo?)

  private data object Detach

  private class SessionLost(val epoch: Long)

  private class Info(val epoch: Long, val info: ServerInfo)

  private class Decoded<V>(val attempt: Long, val values: List<V>, val chars: Int)

  private class Undecodable(val attempt: Long, val detail: String, val form: OptIn?)

  private class Overflowed(val attempt: Long, val pendingChars: Long)

  private class Ended(val attempt: Long, val end: StreamEnd)

  private data object DeadlineTick

  private class Retry(val token: Long)

  private val job = SupervisorJob(parts.scope.coroutineContext[Job])
  protected val scope = CoroutineScope(parts.scope.coroutineContext + job + parts.dispatchers.owners)
  protected val subscription = Subscription(spec, this, parts.owner, parts.forms, parts.ids, parts.limits)
  private val mailbox = Channel<Any>(Channel.UNLIMITED)
  private var session: SessionPort? = null
  private var sessionEpoch = Subscription.NO_SESSION
  private var lane: DecodeLane<V>? = null
  private var laneAttempt = NO_ATTEMPT
  private var deadlineAttempt = NO_ATTEMPT
  private var deadlineAtMs = 0L
  private var deadlineTimer: Job? = null
  private var retryTimer: Job? = null

  fun start() {
    scope.launch { run() }
  }

  /** For an owner that lost the race to exist and was never started. */
  fun discard() {
    job.cancel()
  }

  fun attach(session: SessionPort, epoch: Long, info: ServerInfo?) {
    post(Attach(session, epoch, info))
  }

  fun detach() {
    post(Detach)
  }

  fun sessionLost(epoch: Long) {
    post(SessionLost(epoch))
  }

  fun serverInfo(epoch: Long, info: ServerInfo) {
    post(Info(epoch, info))
  }

  /** False once the owner has stopped. */
  protected fun post(message: Any): Boolean = mailbox.trySend(message).isSuccess

  /** A message of the subclass. It runs inside the turn, alone. */
  protected abstract suspend fun receive(message: Any)

  /** Called once per turn with the [Change] bits the subscription collected in it. */
  protected abstract fun turnEnded(changes: Int)

  /** [chars] of wire text reached the machine in this turn. */
  protected open fun received(chars: Int) = Unit

  /** Ends the actor after the turn that called it. */
  protected fun stop() {
    mailbox.close()
  }

  protected fun dropStream() {
    subscription.detach()
    closeLane()
  }

  private suspend fun run() {
    try {
      for (first in mailbox) {
        guarded(first)
        var drained = 1
        while (drained++ < MAX_TURN) guarded(mailbox.tryReceive().getOrNull() ?: break)
        try {
          turnEnded(subscription.takeChanges())
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          parts.onError(failure)
        }
      }
    } finally {
      closeLane()
      job.cancel()
    }
  }

  private suspend fun guarded(message: Any) {
    try {
      dispatch(message)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      parts.onError(failure)
    }
  }

  @Suppress("UNCHECKED_CAST")
  private suspend fun dispatch(message: Any) {
    when (message) {
      is Decoded<*> -> {
        received(message.chars)
        subscription.values(message.attempt, message.values as List<V>)
        if (message.attempt == laneAttempt) lane?.applied(message.chars)
      }
      is Attach -> {
        if (message.epoch != sessionEpoch) closeLane()
        session = message.session
        sessionEpoch = message.epoch
        subscription.attach(message.epoch, message.info)
      }
      Detach -> dropStream()
      is SessionLost -> {
        if (message.epoch == sessionEpoch) {
          session = null
          closeLane()
        }
        subscription.sessionLost(message.epoch)
      }
      is Info -> subscription.serverInfo(message.epoch, message.info)
      is Undecodable -> subscription.undecodable(message.attempt, message.detail, message.form)
      is Overflowed -> subscription.overflow(message.attempt, message.pendingChars)
      is Ended -> subscription.ended(message.attempt, message.end)
      DeadlineTick -> deadlineTick()
      is Retry -> subscription.retry(message.token)
      else -> receive(message)
    }
  }

  private fun closeLane() {
    lane?.close()
    lane = null
    laneAttempt = NO_ATTEMPT
  }

  private fun deadlineTick() {
    deadlineTimer = null
    val attempt = deadlineAttempt
    if (attempt == NO_ATTEMPT) return
    val left = deadlineAtMs - parts.nowMs()
    if (left > 0) {
      deadlineTimer = scope.launch { delay(left); post(DeadlineTick) }
    } else {
      deadlineAttempt = NO_ATTEMPT
      subscription.deadline(attempt)
    }
  }

  private inner class Output(private val attempt: Long) : LaneOutput<V> {
    override fun decoded(values: List<V>, chars: Int) {
      post(Decoded(attempt, values, chars))
    }

    override fun undecodable(detail: String, form: OptIn?) {
      post(Undecodable(attempt, detail, form))
    }

    override fun overflow(pendingChars: Long) {
      post(Overflowed(attempt, pendingChars))
    }

    override fun ended(end: StreamEnd) {
      post(Ended(attempt, end))
    }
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
    deadlineAtMs = parts.nowMs() + afterMs
    if (deadlineTimer == null) deadlineTimer = scope.launch { delay(afterMs); post(DeadlineTick) }
  }

  final override fun disarmDeadline() {
    deadlineAttempt = NO_ATTEMPT
  }

  final override fun retryLater(token: Long, afterMs: Long) {
    retryTimer?.cancel()
    retryTimer = scope.launch { delay(afterMs); post(Retry(token)) }
  }

  final override fun report(fault: StreamFault) = parts.faults.report(spec.key, fault)

  final override fun nowMs(): Long = parts.nowMs()

  private companion object {
    const val NO_ATTEMPT = 0L
    const val MAX_TURN = 64
  }
}
