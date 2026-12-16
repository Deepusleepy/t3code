package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.engine.EngineBounds
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** What one engine holds in memory. [oldestRetainedSinceMs] is an instant on the process's elapsed clock, or null when nothing it holds may be evicted. */
internal class Usage(val count: Int, val bytes: Long, val oldestRetainedSinceMs: Long?)

/** What every other engine holds, and the engine that should give up its oldest retained thread, if the process is over its bounds. */
internal class Verdict(val othersCount: Int, val othersBytes: Long, val shed: Owner?)

/** The process-wide resident cap, shared by every engine. */
@OptIn(ExperimentalAtomicApi::class)
internal class Residents(private val bounds: EngineBounds, private val reconcile: (Owner) -> Unit) {
  private val usage = AtomicReference<Map<Owner, Usage>>(emptyMap())
  private val overflowed = AtomicLong(0)

  /** Times the process was over its bounds with nothing retained anywhere to evict. */
  val overflows: Long
    get() = overflowed.load()

  /** Bytes every engine last reported, summed. */
  val bytes: Long
    get() = usage.load().values.sumOf { it.bytes }

  fun report(engine: Owner, usage: Usage): Verdict {
    while (true) {
      val current = this.usage.load()
      val next = HashMap(current)
      next[engine] = usage
      var othersCount = 0
      var othersBytes = 0L
      var shed: Owner? = null
      var shedSince = Long.MAX_VALUE
      for ((owner, held) in next) {
        if (owner != engine) {
          othersCount += held.count
          othersBytes += held.bytes
        }
        val since = held.oldestRetainedSinceMs
        if (since != null && since < shedSince) {
          shed = owner
          shedSince = since
        }
      }
      val over = othersCount + usage.count > bounds.maxResident || othersBytes + usage.bytes > bounds.maxModelBytes
      if (!this.usage.compareAndSet(current, next)) continue
      if (!over) return Verdict(othersCount, othersBytes, null)
      if (shed == null) overflowed.incrementAndFetch() else if (shed != engine) reconcile(shed)
      return Verdict(othersCount, othersBytes, shed)
    }
  }

  fun remove(engine: Owner) {
    while (true) {
      val current = usage.load()
      if (engine !in current || usage.compareAndSet(current, current - engine)) return
    }
  }
}
