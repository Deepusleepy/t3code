package dev.deepu.fast.core.domain

/**
 * An immutable random-access list that appends onto a snapshot prefix in fixed 64-element chunks,
 * avoiding full-list copies when live rows arrive on large timelines.
 */
internal class AppendList<E> private constructor(
  private val prefix: List<E>,
  private val full: Array<Array<Any?>>,
  private val tail: Array<Any?>,
  override val size: Int,
  val maxLocalOrdinal: Long,
) : AbstractList<E>(), RandomAccess {
  @Suppress("UNCHECKED_CAST")
  override fun get(index: Int): E {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    if (index < prefix.size) return prefix[index]
    val offset = index - prefix.size
    val chunk = offset ushr SHIFT
    val slot = offset and MASK
    return (if (chunk < full.size) full[chunk][slot] else tail[slot]) as E
  }

  fun append(element: E, maxLocalOrdinal: Long = UNKNOWN): AppendList<E> {
    val nextCount = tail.size + 1
    if (nextCount < CHUNK_SIZE) {
      val nextTail = arrayOfNulls<Any?>(nextCount)
      tail.copyInto(nextTail)
      nextTail[tail.size] = element
      return AppendList(prefix, full, nextTail, size + 1, maxLocalOrdinal)
    }
    val sealed = arrayOfNulls<Any?>(CHUNK_SIZE)
    tail.copyInto(sealed)
    sealed[CHUNK_SIZE - 1] = element
    val nextFull = Array(full.size + 1) { if (it < full.size) full[it] else sealed }
    return AppendList(prefix, nextFull, EMPTY_CHUNK, size + 1, maxLocalOrdinal)
  }

  companion object {
    const val UNKNOWN = -1L
    private const val SHIFT = 6
    private const val CHUNK_SIZE = 1 shl SHIFT
    private const val MASK = CHUNK_SIZE - 1
    private val EMPTY_CHUNK = emptyArray<Any?>()
    private val EMPTY_FULL = emptyArray<Array<Any?>>()

    fun <E> append(list: List<E>, element: E, maxLocalOrdinal: Long = UNKNOWN): List<E> =
      if (list is AppendList<E>) list.append(element, maxLocalOrdinal)
      else AppendList(list, EMPTY_FULL, arrayOf(element), list.size + 1, maxLocalOrdinal)
  }
}
