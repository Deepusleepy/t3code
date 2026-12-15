package dev.deepu.fast.core.present

/**
 * An immutable list stored as 64-entry chunks behind a flat directory. A write copies the chunks it
 * touches and the directory, and shares every other chunk with the list it came from.
 */
class ChunkedList<T> private constructor(private val chunks: Array<Array<Any?>>, override val size: Int) : AbstractList<T>(), RandomAccess {
  @Suppress("UNCHECKED_CAST")
  override fun get(index: Int): T {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    return chunks[index ushr SHIFT][index and MASK] as T
  }

  /** This list with [value] at [index]. */
  fun set(index: Int, value: T): ChunkedList<T> {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    val directory = chunks.copyOf()
    val chunk = directory[index ushr SHIFT].copyOf()
    chunk[index and MASK] = value
    directory[index ushr SHIFT] = chunk
    return ChunkedList(directory, size)
  }

  /** The first [from] entries of this list followed by [tail]. */
  fun withTail(from: Int, tail: List<T>): ChunkedList<T> {
    if (from < 0 || from > size) throw IndexOutOfBoundsException("from $from, size $size")
    val total = from + tail.size
    if (total == 0) return empty()
    val kept = from ushr SHIFT
    val directory = arrayOfNulls<Array<Any?>>((total + MASK) ushr SHIFT)
    for (i in 0 until kept) directory[i] = chunks[i]
    var at = kept shl SHIFT
    var source = 0
    for (c in kept until directory.size) {
      val chunk = arrayOfNulls<Any?>(minOf(CHUNK, total - at))
      for (slot in chunk.indices) {
        chunk[slot] = if (at < from) chunks[at ushr SHIFT][at and MASK] else tail[source++]
        at++
      }
      directory[c] = chunk
    }
    @Suppress("UNCHECKED_CAST")
    return ChunkedList(directory as Array<Array<Any?>>, total)
  }

  /** This list with [value] added at the end. */
  operator fun plus(value: T): ChunkedList<T> {
    val slot = size and MASK
    val directory: Array<Array<Any?>>
    if (slot == 0) {
      directory = Array(chunks.size + 1) { if (it < chunks.size) chunks[it] else arrayOf<Any?>(value) }
    } else {
      directory = chunks.copyOf()
      val last = directory[directory.size - 1].copyOf(slot + 1)
      last[slot] = value
      directory[directory.size - 1] = last
    }
    return ChunkedList(directory, size + 1)
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ChunkedList<*>) return super.equals(other)
    if (other.size != size) return false
    val theirs = other.chunks
    for (c in chunks.indices.reversed()) {
      val mine = chunks[c]
      val chunk = theirs[c]
      if (mine === chunk) continue
      for (slot in mine.indices.reversed()) if (mine[slot] != chunk[slot]) return false
    }
    return true
  }

  override fun hashCode(): Int = super.hashCode()

  companion object {
    private const val SHIFT = 6
    private const val CHUNK = 1 shl SHIFT
    private const val MASK = CHUNK - 1
    private val EMPTY = ChunkedList<Any?>(emptyArray(), 0)

    @Suppress("UNCHECKED_CAST")
    fun <T> empty(): ChunkedList<T> = EMPTY as ChunkedList<T>

    fun <T> of(source: List<T>): ChunkedList<T> = if (source is ChunkedList<T>) source else empty<T>().withTail(0, source)
  }
}
