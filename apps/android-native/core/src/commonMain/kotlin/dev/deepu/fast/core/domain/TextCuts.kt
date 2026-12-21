package dev.deepu.fast.core.domain

/** Cuts long text into runs a screen can lay out one at a time. */
object TextCuts {
  const val MAX_CHARS = 3_000
  const val MAX_LINES = 60

  /**
   * Where each run of [text] ends, the last at its length. A run holds at most [maxLines] lines and
   * [maxChars] characters; it ends after a line break when one falls in its second half, else after a
   * space, else mid-word, never inside a surrogate pair.
   */
  fun ends(text: String, maxChars: Int = MAX_CHARS, maxLines: Int = MAX_LINES): IntArray {
    val ends = ArrayList<Int>(text.length / maxChars + 1)
    var start = 0
    while (start < text.length) {
      start = end(text, start, maxChars, maxLines)
      ends += start
    }
    return ends.toIntArray()
  }

  private fun end(text: String, start: Int, maxChars: Int, maxLines: Int): Int {
    val limit = minOf(text.length.toLong(), start.toLong() + maxChars).toInt()
    var lines = 0
    var afterBreak = start
    var afterSpace = start
    for (at in start until limit) {
      when (text[at]) {
        '\n' -> {
          afterBreak = at + 1
          if (++lines == maxLines) return afterBreak
        }
        ' ' -> afterSpace = at + 1
      }
    }
    if (limit == text.length) return limit
    val half = start + maxChars / 2
    return when {
      afterBreak > half -> afterBreak
      afterSpace > half -> afterSpace
      text[limit - 1].isHighSurrogate() && limit - 1 > start -> limit - 1
      else -> limit
    }
  }
}
