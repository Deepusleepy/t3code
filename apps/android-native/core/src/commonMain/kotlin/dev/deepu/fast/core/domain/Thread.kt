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

internal class CompactRefList private constructor(
  override val size: Int,
  private val itemChunks: Array<Array<String>>,
  private val ordinalChunks: Array<IntArray>,
  private val longOrdinalChunks: Array<LongArray?>?,
  private val commonSource: String,
  private val sourceChunks: Array<Array<String>?>?,
  private val visChunks: Array<ByteArray?>?,
) : AbstractList<ItemRef>(), RandomAccess {
  fun itemIdAt(index: Int): String = itemChunks[index ushr SHIFT][index and MASK]

  fun sourceAt(index: Int): String = sourceChunks?.get(index ushr SHIFT)?.get(index and MASK) ?: commonSource

  fun visibilityAt(index: Int): Visibility {
    val chunk = visChunks?.get(index ushr SHIFT) ?: return Visibility.Local
    return VISIBILITIES[chunk[index and MASK].toInt()]
  }

  fun isLocalAt(index: Int): Boolean {
    val chunk = visChunks?.get(index ushr SHIFT) ?: return true
    return chunk[index and MASK].toInt() == LOCAL_ORDINAL
  }

  fun ordinalAt(index: Int): Long {
    val c = index ushr SHIFT
    val s = index and MASK
    return longOrdinalChunks?.get(c)?.get(s) ?: ordinalChunks[c][s].toLong()
  }

  override fun get(index: Int): ItemRef {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    return ItemRef(ThreadId(sourceAt(index)), ItemId(itemIdAt(index)), visibilityAt(index), ordinalAt(index))
  }

  @Suppress("UNCHECKED_CAST")
  fun appending(next: ItemRef): CompactRefList {
    val n = size
    val slot = n and MASK
    val newChunk = slot == 0
    val c = n ushr SHIFT
    val nextCount = if (newChunk) itemChunks.size + 1 else itemChunks.size
    val baseSource = if (n == 0) next.source.value else commonSource

    val nextItems =
      if (newChunk) {
        Array(nextCount) { if (it < itemChunks.size) itemChunks[it] else arrayOf(next.item.value) }
      } else {
        itemChunks.copyOf().also { dir ->
          val old = dir[c]
          val copy = old.copyOf(slot + 1) as Array<String>
          copy[slot] = next.item.value
          dir[c] = copy
        }
      }

    val needsLong = next.ordinal < 0L || next.ordinal > Int.MAX_VALUE.toLong()
    val existingLong = if (!newChunk) longOrdinalChunks?.get(c) else null
    val nextLongs: Array<LongArray?>?
    val nextOrds: Array<IntArray>
    if (existingLong != null || needsLong) {
      nextOrds = if (newChunk) Array(nextCount) { if (it < ordinalChunks.size) ordinalChunks[it] else EMPTY_INTS } else ordinalChunks
      val dir =
        if (longOrdinalChunks == null) arrayOfNulls<LongArray?>(nextCount)
        else if (newChunk) longOrdinalChunks.copyOf(nextCount)
        else longOrdinalChunks.copyOf()
      dir[c] =
        if (newChunk) longArrayOf(next.ordinal)
        else if (existingLong != null) existingLong.copyOf(slot + 1).also { it[slot] = next.ordinal }
        else LongArray(slot + 1) { if (it < slot) ordinalChunks[c][it].toLong() else next.ordinal }
      nextLongs = dir
    } else {
      nextLongs = if (longOrdinalChunks != null && newChunk) longOrdinalChunks.copyOf(nextCount) else longOrdinalChunks
      nextOrds =
        if (newChunk) {
          Array(nextCount) { if (it < ordinalChunks.size) ordinalChunks[it] else intArrayOf(next.ordinal.toInt()) }
        } else {
          ordinalChunks.copyOf().also { dir ->
            val copy = dir[c].copyOf(slot + 1)
            copy[slot] = next.ordinal.toInt()
            dir[c] = copy
          }
        }
    }

    val existingSources = if (!newChunk) sourceChunks?.get(c) else null
    val nextSources: Array<Array<String>?>? =
      if (existingSources != null || next.source.value != baseSource) {
        val dir =
          if (sourceChunks == null) arrayOfNulls<Array<String>?>(nextCount)
          else if (newChunk) sourceChunks.copyOf(nextCount)
          else sourceChunks.copyOf()
        dir[c] =
          if (newChunk) arrayOf(next.source.value)
          else if (existingSources != null) (existingSources.copyOf(slot + 1) as Array<String>).also { it[slot] = next.source.value }
          else Array(slot + 1) { if (it < slot) baseSource else next.source.value }
        dir
      } else if (sourceChunks != null && newChunk) {
        sourceChunks.copyOf(nextCount)
      } else {
        sourceChunks
      }

    val existingVis = if (!newChunk) visChunks?.get(c) else null
    val nextVis: Array<ByteArray?>? =
      if (existingVis != null || next.visibility != Visibility.Local) {
        val dir =
          if (visChunks == null) arrayOfNulls<ByteArray?>(nextCount)
          else if (newChunk) visChunks.copyOf(nextCount)
          else visChunks.copyOf()
        dir[c] =
          if (newChunk) byteArrayOf(next.visibility.ordinal.toByte())
          else if (existingVis != null) existingVis.copyOf(slot + 1).also { it[slot] = next.visibility.ordinal.toByte() }
          else ByteArray(slot + 1) { if (it < slot) LOCAL_ORDINAL.toByte() else next.visibility.ordinal.toByte() }
        dir
      } else if (visChunks != null && newChunk) {
        visChunks.copyOf(nextCount)
      } else {
        visChunks
      }

    return CompactRefList(n + 1, nextItems, nextOrds, nextLongs, baseSource, nextSources, nextVis)
  }

  fun sharedPrefix(other: CompactRefList): Int {
    val limit = minOf(size, other.size)
    var at = 0
    val sameBase = commonSource == other.commonSource
    while (at < limit) {
      val c = at ushr SHIFT
      val rem = limit - at
      if (
        (at and MASK) == 0 &&
          rem >= CHUNK &&
          itemChunks[c] === other.itemChunks[c] &&
          ordinalChunks[c] === other.ordinalChunks[c] &&
          longOrdinalChunks?.get(c) === other.longOrdinalChunks?.get(c) &&
          visChunks?.get(c) === other.visChunks?.get(c) &&
          ((sourceChunks?.get(c) == null && other.sourceChunks?.get(c) == null && sameBase) ||
            (sourceChunks?.get(c) != null && sourceChunks[c] === other.sourceChunks?.get(c)))
      ) {
        at += CHUNK
        continue
      }
      if (
        itemIdAt(at) != other.itemIdAt(at) ||
          ordinalAt(at) != other.ordinalAt(at) ||
          sourceAt(at) != other.sourceAt(at) ||
          visibilityAt(at) != other.visibilityAt(at)
      ) {
        return at
      }
      at++
    }
    return at
  }

  companion object {
    private const val SHIFT = 6
    private const val CHUNK = 1 shl SHIFT
    private const val MASK = CHUNK - 1
    private val VISIBILITIES = Visibility.entries
    private val LOCAL_ORDINAL = Visibility.Local.ordinal
    private val EMPTY_INTS = IntArray(0)
    val Empty = CompactRefList(0, emptyArray(), emptyArray(), null, "", null, null)

    fun of(source: List<ItemRef>): CompactRefList {
      if (source is CompactRefList) return source
      val n = source.size
      if (n == 0) return Empty
      val firstSource = source[0].source.value
      val chunkCount = (n + MASK) ushr SHIFT
      val itemChunks = arrayOfNulls<Array<String>>(chunkCount)
      val ordinalChunks = arrayOfNulls<IntArray>(chunkCount)
      var longOrdinalChunks: Array<LongArray?>? = null
      var sourceChunks: Array<Array<String>?>? = null
      var visChunks: Array<ByteArray?>? = null
      for (c in 0 until chunkCount) {
        val base = c shl SHIFT
        val len = minOf(CHUNK, n - base)
        var chunkNeedsLong = false
        var chunkDiffSource = false
        var chunkNonLocal = false
        for (s in 0 until len) {
          val ref = source[base + s]
          if (ref.ordinal < 0L || ref.ordinal > Int.MAX_VALUE.toLong()) chunkNeedsLong = true
          if (ref.source.value != firstSource) chunkDiffSource = true
          if (ref.visibility != Visibility.Local) chunkNonLocal = true
        }
        itemChunks[c] = Array(len) { source[base + it].item.value }
        if (chunkNeedsLong) {
          ordinalChunks[c] = EMPTY_INTS
          val dir = longOrdinalChunks ?: arrayOfNulls<LongArray?>(chunkCount).also { longOrdinalChunks = it }
          dir[c] = LongArray(len) { source[base + it].ordinal }
        } else {
          ordinalChunks[c] = IntArray(len) { source[base + it].ordinal.toInt() }
        }
        if (chunkDiffSource) {
          val dir = sourceChunks ?: arrayOfNulls<Array<String>?>(chunkCount).also { sourceChunks = it }
          dir[c] = Array(len) { source[base + it].source.value }
        }
        if (chunkNonLocal) {
          val dir = visChunks ?: arrayOfNulls<ByteArray?>(chunkCount).also { visChunks = it }
          dir[c] = ByteArray(len) { source[base + it].visibility.ordinal.toByte() }
        }
      }
      @Suppress("UNCHECKED_CAST")
      return CompactRefList(n, itemChunks as Array<Array<String>>, ordinalChunks as Array<IntArray>, longOrdinalChunks, firstSource, sourceChunks, visChunks)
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
  val detailsRevision: Seq = Seq.None,
) {
  val isDeleted: Boolean
    get() = meta.deletedAt.isPresent

  fun item(ref: ItemRef): TurnItem? = if (ref.isLocal && ref.source == meta.id) items[ref.item.value] else deps.inherited[ref.item.value]

  companion object {
    const val NO_WATERMARK = -1L
  }
}
