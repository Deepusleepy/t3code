package dev.deepu.fast.core.engine

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

data class AheadLimits(
  /** How many threads of one host get a stored copy, the likeliest first. Fewer once the cache dropped one of them for lack of room. */
  val threads: Int = 12,
  val threadsMetered: Int = 3,
  /** The first places go to the threads that wait for the user and then the most recent, which is where most taps land. */
  val likely: Int = 5,
  /** How many of one host are read at the same time. It reads four side by side, so a tap still finds a free reader. */
  val atOnce: Int = 2,
  /** How old the copy of a thread at work gets before it is asked for again. */
  val workingMs: Long = 60_000,
  val workingMeteredMs: Long = 300_000,
  /** The same for a thread at rest, so the last few events of a run are one ask. */
  val restingMs: Long = 5_000,
  /** The least time between two asks about copies nothing says are old, beyond the likely ones. A host that was updated has every copy proven again, and this spreads that. */
  val proofMs: Long = 5_000,
  /** How long a thread whose read brought nothing is left alone. Each further one in a row doubles it, up to [longestRetryMs]. */
  val failedMs: Long = 60_000,
  val failedMeteredMs: Long = 600_000,
  /** The same when the user or the connection stopped the read. */
  val stoppedMs: Long = 2_000,
  val stoppedMeteredMs: Long = 30_000,
  val longestRetryMs: Long = 3_600_000,
  /** How long no thread of a host is asked for after a read of it brought nothing. Each further one in a row doubles it, up to [longestHostRestMs]. */
  val hostRestMs: Long = 3_000,
  val longestHostRestMs: Long = 60_000,
  /** How long after a touch only one thread is read at a time. */
  val quietMs: Long = 300,
  /** The least time between two looks through the list that found nothing to ask. */
  val lookMs: Long = 1_000,
  /** A read ends when less than [progressBytes] arrived for this long, and in any case after [longestReadMs]. */
  val giveUpMs: Long = 3_000,
  val giveUpMeteredMs: Long = 8_000,
  val progressBytes: Long = 4_096,
  val longestReadMs: Long = 25_000,
  val pressureMs: Long = 60_000,
)

/** What every engine of the process heeds when it reads ahead: the network, the last touch and the memory. */
@OptIn(ExperimentalAtomicApi::class)
internal class AheadLane(
  private val elapsedMs: () -> Long,
  val limits: AheadLimits = AheadLimits(),
  /** All bytes the app ever received, on any connection. One that never moves means the platform cannot tell. */
  val receivedBytes: () -> Long = { 0 },
) {
  private val closedUntilMs = AtomicLong(0)
  private val touchedUntilMs = AtomicLong(0)
  private val metered = AtomicBoolean(true)
  private val slow = AtomicBoolean(false)

  val isMetered: Boolean
    get() = metered.load()

  val isSlow: Boolean
    get() = slow.load()

  val conserveData: Boolean
    get() = metered.load() || slow.load()

  val threads: Int
    get() = when {
      slow.load() -> 0
      metered.load() -> limits.threadsMetered
      else -> limits.threads
    }

  val giveUpMs: Long
    get() = if (conserveData) limits.giveUpMeteredMs else limits.giveUpMs

  val failedMs: Long
    get() = if (conserveData) limits.failedMeteredMs else limits.failedMs

  val stoppedMs: Long
    get() = if (conserveData) limits.stoppedMeteredMs else limits.stoppedMs

  val workingMs: Long
    get() = if (conserveData) limits.workingMeteredMs else limits.workingMs

  fun metered(now: Boolean) = metered.store(now)

  fun slow(now: Boolean) = slow.store(now)

  fun touched() = touchedUntilMs.store(elapsedMs() + limits.quietMs)

  fun pressed() = closedUntilMs.store(elapsedMs() + limits.pressureMs)

  /** How long until reading may go on at all, or 0 when it may now. */
  fun closedMs(): Long = (closedUntilMs.load() - elapsedMs()).coerceAtLeast(0)

  /** How long until a second thread of one host may be read again, or 0 when no touch forbids it. */
  fun touchedMs(): Long = if (conserveData) 0 else (touchedUntilMs.load() - elapsedMs()).coerceAtLeast(0)

  /** How many threads of one host may be read now. */
  fun atOnce(): Int = if (conserveData || touchedMs() > 0) 1 else limits.atOnce
}
