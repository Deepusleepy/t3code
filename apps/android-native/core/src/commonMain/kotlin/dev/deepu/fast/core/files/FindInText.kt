package dev.deepu.fast.core.files

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Where [query] stands in a file, in order. [more] is true when only the first ones were kept. */
class Matches(val query: String, private val starts: IntArray, val count: Int, val more: Boolean) {
  fun start(index: Int): Int = starts[index]

  fun end(index: Int): Int = starts[index] + query.length

  /** The first match that starts at or after [offset], or [count]. */
  fun firstFrom(offset: Int): Int {
    var low = 0
    var high = count
    while (low < high) {
      val middle = (low + high) ushr 1
      if (starts[middle] >= offset) high = middle else low = middle + 1
    }
    return low
  }

  companion object {
    val NONE = Matches("", IntArray(0), 0, more = false)
    const val LIMIT = 10_000
  }
}

/** Every place [query] stands in [text], letter case aside. */
suspend fun findIn(text: String, query: String): Matches {
  if (query.isEmpty()) return Matches.NONE
  val context = currentCoroutineContext()
  val lower = query[0].lowercaseChar()
  val upper = query[0].uppercaseChar()
  var starts = IntArray(64)
  var count = 0
  var index = 0
  val last = text.length - query.length
  while (index <= last) {
    if (index and CHECK_MASK == 0) context.ensureActive()
    val char = text[index]
    if ((char == lower || char == upper) && text.regionMatches(index, query, 0, query.length, ignoreCase = true)) {
      if (count == Matches.LIMIT) return Matches(query, starts, count, more = true)
      if (count == starts.size) starts = starts.copyOf(count * 2)
      starts[count++] = index
      index += query.length
    } else {
      index++
    }
  }
  return Matches(query, starts, count, more = false)
}

private const val CHECK_MASK = 0xFFFF
