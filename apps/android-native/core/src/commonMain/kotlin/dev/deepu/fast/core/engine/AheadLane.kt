package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

data class AheadLimits(
  val threads: Int = 5,
  val threadsMetered: Int = 3,
  /** How old the copy of a thread at work gets before it is asked for again. */
  val workingMs: Long = 60_000,
  val workingMeteredMs: Long = 300_000,
  /** The same for a thread at rest, so the last few events of a run are one ask. */
  val restingMs: Long = 5_000,
  /** How long a thread whose read brought nothing is left alone. Each further one in a row doubles it, up to [longestRetryMs]. */
  val failedMs: Long = 60_000,
  val failedMeteredMs: Long = 600_000,
  /** The same when the user or the connection stopped the read. */
  val stoppedMs: Long = 2_000,
  val stoppedMeteredMs: Long = 30_000,
  val longestRetryMs: Long = 3_600_000,
  /** How long after a touch nothing is asked. */
  val quietMs: Long = 1_000,
  /** The least time between two looks through the list that found nothing to ask. */
  val lookMs: Long = 1_000,
  /** A read ends when less than [progressBytes] arrived for this long, and in any case after [longestReadMs]. */
  val giveUpMs: Long = 3_000,
  val progressBytes: Long = 4_096,
  val longestReadMs: Long = 25_000,
  /** The rest after an answer, in multiples of the time it took, so host and phone spend at most half their time on this. */
  val restPerAnswer: Int = 1,
  val pressureMs: Long = 60_000,
)

/** Shared by every engine of the process: one thread is read ahead at a time, and none while the user touches the screen. */
@OptIn(ExperimentalAtomicApi::class)
internal class AheadLane(
  private val elapsedMs: () -> Long,
  val limits: AheadLimits = AheadLimits(),
  /** All bytes the app ever received, on any connection. One that never moves means the platform cannot tell. */
  val receivedBytes: () -> Long = { 0 },
) {
  private class Holder(val engine: Owner, val sinceMs: Long) {
    val sawTouch = AtomicBoolean(false)
  }

  private val holder = AtomicReference<Holder?>(null)
  private val closedUntilMs = AtomicLong(0)
  private val metered = AtomicBoolean(true)

  val threads: Int
    get() = if (metered.load()) limits.threadsMetered else limits.threads

  val workingMs: Long
    get() = if (metered.load()) limits.workingMeteredMs else limits.workingMs

  val failedMs: Long
    get() = if (metered.load()) limits.failedMeteredMs else limits.failedMs

  val stoppedMs: Long
    get() = if (metered.load()) limits.stoppedMeteredMs else limits.stoppedMs

  fun metered(now: Boolean) = metered.store(now)

  fun touched() = closeFor(limits.quietMs)

  fun pressed() = closeFor(limits.pressureMs)

  /** True for the first touch during a read of [engine]. */
  fun isFirstTouchOf(engine: Owner): Boolean = holder.load()?.let { it.engine == engine && it.sawTouch.compareAndSet(false, true) } == true

  /** How long until [enter] can succeed, or 0 when it may now. */
  fun waitMs(): Long {
    val closed = closedUntilMs.load() - elapsedMs()
    return if (closed > 0) closed else if (holder.load() != null) BUSY_MS else 0
  }

  fun enter(engine: Owner): Boolean = waitMs() == 0L && holder.compareAndSet(null, Holder(engine, elapsedMs()))

  fun leave(engine: Owner) {
    val held = holder.load()?.takeIf { it.engine == engine } ?: return
    closeFor((elapsedMs() - held.sinceMs) * limits.restPerAnswer)
    holder.compareAndSet(held, null)
  }

  private fun closeFor(ms: Long) {
    val until = elapsedMs() + ms
    while (true) {
      val current = closedUntilMs.load()
      if (current >= until || closedUntilMs.compareAndSet(current, until)) return
    }
  }

  private companion object {
    const val BUSY_MS = 100L
  }
}
