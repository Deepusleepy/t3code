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

internal class CompactRefList(
  private val itemIds: Array<String>,
  private val ordinals: IntArray,
  private val longOrdinals: LongArray?,
  private val commonSource: String,
  private val sources: Array<String>?,
  private val visibilities: ByteArray?,
) : AbstractList<ItemRef>(), RandomAccess {
  override val size: Int
    get() = itemIds.size

  fun itemIdAt(index: Int): String = itemIds[index]

  fun sourceAt(index: Int): String = sources?.get(index) ?: commonSource

  fun visibilityAt(index: Int): Visibility = if (visibilities == null) Visibility.Local else VISIBILITIES[visibilities[index].toInt()]

  fun isLocalAt(index: Int): Boolean = visibilities == null || visibilities[index].toInt() == LOCAL_ORDINAL

  fun ordinalAt(index: Int): Long = longOrdinals?.get(index) ?: ordinals[index].toLong()

  override fun get(index: Int): ItemRef {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    return ItemRef(ThreadId(sourceAt(index)), ItemId(itemIds[index]), visibilityAt(index), ordinalAt(index))
  }

  fun appending(next: ItemRef): CompactRefList {
    val n = size
    val nextItems = itemIds.copyOf(n + 1)
    nextItems[n] = next.item.value
    val nextLongs: LongArray?
    val nextInts: IntArray
    if (longOrdinals != null || next.ordinal < 0L || next.ordinal > Int.MAX_VALUE.toLong()) {
      nextInts = EMPTY_INTS
      nextLongs = LongArray(n + 1) { if (it < n) ordinalAt(it) else next.ordinal }
    } else {
      nextLongs = null
      nextInts = ordinals.copyOf(n + 1)
      nextInts[n] = next.ordinal.toInt()
    }
    val nextSources =
      if (sources != null) {
        sources.copyOf(n + 1).also { it[n] = next.source.value }
      } else if (next.source.value != commonSource) {
        Array(n + 1) { if (it < n) commonSource else next.source.value }
      } else {
        null
      }
    val nextVis =
      if (visibilities != null) {
        visibilities.copyOf(n + 1).also { it[n] = next.visibility.ordinal.toByte() }
      } else if (next.visibility != Visibility.Local) {
        ByteArray(n + 1) { if (it < n) LOCAL_ORDINAL.toByte() else next.visibility.ordinal.toByte() }
      } else {
        null
      }
    @Suppress("UNCHECKED_CAST")
    return CompactRefList(nextItems as Array<String>, nextInts, nextLongs, commonSource, nextSources as Array<String>?, nextVis)
  }

  fun sharedPrefix(other: CompactRefList): Int {
    val limit = minOf(size, other.size)
    var at = 0
    while (
      at < limit &&
        itemIds[at] == other.itemIds[at] &&
        ordinalAt(at) == other.ordinalAt(at) &&
        sourceAt(at) == other.sourceAt(at) &&
        visibilityAt(at) == other.visibilityAt(at)
    ) {
      at++
    }
    return at
  }

  companion object {
    private val VISIBILITIES = Visibility.entries
    private val LOCAL_ORDINAL = Visibility.Local.ordinal
    private val EMPTY_STRINGS = emptyArray<String>()
    private val EMPTY_INTS = IntArray(0)
    val Empty = CompactRefList(EMPTY_STRINGS, EMPTY_INTS, null, "", null, null)

    fun of(source: List<ItemRef>): CompactRefList {
      if (source is CompactRefList) return source
      val n = source.size
      if (n == 0) return Empty
      val firstSource = source[0].source.value
      var allSameSource = true
      var allLocal = true
      var needsLong = false
      for (i in 0 until n) {
        val ref = source[i]
        if (ref.source.value != firstSource) allSameSource = false
        if (ref.visibility != Visibility.Local) allLocal = false
        if (ref.ordinal < 0L || ref.ordinal > Int.MAX_VALUE.toLong()) needsLong = true
      }
      val itemIds = Array(n) { source[it].item.value }
      val ordinals = if (needsLong) EMPTY_INTS else IntArray(n) { source[it].ordinal.toInt() }
      val longOrdinals = if (needsLong) LongArray(n) { source[it].ordinal } else null
      val sources = if (allSameSource) null else Array(n) { source[it].source.value }
      val visibilities = if (allLocal) null else ByteArray(n) { source[it].visibility.ordinal.toByte() }
      return CompactRefList(itemIds, ordinals, longOrdinals, firstSource, sources, visibilities)
    }
  }
}

/** Rows one server reply delivered. [cursor] is the cursor that fetched them, or null for the live window. */
class Page private constructor(val cursor: String?, private val compact: CompactRefList, val maxLocalOrdinal: Long) {
  val refs: List<ItemRef>
    get() = compact

  constructor(cursor: String?, refs: List<ItemRef>) : this(cursor, CompactRefList.of(refs), refs.maxLocalOrdinal())

  fun copy(cursor: String? = this.cursor, refs: List<ItemRef> = this.refs): Page =
    if (refs === this.refs) Page(cursor, compact, maxLocalOrdinal) else Page(cursor, refs)

  internal val size: Int
    get() = compact.size

  internal fun itemIdAt(index: Int): String = compact.itemIdAt(index)

  internal fun sourceAt(index: Int): String = compact.sourceAt(index)

  internal fun isLocalAt(index: Int): Boolean = compact.isLocalAt(index)

  internal fun ordinalAt(index: Int): Long = compact.ordinalAt(index)

  internal fun visibilityAt(index: Int): Visibility = compact.visibilityAt(index)

  internal fun sharedPrefix(other: Page): Int = compact.sharedPrefix(other.compact)

  internal fun appending(next: ItemRef): Page {
    val updated = compact.appending(next)
    return Page(cursor, updated, if (next.isLocal && next.ordinal > maxLocalOrdinal) next.ordinal else maxLocalOrdinal)
  }

  override fun equals(other: Any?): Boolean = this === other || (other is Page && cursor == other.cursor && refs == other.refs)

  override fun hashCode(): Int = 31 * (cursor?.hashCode() ?: 0) + refs.hashCode()

  override fun toString(): String = "Page(cursor=$cursor, refs=$refs)"
}

private fun List<ItemRef>.maxLocalOrdinal(): Long {
  var max = Long.MIN_VALUE
  if (this is CompactRefList) {
    for (index in 0 until size) {
      if (isLocalAt(index)) {
        val ord = ordinalAt(index)
        if (ord > max) max = ord
      }
    }
    return max
  }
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
