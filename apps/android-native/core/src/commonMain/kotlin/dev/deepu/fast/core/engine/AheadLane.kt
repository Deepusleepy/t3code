package dev.deepu.fast.core.engine

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

data class AheadLimits(
  /** How many threads of one host get a stored copy, the likeliest first. Bounded so they take at most about half of what the cache holds. */
  val threads: Int = 100,
  val threadsMetered: Int = 3,
  /** The first places go to the threads that wait for the user and then the most recent, which is where most taps land. */
  val likely: Int = 5,
  /** How many are read at the same time. The host reads four side by side, so a tap still finds a free reader. */
  val atOnce: Int = 2,
  /** How old the copy of a thread at work gets before it is asked for again, on screen and elsewhere. */
  val workingShownMs: Long = 20_000,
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
  val progressBytes: Long = 4_096,
  val longestReadMs: Long = 25_000,
  val pressureMs: Long = 60_000,
)

/** Shared by every engine of the process, so all hosts together read no more than [AheadLimits.atOnce] threads ahead. */
@OptIn(ExperimentalAtomicApi::class)
internal class AheadLane(
  private val elapsedMs: () -> Long,
  val limits: AheadLimits = AheadLimits(),
  /** All bytes the app ever received, on any connection. One that never moves means the platform cannot tell. */
  val receivedBytes: () -> Long = { 0 },
) {
  private val reading = AtomicInt(0)
  private val closedUntilMs = AtomicLong(0)
  private val touchedUntilMs = AtomicLong(0)
  private val metered = AtomicBoolean(true)

  val threads: Int
    get() = if (metered.load()) limits.threadsMetered else limits.threads

  val failedMs: Long
    get() = if (metered.load()) limits.failedMeteredMs else limits.failedMs

  val stoppedMs: Long
    get() = if (metered.load()) limits.stoppedMeteredMs else limits.stoppedMs

  fun workingMs(isShown: Boolean): Long = if (metered.load()) limits.workingMeteredMs else if (isShown) limits.workingShownMs else limits.workingMs

  fun metered(now: Boolean) = metered.store(now)

  fun touched() = touchedUntilMs.store(elapsedMs() + limits.quietMs)

  fun pressed() = closedUntilMs.store(elapsedMs() + limits.pressureMs)

  /** How long until [enter] can succeed, or 0 when it may now. */
  fun waitMs(): Long {
    val now = elapsedMs()
    val closed = closedUntilMs.load() - now
    return if (closed > 0) closed else if (reading.load() < atOnce(now)) 0 else if (isTouched(now)) touchedUntilMs.load() - now else BUSY_MS
  }

  fun enter(): Boolean {
    while (true) {
      if (waitMs() > 0) return false
      val held = reading.load()
      if (held < atOnce(elapsedMs()) && reading.compareAndSet(held, held + 1)) return true
    }
  }

  fun leave() {
    reading.addAndFetch(-1)
  }

  fun isTouched(now: Long = elapsedMs()): Boolean = !metered.load() && now < touchedUntilMs.load()

  private fun atOnce(now: Long): Int = if (metered.load() || isTouched(now)) 1 else limits.atOnce

  private companion object {
    const val BUSY_MS = 100L
  }
}
