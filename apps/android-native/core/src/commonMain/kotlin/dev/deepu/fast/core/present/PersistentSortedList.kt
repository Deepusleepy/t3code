package dev.deepu.fast.core.present

internal class PersistentSortedList<T : Any> private constructor(
  private val chunks: Array<Array<Any>>,
  private val offsets: IntArray,
  override val size: Int,
) : AbstractList<T>(), RandomAccess {

  @Suppress("UNCHECKED_CAST")
  override fun get(index: Int): T {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    if (chunks.size == 1) return chunks[0][index] as T
    val chunkIndex = chunkForIndex(index)
    val start = if (chunkIndex == 0) 0 else offsets[chunkIndex - 1]
    return chunks[chunkIndex][index - start] as T
  }

  fun insert(item: T, comparator: Comparator<T>): PersistentSortedList<T> {
    if (size == 0) {
      val single = arrayOf<Any>(item)
      return PersistentSortedList(arrayOf(single), singleChunkOffsets(1), 1)
    }
    val chunkIndex = chunkForItem(item, comparator)
    val chunk = chunks[chunkIndex]
    val pos = searchChunk(chunk, item, comparator)
    val at = if (pos >= 0) pos else -(pos + 1)
    val nextLen = chunk.size + 1
    if (nextLen <= CHUNK_MAX) {
      val updated = arrayOfNulls<Any>(nextLen)
      chunk.copyInto(updated, 0, 0, at)
      updated[at] = item
      chunk.copyInto(updated, at + 1, at, chunk.size)
      @Suppress("UNCHECKED_CAST")
      val nextChunks = chunks.copyOf().also { it[chunkIndex] = updated as Array<Any> }
      val nextOffsets =
        if (chunks.size == 1) singleChunkOffsets(nextLen)
        else offsets.copyOf().also { for (i in chunkIndex until it.size) it[i]++ }
      return PersistentSortedList(nextChunks, nextOffsets, size + 1)
    }
    val half = nextLen ushr 1
    val left = arrayOfNulls<Any>(half)
    val right = arrayOfNulls<Any>(nextLen - half)
    var src = 0
    for (i in 0 until half) {
      left[i] = if (i == at) item else chunk[src++]
    }
    for (i in half until nextLen) {
      right[i - half] = if (i == at) item else chunk[src++]
    }
    val nextChunks = arrayOfNulls<Array<Any>>(chunks.size + 1)
    chunks.copyInto(nextChunks, 0, 0, chunkIndex)
    @Suppress("UNCHECKED_CAST")
    nextChunks[chunkIndex] = left as Array<Any>
    @Suppress("UNCHECKED_CAST")
    nextChunks[chunkIndex + 1] = right as Array<Any>
    chunks.copyInto(nextChunks, chunkIndex + 2, chunkIndex + 1, chunks.size)
    val nextOffsets = IntArray(offsets.size + 1)
    offsets.copyInto(nextOffsets, 0, 0, chunkIndex)
    val base = if (chunkIndex == 0) 0 else offsets[chunkIndex - 1]
    nextOffsets[chunkIndex] = base + left.size
    nextOffsets[chunkIndex + 1] = base + nextLen
    for (i in chunkIndex + 1 until offsets.size) nextOffsets[i + 1] = offsets[i] + 1
    @Suppress("UNCHECKED_CAST")
    return PersistentSortedList(nextChunks as Array<Array<Any>>, nextOffsets, size + 1)
  }

  fun remove(item: T, comparator: Comparator<T>): PersistentSortedList<T> {
    if (size == 0) return this
    val chunkIndex = chunkForItem(item, comparator)
    val chunk = chunks[chunkIndex]
    val at = searchChunk(chunk, item, comparator)
    if (at < 0) return this
    if (size == 1) return empty()
    val nextLen = chunk.size - 1
    if (nextLen == 0) {
      val nextChunks = arrayOfNulls<Array<Any>>(chunks.size - 1)
      chunks.copyInto(nextChunks, 0, 0, chunkIndex)
      chunks.copyInto(nextChunks, chunkIndex, chunkIndex + 1, chunks.size)
      val nextOffsets = IntArray(offsets.size - 1)
      offsets.copyInto(nextOffsets, 0, 0, chunkIndex)
      for (i in chunkIndex + 1 until offsets.size) nextOffsets[i - 1] = offsets[i] - 1
      @Suppress("UNCHECKED_CAST")
      return PersistentSortedList(nextChunks as Array<Array<Any>>, nextOffsets, size - 1)
    }
    if (nextLen < CHUNK_MIN && chunks.size > 1) {
      if (chunkIndex + 1 < chunks.size && nextLen + chunks[chunkIndex + 1].size <= CHUNK_MERGE_MAX) {
        val right = chunks[chunkIndex + 1]
        val merged = arrayOfNulls<Any>(nextLen + right.size)
        chunk.copyInto(merged, 0, 0, at)
        chunk.copyInto(merged, at, at + 1, chunk.size)
        right.copyInto(merged, nextLen, 0, right.size)
        val nextChunks = arrayOfNulls<Array<Any>>(chunks.size - 1)
        chunks.copyInto(nextChunks, 0, 0, chunkIndex)
        @Suppress("UNCHECKED_CAST")
        nextChunks[chunkIndex] = merged as Array<Any>
        chunks.copyInto(nextChunks, chunkIndex + 1, chunkIndex + 2, chunks.size)
        val nextOffsets = IntArray(offsets.size - 1)
        offsets.copyInto(nextOffsets, 0, 0, chunkIndex)
        for (i in chunkIndex + 1 until offsets.size) nextOffsets[i - 1] = offsets[i] - 1
        @Suppress("UNCHECKED_CAST")
        return PersistentSortedList(nextChunks as Array<Array<Any>>, nextOffsets, size - 1)
      }
      if (chunkIndex > 0 && chunks[chunkIndex - 1].size + nextLen <= CHUNK_MERGE_MAX) {
        val left = chunks[chunkIndex - 1]
        val merged = arrayOfNulls<Any>(left.size + nextLen)
        left.copyInto(merged, 0, 0, left.size)
        chunk.copyInto(merged, left.size, 0, at)
        chunk.copyInto(merged, left.size + at, at + 1, chunk.size)
        val nextChunks = arrayOfNulls<Array<Any>>(chunks.size - 1)
        chunks.copyInto(nextChunks, 0, 0, chunkIndex - 1)
        @Suppress("UNCHECKED_CAST")
        nextChunks[chunkIndex - 1] = merged as Array<Any>
        chunks.copyInto(nextChunks, chunkIndex, chunkIndex + 1, chunks.size)
        val nextOffsets = IntArray(offsets.size - 1)
        offsets.copyInto(nextOffsets, 0, 0, chunkIndex - 1)
        for (i in chunkIndex until offsets.size) nextOffsets[i - 1] = offsets[i] - 1
        @Suppress("UNCHECKED_CAST")
        return PersistentSortedList(nextChunks as Array<Array<Any>>, nextOffsets, size - 1)
      }
    }
    val updated = arrayOfNulls<Any>(nextLen)
    chunk.copyInto(updated, 0, 0, at)
    chunk.copyInto(updated, at, at + 1, chunk.size)
    @Suppress("UNCHECKED_CAST")
    val nextChunks = chunks.copyOf().also { it[chunkIndex] = updated as Array<Any> }
    val nextOffsets =
      if (chunks.size == 1) singleChunkOffsets(nextLen)
      else offsets.copyOf().also { for (i in chunkIndex until it.size) it[i]-- }
    return PersistentSortedList(nextChunks, nextOffsets, size - 1)
  }

  fun replace(oldItem: T, newItem: T, comparator: Comparator<T>): PersistentSortedList<T> {
    if (size == 0) return insert(newItem, comparator)
    if (comparator.compare(oldItem, newItem) == 0) {
      val chunkIndex = chunkForItem(oldItem, comparator)
      val chunk = chunks[chunkIndex]
      val at = searchChunk(chunk, oldItem, comparator)
      if (at >= 0) {
        if (chunk[at] === newItem) return this
        val updated = chunk.copyOf()
        updated[at] = newItem
        val nextChunks = chunks.copyOf().also { it[chunkIndex] = updated }
        return PersistentSortedList(nextChunks, offsets, size)
      }
    }
    return remove(oldItem, comparator).insert(newItem, comparator)
  }

  @Suppress("UNCHECKED_CAST")
  fun prefixCount(predicate: (T) -> Boolean): Int {
    if (size == 0) return 0
    if (predicate(chunks[chunks.size - 1].last() as T)) return size
    if (!predicate(chunks[0][0] as T)) return 0
    var lo = 0
    var hi = chunks.size - 1
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      if (predicate(chunks[mid].last() as T)) lo = mid + 1 else hi = mid
    }
    val chunk = chunks[lo]
    var cl = 0
    var ch = chunk.size
    while (cl < ch) {
      val mid = (cl + ch) ushr 1
      if (predicate(chunk[mid] as T)) cl = mid + 1 else ch = mid
    }
    return (if (lo == 0) 0 else offsets[lo - 1]) + cl
  }

  @Suppress("UNCHECKED_CAST")
  fun forEachElement(action: (T) -> Unit) {
    for (chunk in chunks) {
      for (element in chunk) action(element as T)
    }
  }

  private fun chunkForIndex(index: Int): Int {
    var lo = 0
    var hi = offsets.size - 1
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      if (index < offsets[mid]) hi = mid else lo = mid + 1
    }
    return lo
  }

  @Suppress("UNCHECKED_CAST")
  private fun chunkForItem(item: T, comparator: Comparator<T>): Int {
    if (chunks.size == 1) return 0
    var lo = 0
    var hi = chunks.size - 1
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      val last = chunks[mid][chunks[mid].size - 1] as T
      if (comparator.compare(item, last) <= 0) hi = mid else lo = mid + 1
    }
    return lo
  }

  @Suppress("UNCHECKED_CAST")
  private fun searchChunk(chunk: Array<Any>, item: T, comparator: Comparator<T>): Int {
    var lo = 0
    var hi = chunk.size - 1
    while (lo <= hi) {
      val mid = (lo + hi) ushr 1
      val cmp = comparator.compare(chunk[mid] as T, item)
      if (cmp < 0) lo = mid + 1
      else if (cmp > 0) hi = mid - 1
      else return mid
    }
    return -(lo + 1)
  }

  companion object {
    private const val CHUNK_TARGET = 64
    private const val CHUNK_MAX = 128
    private const val CHUNK_MIN = 32
    private const val CHUNK_MERGE_MAX = 96
    private val EMPTY_CHUNKS = emptyArray<Array<Any>>()
    private val EMPTY_OFFSETS = IntArray(0)
    private val SMALL_OFFSETS = Array(CHUNK_MAX + 1) { intArrayOf(it) }
    private val EMPTY = PersistentSortedList<Any>(EMPTY_CHUNKS, EMPTY_OFFSETS, 0)

    private fun singleChunkOffsets(n: Int): IntArray = if (n <= CHUNK_MAX) SMALL_OFFSETS[n] else intArrayOf(n)

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> empty(): PersistentSortedList<T> = EMPTY as PersistentSortedList<T>

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> fromSorted(items: List<T>): PersistentSortedList<T> {
      val n = items.size
      if (n == 0) return empty()
      if (n <= CHUNK_MAX) {
        val chunk = Array<Any>(n) { items[it] }
        return PersistentSortedList(arrayOf(chunk), singleChunkOffsets(n), n)
      }
      val chunkCount = (n + CHUNK_TARGET - 1) / CHUNK_TARGET
      val chunks = arrayOfNulls<Array<Any>>(chunkCount)
      val offsets = IntArray(chunkCount)
      var pos = 0
      for (c in 0 until chunkCount) {
        val len = minOf(CHUNK_TARGET, n - pos)
        val chunk = Array<Any>(len) { items[pos + it] }
        chunks[c] = chunk
        pos += len
        offsets[c] = pos
      }
      return PersistentSortedList(chunks as Array<Array<Any>>, offsets, n)
    }
  }
}
