package dev.deepu.fast.core.files

/** The most text one quote may carry, as the official apps allow. */
const val MAX_QUOTE_CHARS = 32_000

/** Lines [first] to [last] of [path] as Markdown that names where they come from, or null when they are too long to quote. */
fun quoteOf(path: String, source: SourceText, first: Int, last: Int): String? {
  if (source.end(last) - source.start(first) > MAX_QUOTE_CHARS) return null
  return fencedQuote(path, source.lines(first, last), first + 1, last + 1)
}

internal fun fencedQuote(path: String, code: String, first: Int, last: Int): String? {
  if (code.length + path.length > MAX_QUOTE_CHARS) return null
  val fence = "`".repeat(maxOf(3, longestTickRun(code) + 1))
  val range = if (first == last) "$first" else "$first-$last"
  val name = "`".repeat(longestTickRun(path) + 1)
  return "$name$path:$range$name\n$fence${languageOf(path).orEmpty()}\n$code\n$fence".takeIf { it.length <= MAX_QUOTE_CHARS }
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
