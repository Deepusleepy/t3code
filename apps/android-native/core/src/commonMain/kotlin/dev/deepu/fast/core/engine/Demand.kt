package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId

/** How much a thread is wanted. Reconciling these against what is resident is the engine's only scheduler. */
enum class DemandLevel {
  /** Leased from touch-down. Always resident and subscribed. */
  Foreground,

  /** Viewed a moment ago. Resident for a few minutes and subscribed while the app is in front. */
  Retained,

  /** Guessed. Never admitted until prefetch is measured. */
  Speculative,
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
  private const val SMALLEST_TRIM = 1L * 1024 * 1024

  fun streams(level: DemandLevel, appInFront: Boolean): Boolean = level == DemandLevel.Foreground || (level == DemandLevel.Retained && appInFront)

  /**
   * Recently viewed threads leave when their time is up, then least recently used first while there
   * are too many residents or too much model. Threads on screen never leave: when they alone are
   * over the budget, the largest is asked to shrink.
   */
  fun plan(residents: List<Resident>, nowMs: Long, bounds: EngineBounds): DemandPlan {
    val evict = ArrayList<ThreadId>()
    val retained = residents.filter { it.level != DemandLevel.Foreground }.sortedBy { it.idleSinceMs }
    var count = residents.size
    var bytes = residents.sumOf { it.bytes }
    var nextExpiry: Long? = null
    for (resident in retained) {
      val expiresAt = resident.idleSinceMs + bounds.retainedMs
      if (expiresAt <= nowMs || count > bounds.maxResident || bytes > bounds.maxModelBytes) {
        evict += resident.thread
        count--
        bytes -= resident.bytes
      } else if (nextExpiry == null || expiresAt < nextExpiry) {
        nextExpiry = expiresAt
      }
    }
    if (bytes <= bounds.maxModelBytes) return DemandPlan(evict, null, 0, nextExpiry)
    val largest = residents.filter { it.level == DemandLevel.Foreground }.maxByOrNull { it.bytes } ?: return DemandPlan(evict, null, 0, nextExpiry)
    return DemandPlan(evict, largest.thread, maxOf(bounds.maxModelBytes - (bytes - largest.bytes), SMALLEST_TRIM), nextExpiry)
  }
}
