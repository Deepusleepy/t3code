package dev.deepu.fast.core.domain

/**
 * Streaming text as shared completed chunks plus a small active tail, so appending a token copies
 * the tail only. Chunks stay unjoined until [joined] is asked for once the text completes.
 */
class TextChunks private constructor(val chunks: List<String>, val tail: String, val length: Int) {
  val isEmpty: Boolean
    get() = length == 0

  fun append(chunk: String): TextChunks {
    if (chunk.isEmpty()) return this
    if (tail.length + chunk.length <= TAIL_LIMIT) return TextChunks(chunks, tail + chunk, length + chunk.length)
    val sealed =
      if (tail.isEmpty()) chunks
      else {
        val next = ArrayList<String>(chunks.size + 1)
        for (i in chunks.indices) next.add(chunks[i])
        next.add(tail)
        next
      }
    return TextChunks(sealed, chunk, length + chunk.length)
  }

  fun joined(): TextChunks = if (chunks.isEmpty()) this else of(toString())

  fun sameText(other: TextChunks): Boolean {
    if (this === other) return true
    if (length != other.length) return false
    if (chunks.isEmpty() && other.chunks.isEmpty()) return tail == other.tail
    return toString() == other.toString()
  }

  override fun toString(): String {
    if (chunks.isEmpty()) return tail
    val out = StringBuilder(length)
    for (chunk in chunks) out.append(chunk)
    return out.append(tail).toString()
  }

  override fun equals(other: Any?): Boolean = other is TextChunks && sameText(other)

  override fun hashCode(): Int = toString().hashCode()

  companion object {
    const val TAIL_LIMIT = 512
    val Empty = TextChunks(emptyList(), "", 0)

    fun of(text: String): TextChunks = if (text.isEmpty()) Empty else TextChunks(emptyList(), text, text.length)
  }
}
