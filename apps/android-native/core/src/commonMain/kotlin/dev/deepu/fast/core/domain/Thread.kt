package dev.deepu.fast.core.domain

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId

enum class Visibility {
  Local,
  Inherited,
  Synthetic,
  Unknown,
}

/** One timeline row. It names its item; the record itself lives once, in the thread's maps. */
data class ItemRef(val source: ThreadId, val item: ItemId, val visibility: Visibility, val ordinal: Long) {
  val isLocal: Boolean
    get() = visibility == Visibility.Local
}

/** Rows one server reply delivered. [cursor] is the cursor that fetched them, or null for the live window. */
class Page private constructor(val cursor: String?, val refs: List<ItemRef>, val maxLocalOrdinal: Long) {
  constructor(cursor: String?, refs: List<ItemRef>) : this(cursor, refs, refs.maxLocalOrdinal())

  fun copy(cursor: String? = this.cursor, refs: List<ItemRef> = this.refs): Page =
    if (refs === this.refs) Page(cursor, refs, maxLocalOrdinal) else Page(cursor, refs)

  internal fun appending(next: ItemRef): Page {
    val size = refs.size
    val updated = ArrayList<ItemRef>(size + 1)
    for (index in 0 until size) updated.add(refs[index])
    updated.add(next)
    return Page(cursor, updated, if (next.isLocal && next.ordinal > maxLocalOrdinal) next.ordinal else maxLocalOrdinal)
  }

  override fun equals(other: Any?): Boolean = this === other || (other is Page && cursor == other.cursor && refs == other.refs)

  override fun hashCode(): Int = 31 * (cursor?.hashCode() ?: 0) + refs.hashCode()

  override fun toString(): String = "Page(cursor=$cursor, refs=$refs)"
}

private fun List<ItemRef>.maxLocalOrdinal(): Long {
  var max = Long.MIN_VALUE
  for (index in indices) {
    val ref = this[index]
    if (ref.isLocal && ref.ordinal > max) max = ref.ordinal
  }
  return max
}

/**
 * A known hole inside the window. It closes when a page returns a row at or below [after]'s ordinal.
 * One gap is enough while native never requests detached pages; make it a list before enabling those.
 */
data class Gap(val cursor: String, val after: ItemRef, val seam: ItemRef, val load: LoadState)

/** Pages run oldest first. [olderCursor] is null once the start of the thread is held. */
data class Timeline(val olderCursor: String?, val olderLoad: LoadState, val pages: List<Page>, val gap: Gap?) {
  val isPartial: Boolean
    get() = olderCursor != null || gap != null

  inline fun forEachRef(action: (ItemRef) -> Unit) {
    for (page in pages) for (ref in page.refs) action(ref)
  }

  inline fun anyRef(predicate: (ItemRef) -> Boolean): Boolean {
    for (page in pages) for (ref in page.refs) if (predicate(ref)) return true
    return false
  }

  fun refs(): List<ItemRef> = pages.flatMap { it.refs }
}

/** Typed records reductions need beyond the four main maps. Eviction prunes these with the pages it drops. */
data class ThreadDeps(
  val attempts: RecordMap<Attempt>,
  val subagents: RecordMap<Subagent>,
  val plans: RecordMap<Plan>,
  val checkpoints: RecordMap<Checkpoint>,
  val inherited: RecordMap<TurnItem>,
) {}

/**
 * The sparse live model of one thread. [watermark] is the highest local ordinal the server has
 * placed in the window, or [NO_WATERMARK] when the snapshot was not bounded.
 */
data class ThreadState(
  val meta: ThreadMeta,
  val activityAt: Timestamp,
  val runs: RecordMap<Run>,
  val messages: RecordMap<Message>,
  val requests: RecordMap<RuntimeRequest>,
  val items: RecordMap<TurnItem>,
  val deps: ThreadDeps,
  val timeline: Timeline,
  val watermark: Long,
  val cursor: Seq,
) {
  val isDeleted: Boolean
    get() = meta.deletedAt.isPresent

  fun item(ref: ItemRef): TurnItem? = if (ref.isLocal && ref.source == meta.id) items[ref.item.value] else deps.inherited[ref.item.value]

  companion object {
    const val NO_WATERMARK = -1L
  }
}
