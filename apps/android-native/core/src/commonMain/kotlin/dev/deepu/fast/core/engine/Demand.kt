package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.runtime.Residents
import dev.deepu.fast.core.runtime.Usage
import dev.deepu.fast.core.runtime.Verdict

/** How much a thread is wanted. Reconciling these against what is resident is the engine's only scheduler. */
enum class DemandLevel {
  /** Leased from touch-down. Always resident and subscribed. */
  Foreground,

  /** Viewed a moment ago. Resident for a few minutes and subscribed while the app is in front. */
  Retained,

  /**
   * A message into one of its runs is waiting to learn whether that run is still active. Resident
   * and subscribed with no screen open, for as long as the message waits.
   */
  Awaited,

  /** Read quietly so its stored copy is current before the user opens it. Leaves as soon as it caught up, so it never counts against the others. */
  Ahead,
}

internal class Resident(val thread: ThreadId, val level: DemandLevel, val idleSinceMs: Long, val bytes: Long)

internal class DemandPlan(
  val evict: List<ThreadId>,
  /** A thread on screen that should give up far pages, and what it should shrink to. */
  val trim: ThreadId?,
  val trimToBytes: Long,
  /** When the next recently viewed thread runs out, or null. */
  val nextExpiryAtMs: Long?,
)

internal object Demand {
  fun streams(level: DemandLevel, appInFront: Boolean): Boolean = appInFront || level == DemandLevel.Awaited

  fun settle(engine: Owner, residents: Residents, nowMs: Long, bounds: EngineBounds, held: () -> List<Resident>, evict: (ThreadId) -> Boolean): DemandPlan {
    while (true) {
      val current = held()
      val verdict = residents.report(engine, usage(current))
      val plan = plan(current, nowMs, bounds, verdict.takeIf { it.shed == null || it.shed == engine })
      var evicted = false
      for (thread in plan.evict) if (evict(thread)) evicted = true
      if (!evicted) return plan
    }
  }

  private fun usage(held: List<Resident>): Usage {
    var bytes = 0L
    var oldest: Long? = null
    for (resident in held) {
      bytes += resident.bytes
      if (resident.level == DemandLevel.Retained && (oldest == null || resident.idleSinceMs < oldest)) oldest = resident.idleSinceMs
    }
    return Usage(held.size, bytes, oldest)
  }

  fun plan(residents: List<Resident>, nowMs: Long, bounds: EngineBounds, others: Verdict? = null): DemandPlan {
    val evict = ArrayList<ThreadId>()
    val retained = residents.filter { it.level == DemandLevel.Retained }.sortedBy { it.idleSinceMs }
    var count = residents.size + (others?.othersCount ?: 0)
    var bytes = residents.sumOf { it.bytes } + (others?.othersBytes ?: 0)
    var shed = false
    var nextExpiry: Long? = null
    for (resident in retained) {
      val expiresAt = resident.idleSinceMs + bounds.retainedMs
      val expired = expiresAt <= nowMs
      if (expired || (!shed && (count > bounds.maxResident || bytes > bounds.maxModelBytes))) {
        if (!expired && others != null) shed = true
        evict += resident.thread
        count--
        bytes -= resident.bytes
      } else if (nextExpiry == null || expiresAt < nextExpiry) {
        nextExpiry = expiresAt
      }
    }
    if (bytes <= bounds.maxModelBytes || shed) return DemandPlan(evict, null, 0, nextExpiry)
    val largest = residents.filter { it.level == DemandLevel.Foreground }.maxByOrNull { it.bytes } ?: return DemandPlan(evict, null, 0, nextExpiry)
    return DemandPlan(evict, largest.thread, maxOf(bounds.maxModelBytes - (bytes - largest.bytes), bounds.minThreadBytes), nextExpiry)
  }
}
