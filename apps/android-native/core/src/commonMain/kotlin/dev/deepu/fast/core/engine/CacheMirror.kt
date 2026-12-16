package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheKey
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.ThreadManifest

internal class CacheMirror(private val owner: Owner) {
  private class Pending(val revision: Long, val seq: Seq)

  private val durable = HashMap<ThreadId, Seq>()
  private val pending = HashMap<ThreadId, ArrayDeque<Pending>>()
  private var movedDuringRead: HashSet<ThreadId>? = null

  var isLoaded = false
    private set

  fun durable(thread: ThreadId): Seq = durable[thread] ?: Seq.None

  fun reading() {
    movedDuringRead = HashSet()
  }

  fun load(manifests: Map<ThreadId, ThreadManifest>) {
    val newer = movedDuringRead ?: emptySet()
    movedDuringRead = null
    durable.keys.retainAll(newer)
    for ((thread, manifest) in manifests) if (thread !in newer) manifest.seq?.let { durable[thread] = Seq(it) }
    isLoaded = true
  }

  fun submitted(change: CacheChange, seq: Seq) {
    val thread = thread(change.key) ?: return
    val waiting = pending.getOrPut(thread) { ArrayDeque() }
    if (waiting.size >= MAX_PENDING) waiting.removeFirst()
    waiting.addLast(Pending(change.revision, seq))
  }

  fun event(event: CacheEvent): List<ThreadId> {
    when (event) {
      is CacheEvent.Durable -> {
        val thread = thread(event.key) ?: return emptyList()
        val waiting = pending[thread] ?: return emptyList()
        val written = waiting.firstOrNull { it.revision == event.revision }
        waiting.removeAll { it.revision <= event.revision }
        if (waiting.isEmpty()) pending.remove(thread)
        if (written != null) moved(thread, written.seq)
      }
      is CacheEvent.Evicted -> thread(event.key)?.let(::forget)
      is CacheEvent.Unreadable -> thread(event.key)?.let(::forget)
      is CacheEvent.WriteFailed -> {
        val failed = ArrayList<ThreadId>()
        for (key in event.keys) {
          val thread = thread(key) ?: continue
          if (pending.remove(thread) != null) failed += thread
        }
        return failed
      }
      is CacheEvent.DeletionUnrecorded -> for (key in event.keys) thread(key)?.let(::forget)
      CacheEvent.Lagged -> Unit
    }
    return emptyList()
  }

  fun forget(thread: ThreadId) = moved(thread, Seq.None)

  private fun moved(thread: ThreadId, seq: Seq) {
    if (seq.isKnown) durable[thread] = seq else durable.remove(thread)
    movedDuringRead?.add(thread)
  }

  private fun thread(key: CacheKey): ThreadId? = if (key.owner == owner) (key.resource as? CacheResource.Thread)?.id else null

  private companion object {
    const val MAX_PENDING = 4
  }
}
