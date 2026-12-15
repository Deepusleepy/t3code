package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheKey
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.ThreadManifest

/**
 * What the cache holds for one grant, kept in memory so an open never waits on a read to know where
 * it may resume from. It starts from one read of the manifests and then follows the store's events.
 * A write is noted before it is submitted, so the event that reports it durable can be matched to
 * the cursor it carried.
 */
internal class CacheMirror(private val owner: Owner) {
  private class Pending(val revision: Long, val seq: Seq)

  private val durable = HashMap<ThreadId, Seq>()
  private val pending = HashMap<ThreadId, ArrayDeque<Pending>>()

  var isLoaded = false
    private set

  /** The stored cursor of [thread], or [Seq.None] when it has no resume base on disk. */
  fun durable(thread: ThreadId): Seq = durable[thread] ?: Seq.None

  /** Replaces everything known with what the manifests say now. Writes still on their way keep their notes. */
  fun load(manifests: Map<ThreadId, ThreadManifest>) {
    durable.clear()
    for ((thread, manifest) in manifests) manifest.seq?.let { durable[thread] = Seq(it) }
    isLoaded = true
  }

  fun submitted(change: CacheChange, seq: Seq) {
    val thread = thread(change.key) ?: return
    val waiting = pending.getOrPut(thread) { ArrayDeque() }
    if (waiting.size >= MAX_PENDING) waiting.removeFirst()
    waiting.addLast(Pending(change.revision, seq))
  }

  /** Follows one event of this grant. Returns the threads whose newest write did not reach disk. */
  fun event(event: CacheEvent): List<ThreadId> {
    when (event) {
      is CacheEvent.Durable -> {
        val thread = thread(event.key) ?: return emptyList()
        val waiting = pending[thread] ?: return emptyList()
        val written = waiting.firstOrNull { it.revision == event.revision }
        waiting.removeAll { it.revision <= event.revision }
        if (waiting.isEmpty()) pending.remove(thread)
        if (written != null) if (written.seq.isKnown) durable[thread] = written.seq else durable.remove(thread)
      }
      is CacheEvent.Evicted -> thread(event.key)?.let(durable::remove)
      is CacheEvent.Unreadable -> thread(event.key)?.let(durable::remove)
      is CacheEvent.WriteFailed -> {
        val failed = ArrayList<ThreadId>()
        for (key in event.keys) {
          val thread = thread(key) ?: continue
          if (pending.remove(thread) != null) failed += thread
        }
        return failed
      }
      is CacheEvent.DeletionUnrecorded -> for (key in event.keys) thread(key)?.let(durable::remove)
      CacheEvent.Lagged -> Unit
    }
    return emptyList()
  }

  fun forget(thread: ThreadId) {
    durable.remove(thread)
  }

  private fun thread(key: CacheKey): ThreadId? = if (key.owner == owner) (key.resource as? CacheResource.Thread)?.id else null

  private companion object {
    const val MAX_PENDING = 4
  }
}
