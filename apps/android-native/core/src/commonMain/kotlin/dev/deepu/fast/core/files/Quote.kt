package dev.deepu.fast.core.files

/** The most text one quote may carry, as the official apps allow. */
const val MAX_QUOTE_CHARS = 32_000

/** Lines [first] to [last] of [path] as Markdown that names where they come from, or null when they are too long to quote. */
fun quoteOf(path: String, source: SourceText, first: Int, last: Int): String? {
  if (source.end(last) - source.start(first) > MAX_QUOTE_CHARS) return null
  val code = source.lines(first, last)
  val fence = "`".repeat(maxOf(3, longestTickRun(code) + 1))
  val range = if (first == last) "${first + 1}" else "${first + 1}-${last + 1}"
  return "`$path:$range`\n$fence${languageOf(path).orEmpty()}\n$code\n$fence"
}

private fun longestTickRun(text: String): Int {
  var longest = 0
  var run = 0
  for (char in text) {
    run = if (char == '`') run + 1 else 0
    if (run > longest) longest = run
  }
  return longest
}
