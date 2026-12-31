package dev.deepu.fast.core.commands

object TriggerParser {
  inline fun <T> parse(text: CharSequence, cursor: Int, match: (start: Int, end: Int) -> T): T? {
    if (cursor <= 0 || cursor > text.length) return null
    var start = cursor
    while (start > 0) {
      val previous = text[start - 1]
      if (previous.isWhitespace() || (scriptPunctuation(previous) && (start == cursor || text[start] in "/@$"))) break
      start--
    }
    if (start == cursor) return null
    val marker = text[start]
    if (marker != '/' && marker != '@' && marker != '$') return null

    var end = start + 1
    while (end < text.length && !text[end].isWhitespace()) {
      val ch = text[end]
      if (scriptPunctuation(ch) && (marker != '@' || end >= cursor)) break
      if (ch == '`' || (ch == '@' && marker != '@') || ch == ',' || ch == ';' || ch == ')' || ch == '!' || ch == '?') break
      if (marker == '/' && (ch == '/' || ch == '\\')) return null
      if (marker == '/' && ch == '.' && (end + 1 == text.length || text[end + 1].isWhitespace())) break
      if (marker == '@' && ch == ':' && end + 1 < text.length && (text[end + 1].isDigit() || text[end + 1] == '/')) return null
      if (marker == '$' && end == start + 1 && ch.isDigit()) return null
      end++
    }
    if (cursor > end || inCode(text, start)) return null
    return match(start, end)
  }

  @PublishedApi
  internal fun scriptPunctuation(ch: Char): Boolean = when (ch) {
    '،', '؛', '؟', '۔' -> true
    in '\u3000'..'\u303f', in '\uff00'..'\uffef' -> ch.category.code[0] in "PS"
    else -> false
  }

  @PublishedApi
  internal fun inCode(text: CharSequence, until: Int): Boolean {
    var fence = ' '
    var width = 0
    var inline = 0
    var lineStart = true
    var i = 0
    while (i < until) {
      val ch = text[i++]
      if (ch == '\n' || ch == '\r') {
        lineStart = true
        inline = 0
      } else if (ch == '`' || ch == '~') {
        val first = i - 1
        while (i < until && text[i] == ch) i++
        val count = i - first
        if (lineStart && count >= 3) {
          if (width == 0) {
            fence = ch
            width = count
          } else if (ch == fence && count >= width) {
            width = 0
          }
        } else if (width == 0 && ch == '`') {
          if (inline == 0) inline = count else if (inline == count) inline = 0
        }
        lineStart = false
      } else if (!ch.isWhitespace()) lineStart = false
    }
    return width != 0 || inline != 0
  }
}

data class Trigger(val marker: Char, val query: String, val start: Int, val end: Int, val promptStart: Boolean) {
  companion object {
    fun at(text: CharSequence, cursor: Int): Trigger? = TriggerParser.parse(text, cursor) { start, end ->
      var first = 0
      while (first < start && text[first].isWhitespace()) first++
      Trigger(text[start], text.substring(start + 1, cursor), start, end, first == start)
    }
  }

  fun select(text: CharSequence, item: Suggestion): ComposerEdit {
    val insertion = when (item.action) {
      BuiltIn.Model, BuiltIn.Clear, BuiltIn.Usage -> ""
      else -> when (item.kind) {
        Kind.Command -> "/${item.name}"
        Kind.Skill -> "\$${item.name}"
        Kind.File, Kind.Folder -> fileLink(item.name)
      }
    }
    val next = buildString {
      append(text, 0, start)
      append(insertion)
      if (insertion.isNotEmpty() && end == text.length) append(' ')
      append(text, end, text.length)
    }
    val advance = insertion.isNotEmpty() && (end == text.length || text[end].isWhitespace() ||
      item.kind == Kind.Command || item.kind == Kind.Skill)
    return ComposerEdit(next, start + insertion.length + if (advance) 1 else 0, item.action)
  }
}

data class ComposerEdit(val text: String, val cursor: Int, val action: BuiltIn?)
