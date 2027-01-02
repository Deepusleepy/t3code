package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptIn

/** Which stream of an environment something happened on. */
sealed interface StreamKey {
  data object Shell : StreamKey

  data class Thread(val id: ThreadId) : StreamKey
}

/** Everything a stream reports instead of hiding. None of these is applied to state. */
sealed interface StreamFault {
  /** A value the reducer refused. The cursor did not move and the state is no longer a base. */
  data class Rejected(val detail: String, val form: OptIn?) : StreamFault

  /** A chunk the codec could not read. Every value in it is lost, so the stream asks fresh. */
  class Undecodable(val detail: String, val form: OptIn?) : StreamFault {
    override fun toString() = "Undecodable(detail=$detail, form=$form)"
  }

  /** Replay arrived for a base that could not be proven. */
  data class BaseRefused(val mismatch: BaseMismatch) : StreamFault

  /** No completion marker within the progress deadline. */
  data object Stalled : StreamFault

  /** The host closed a stream that should stay open. */
  data object PrematureEnd : StreamFault

  data class Refused(val kind: RefusalKind, val detail: String) : StreamFault

  /** Decoded work outgrew its budget although credit was withheld. */
  class Overflow(val pendingBytes: Long) : StreamFault {
    override fun toString() = "Overflow(pendingBytes=$pendingBytes)"
  }

  /** A form faulted too often and is off for as long as the host stays on this build. */
  data class FormDisabled(val form: OptIn) : StreamFault

  /** The stream stopped retrying. A new session or a new lease starts it again. */
  class GaveUp(val reason: String) : StreamFault {
    override fun toString() = "GaveUp(reason=$reason)"
  }

  /** A reply for a request that is no longer the one outstanding. Dropped, never merged. */
  data class StaleFill(val cursor: String) : StreamFault

  class FillFailed(val reason: String) : StreamFault {
    override fun toString() = "FillFailed(reason=$reason)"
  }

  /** The list told of [listed] while the thread stood still at [held] and called itself current. It was asked for again. */
  data class FellBehind(val listed: Long, val held: Long) : StreamFault

  /** The state could not be turned into a cache entry. It stays in memory and nothing was written. */
  class StoreFailed(val reason: String) : StreamFault {
    override fun toString() = "StoreFailed(reason=$reason)"
  }
}

fun interface FaultSink {
  fun report(stream: StreamKey, fault: StreamFault)
}

enum class StaleReason {
  /** Nothing asks for this stream right now. */
  Paused,

  /** The stream is wanted and there is no session to ask on. */
  Offline,

  /** A fault ended the last attempt and another is on its way. */
  Retrying,

  /** The host sent something that could not be applied, so what is shown may miss it. A tap that needs the thread current asks for it whole again. */
  Diverged,
}

/** How far a view can be trusted. Only [Current] may back an action on live state. */
sealed interface Freshness {
  data object Syncing : Freshness

  data object Current : Freshness

  data class Stale(val reason: StaleReason) : Freshness

  data class Failed(val reason: String) : Freshness

  data object Forbidden : Freshness

  data object Deleted : Freshness
}

data class StreamLimits(
  /** How long an attempt may go without a part of a chunk before its marker. The reference client's shell completion timeout. */
  val progressMs: Long = 30_000,
  /** How long an attempt may go on arriving before its marker. */
  val longestMs: Long = 300_000,
  /** Rejected values tolerated per stream per session before a fresh resync, and after it before giving up. */
  val rejections: Int = 8,
  val projectionErrors: Int = 3,
  /** Attempts ended by a fault, without a healthy stretch between them, before the stream gives up. */
  val maxFaults: Int = 6,
  val retryBaseMs: Long = 250,
  val retryMaxMs: Long = 15_000,
  val healthyMs: Long = 60_000,
  /** Replay values one attempt may hold while its base is being proven. */
  val maxHeld: Int = 4_096,
)

internal class FaultLedger(private val limits: StreamLimits) {
  private var faults = 0
  private var healthySinceMs = UNHEALTHY
  private var projections = 0

  fun completed(nowMs: Long) {
    if (healthySinceMs == UNHEALTHY) healthySinceMs = nowMs
  }

  fun projectionError(): Int = ++projections

  fun nextDelayMs(nowMs: Long): Long {
    if (healthySinceMs != UNHEALTHY && nowMs - healthySinceMs >= limits.healthyMs) {
      faults = 0
      projections = 0
    }
    healthySinceMs = UNHEALTHY
    val earlier = faults++
    return when {
      earlier >= limits.maxFaults -> GIVE_UP
      earlier == 0 -> 0
      else -> minOf(limits.retryBaseMs shl minOf(earlier - 1, 16), limits.retryMaxMs)
    }
  }

  companion object {
    const val GIVE_UP = -1L
    private const val UNHEALTHY = Long.MIN_VALUE
  }
}
