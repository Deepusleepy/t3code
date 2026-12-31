package dev.deepu.fast.core.markdown

object InlineParser {
  private val EMPTY = MdInline("", emptyList())

  private val SPAN_COMPARATOR = Comparator<InlineSpan> { a, b ->
    val s = a.start.compareTo(b.start)
    if (s != 0) s else b.end.compareTo(a.end)
  }

  private val ASCII_PUNCT =
    BooleanArray(128).apply {
      for (c in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~") this[c.code] = true
    }

  private val SPECIAL_PLAIN =
    BooleanArray(128).apply {
      for (c in "*_~`[]!<>\\&\n") this[c.code] = true
    }

  fun parse(source: String): MdInline {
    if (source.isEmpty()) return EMPTY
    if (isPlain(source)) return MdInline(source, emptyList())
    val out = StringBuilder(source.length)
    val spans = ArrayList<InlineSpan>(8)
    render(tokenize(source, 0, source.length), out, spans)
    if (spans.size > 1) spans.sortWith(SPAN_COMPARATOR)
    return MdInline(out.toString(), if (spans.isEmpty()) emptyList() else spans)
  }

  private fun isPlain(source: String): Boolean {
    val len = source.length
    var i = 0
    while (i < len) {
      val c = source[i]
      val code = c.code
      if (code < 128) {
        if (SPECIAL_PLAIN[code]) return false
        if (c == 'h' && (source.startsWith("https://", i) || source.startsWith("http://", i))) return false
        if (c == 'w' && source.startsWith("www.", i)) return false
      }
      i++
    }
    return true
  }

  private sealed interface Node

  private class Text(val value: CharSequence, val start: Int = 0, val end: Int = value.length) : Node

  private class Code(val value: String) : Node

  private data object Break : Node

  private class Link(val url: String, val children: List<Node>) : Node

  private class Delim(val char: Char, val originalCount: Int, val canOpen: Boolean, val canClose: Boolean) : Node {
    var count = originalCount
    var previousOpener = -1
    var opened: ArrayList<StylePair>? = null
    var closed: ArrayList<StylePair>? = null
  }

  private class StylePair(val style: InlineStyle) {
    var start = 0
  }

  private fun tokenize(source: String, from: Int, to: Int): List<Node> {
    val nodes = ArrayList<Node>(16)
    val text = StringBuilder(to - from)
    var delimCount = 0
    var firstPossibleLink = -1

    var pending = 0

    fun flush() {
      if (text.length > pending) {
        nodes.add(Text(text, pending, text.length))
        pending = text.length
      }
    }

    var index = from
    while (index < to) {
      val char = source[index]
      when {
        char == '\\' && index + 1 < to && source[index + 1] == '\n' -> {
          flush()
          nodes.add(Break)
          index += 2
        }
        char == '\\' && index + 1 < to && isAsciiPunctuation(source[index + 1]) -> {
          text.append(source[index + 1])
          index += 2
        }
        char == '`' -> {
          val runEnd = runEnd(source, index, to, '`')
          val runLength = runEnd - index
          val close = findBacktickRun(source, runEnd, to, runLength)
          if (close < 0) {
            text.append(source, index, runEnd)
            index = runEnd
          } else {
            flush()
            nodes.add(Code(codeSpanContent(source, runEnd, close)))
            index = close + runLength
          }
        }
        char == '[' || (char == '!' && index + 1 < to && source[index + 1] == '[') -> {
          val open = if (char == '[') index else index + 1
          val labelEnd = if (open < firstPossibleLink) -1 else linkLabelEnd(source, open, to)
          val link = if (labelEnd < 0) null else parseLink(source, labelEnd, to)
          if (link == null) {
            if (labelEnd < 0 && firstPossibleLink < 0) firstPossibleLink = firstPossibleLinkOpen(source, open + 1, to)
            text.append(char)
            index++
          } else {
            flush()
            val children =
              if (char == '!') {
                val alt = plainText(source.substring(open + 1, link.labelEnd))
                listOf(Text(alt.ifEmpty { "image" }))
              } else {
                tokenize(source, open + 1, link.labelEnd)
              }
            nodes.add(Link(link.url, children))
            index = link.end
          }
        }
        char == '<' -> {
          val close = autolinkEnd(source, index + 1, to)
          val candidate = if (close >= 0) source.substring(index + 1, close) else null
          if (candidate != null && isAutolink(candidate)) {
            flush()
            val url = if (candidate.contains('@') && !candidate.contains(':')) "mailto:$candidate" else candidate
            nodes.add(Link(url, listOf(Text(candidate))))
            index = close + 1
          } else {
            text.append(char)
            index++
          }
        }
        char == '*' || char == '_' || char == '~' -> {
          val runEnd = runEnd(source, index, to, char)
          val count = runEnd - index
          val before = if (index > from) source[index - 1] else ' '
          val after = if (runEnd < to) source[runEnd] else ' '
          val left = !after.isWhitespace() && (!isPunctuation(after) || before.isWhitespace() || isPunctuation(before))
          val right = !before.isWhitespace() && (!isPunctuation(before) || after.isWhitespace() || isPunctuation(after))
          val canOpen: Boolean
          val canClose: Boolean
          when (char) {
            '_' -> {
              canOpen = left && (!right || isPunctuation(before))
              canClose = right && (!left || isPunctuation(after))
            }
            '~' -> {
              canOpen = left && count <= 2
              canClose = right && count <= 2
            }
            else -> {
              canOpen = left
              canClose = right
            }
          }
          if (!canOpen && !canClose) {
            text.append(source, index, runEnd)
          } else {
            flush()
            nodes.add(Delim(char, count, canOpen, canClose))
            delimCount++
          }
          index = runEnd
        }
        char == '\n' -> {
          var trimmed = text.length
          while (trimmed > pending && text[trimmed - 1] == ' ') trimmed--
          text.setLength(trimmed)
          flush()
          nodes.add(Break)
          index++
          while (index < to && source[index] == ' ') index++
        }
        char == '&' -> {
          val entity = decodeEntity(source, index, to)
          if (entity == null) {
            text.append(char)
            index++
          } else {
            text.append(entity.first)
            index = entity.second
          }
        }
        (char == 'h' || char == 'w') && autolinkBoundary(source, index, from) -> {
          val end = bareUrlEnd(source, index, to)
          if (end < 0) {
            text.append(char)
            index++
          } else {
            flush()
            val raw = source.substring(index, end)
            nodes.add(Link(if (raw.startsWith("www.")) "http://$raw" else raw, listOf(Text(raw))))
            index = end
          }
        }
        else -> {
          text.append(char)
          index++
        }
      }
    }
    flush()
    if (delimCount >= 2) processEmphasis(nodes, delimCount)
    return nodes
  }

  private fun processEmphasis(nodes: List<Node>, delimCount: Int) {
    val delims = ArrayList<Delim>(delimCount)
    for (i in nodes.indices) {
      val n = nodes[i]
      if (n is Delim) delims.add(n)
    }
    var lastOpener = -1
    var firstPossibleOpener: IntArray? = null
    for (closerIndex in delims.indices) {
      val closer = delims[closerIndex]
      while (closer.canClose && closer.count > 0 && lastOpener >= 0) {
        val lowerBound = firstPossibleOpener?.get(closerClass(closer)) ?: 0
        var openerIndex = lastOpener
        while (openerIndex >= lowerBound) {
          val candidate = delims[openerIndex]
          if (candidate.char == closer.char && compatible(candidate, closer)) break
          openerIndex = candidate.previousOpener
        }
        if (openerIndex < lowerBound) {
          val bounds = firstPossibleOpener ?: IntArray(14).also { firstPossibleOpener = it }
          bounds[closerClass(closer)] = closerIndex
          break
        }
        val opener = delims[openerIndex]
        val use =
          when {
            closer.char == '~' -> closer.count
            opener.count >= 2 && closer.count >= 2 -> 2
            else -> 1
          }
        val style =
          when {
            closer.char == '~' -> InlineStyle.Strike
            use == 2 -> InlineStyle.Bold
            else -> InlineStyle.Italic
          }
        opener.count -= use
        closer.count -= use
        val pair = StylePair(style)
        (opener.opened ?: ArrayList<StylePair>(1).also { opener.opened = it }).add(pair)
        (closer.closed ?: ArrayList<StylePair>(1).also { closer.closed = it }).add(pair)
        lastOpener = if (opener.count == 0) opener.previousOpener else openerIndex
      }
      if (closer.canOpen && closer.count > 0) {
        closer.previousOpener = lastOpener
        lastOpener = closerIndex
      }
    }
  }

  private fun closerClass(closer: Delim): Int =
    when (closer.char) {
      '*' -> (if (closer.canOpen) 3 else 0) + closer.originalCount % 3
      '_' -> 6 + (if (closer.canOpen) 3 else 0) + closer.originalCount % 3
      else -> 12 + (closer.count - 1)
    }

  private fun compatible(opener: Delim, closer: Delim): Boolean {
    if (closer.char == '~') return opener.count == closer.count
    if (!(opener.canClose || closer.canOpen)) return true
    val sum = opener.originalCount + closer.originalCount
    return sum % 3 != 0 || (opener.originalCount % 3 == 0 && closer.originalCount % 3 == 0)
  }

  private fun render(nodes: List<Node>, out: StringBuilder, spans: MutableList<InlineSpan>) {
    for (i in nodes.indices) {
      when (val node = nodes[i]) {
        is Text -> out.append(node.value, node.start, node.end)
        is Code -> {
          val start = out.length
          out.append(node.value)
          if (out.length > start) spans.add(InlineSpan(start, out.length, InlineStyle.Code))
        }
        Break -> out.append('\n')
        is Link -> {
          val start = out.length
          render(node.children, out, spans)
          if (out.length > start) spans.add(InlineSpan(start, out.length, InlineStyle.Link, node.url))
        }
        is Delim -> {
          val closed = node.closed
          if (closed != null) {
            for (j in closed.indices) {
              val pair = closed[j]
              if (out.length > pair.start) spans.add(InlineSpan(pair.start, out.length, pair.style))
            }
          }
          repeat(node.count) { out.append(node.char) }
          val opened = node.opened
          if (opened != null) {
            val pos = out.length
            for (j in opened.indices) opened[j].start = pos
          }
        }
      }
    }
  }

  private class LinkMatch(val labelEnd: Int, val url: String, val end: Int)

  private fun firstPossibleLinkOpen(source: String, from: Int, to: Int): Int {
    var first = to
    var closers = 0
    var unmatched = 0
    for (i in to - 2 downTo from) {
      when (source[i]) {
        ']' -> if (closers > 0 || source[i + 1] == '(') {
          closers++
          unmatched++
        }
        '[' -> if (unmatched > 0) {
          unmatched--
          first = i
        }
        '\\', '`' -> unmatched = closers
      }
    }
    return first
  }

  private fun linkLabelEnd(source: String, open: Int, to: Int): Int {
    var depth = 1
    var index = open + 1
    while (index < to) {
      when (source[index]) {
        '\\' -> index++
        '`' -> {
          val runEnd = runEnd(source, index, to, '`')
          val close = findBacktickRun(source, runEnd, to, runEnd - index)
          index = if (close < 0) runEnd - 1 else close + (runEnd - index) - 1
        }
        '[' -> depth++
        ']' -> if (--depth == 0) return index
      }
      index++
    }
    return -1
  }

  private fun parseLink(source: String, labelEnd: Int, to: Int): LinkMatch? {
    if (labelEnd + 1 >= to || source[labelEnd + 1] != '(') return null
    var cursor = labelEnd + 2
    while (cursor < to && source[cursor] == ' ') cursor++
    val url: String
    if (cursor < to && source[cursor] == '<') {
      val close = source.indexOf('>', cursor + 1)
      if (close < 0 || close >= to) return null
      url = source.substring(cursor + 1, close)
      cursor = close + 1
    } else {
      val start = cursor
      var parens = 0
      while (cursor < to) {
        val char = source[cursor]
        if (char == '\\' && cursor + 1 < to) {
          cursor += 2
          continue
        }
        if (char.isWhitespace()) break
        if (char == '(') parens++
        if (char == ')') {
          if (parens == 0) break
          parens--
        }
        cursor++
      }
      url = source.substring(start, cursor)
    }
    while (cursor < to && source[cursor] == ' ') cursor++
    if (cursor < to && (source[cursor] == '"' || source[cursor] == '\'')) {
      val quote = source[cursor]
      val close = source.indexOf(quote, cursor + 1)
      if (close < 0 || close >= to) return null
      cursor = close + 1
      while (cursor < to && source[cursor] == ' ') cursor++
    }
    if (cursor >= to || source[cursor] != ')') return null
    return LinkMatch(labelEnd, url, cursor + 1)
  }

  private fun plainText(source: String): String = parse(source).text

  private fun runEnd(source: String, start: Int, to: Int, char: Char): Int {
    var end = start
    while (end < to && source[end] == char) end++
    return end
  }

  private fun findBacktickRun(source: String, from: Int, to: Int, length: Int): Int {
    var index = from
    while (index < to) {
      val next = source.indexOf('`', index)
      if (next < 0 || next >= to) return -1
      val end = runEnd(source, next, to, '`')
      if (end - next == length) return next
      index = end
    }
    return -1
  }

  private fun codeSpanContent(source: String, start: Int, end: Int): String {
    var s = start
    var e = end
    var hasNewline = false
    for (i in s until e) {
      if (source[i] == '\n') {
        hasNewline = true
        break
      }
    }
    val raw =
      if (!hasNewline) {
        if (e - s >= 2 && source[s] == ' ' && source[e - 1] == ' ') {
          var nonSpace = false
          for (i in s + 1 until e - 1) {
            if (source[i] != ' ') {
              nonSpace = true
              break
            }
          }
          if (nonSpace) {
            s++
            e--
          }
        }
        return source.substring(s, e)
      } else {
        source.substring(s, e).replace('\n', ' ')
      }
    return if (raw.length >= 2 && raw[0] == ' ' && raw[raw.length - 1] == ' ' && raw.isNotBlank()) {
      raw.substring(1, raw.length - 1)
    } else {
      raw
    }
  }

  private fun autolinkEnd(source: String, from: Int, to: Int): Int {
    for (i in from until to) {
      val c = source[i]
      if (c == '>') return i
      if (c == '<' || (c !in '!'..'~' && c.isWhitespace())) return -1
    }
    return -1
  }

  private fun isAutolink(candidate: String): Boolean {
    if (candidate.isEmpty()) return false
    val colon = candidate.indexOf(':')
    if (colon in 2..32) {
      var ok = true
      for (i in 0 until colon) {
        val c = candidate[i]
        if (!(c.isLetterOrDigit() || c == '+' || c == '.' || c == '-')) {
          ok = false
          break
        }
      }
      if (ok) return true
    }
    val at = candidate.indexOf('@')
    return at > 0 && candidate.indexOf('.', at) > at + 1
  }

  private fun autolinkBoundary(source: String, index: Int, from: Int): Boolean {
    if (index > from) {
      val before = source[index - 1]
      if (!(before.isWhitespace() || before == '(' || before == '*' || before == '_' || before == '~')) return false
    }
    return source.startsWith("https://", index) || source.startsWith("http://", index) || source.startsWith("www.", index)
  }

  private fun bareUrlEnd(source: String, start: Int, to: Int): Int {
    var end = start
    while (end < to && !source[end].isWhitespace() && source[end] != '<' && source[end] != '`') end++
    var parensOpen = 0
    var parensClose = 0
    for (index in start until end) {
      val c = source[index]
      if (c == '(') parensOpen++
      else if (c == ')') parensClose++
    }
    while (end > start) {
      val last = source[end - 1]
      if (last == '?' || last == '!' || last == '.' || last == ',' || last == ':' || last == '*' || last == '_' || last == '~' || last == '\'' || last == '"') {
        end--
      } else if (last == ')' && parensClose > parensOpen) {
        parensClose--
        end--
      } else {
        break
      }
    }
    val prefixLength = if (source.startsWith("www.", start)) 4 else if (source.startsWith("https://", start)) 8 else 7
    if (end - start <= prefixLength) return -1
    return if (source[start + prefixLength].isLetterOrDigit()) end else -1
  }

  private val ENTITIES =
    mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0", "copy" to "©")

  private fun decodeEntity(source: String, start: Int, to: Int): kotlin.Pair<String, Int>? {
    val limit = minOf(to - 1, start + 10)
    var semicolon = start + 1
    while (semicolon <= limit && source[semicolon] != ';') semicolon++
    if (semicolon > limit) return null
    val name = source.substring(start + 1, semicolon)
    if (name.startsWith("#")) {
      val code =
        if (name.startsWith("#x") || name.startsWith("#X")) name.substring(2).toIntOrNull(16) else name.substring(1).toIntOrNull()
      if (code == null || code <= 0 || code > 0x10FFFF) return null
      return codePointString(code) to semicolon + 1
    }
    return ENTITIES[name]?.let { it to semicolon + 1 }
  }

  private fun codePointString(code: Int): String =
    if (code < 0x10000) {
      code.toChar().toString()
    } else {
      val offset = code - 0x10000
      charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar()).concatToString()
    }

  internal fun isAsciiPunctuation(char: Char): Boolean = char.code < 128 && ASCII_PUNCT[char.code]

  private fun isPunctuation(char: Char): Boolean {
    val code = char.code
    if (code < 128) return ASCII_PUNCT[code]
    return when (char.category) {
      CharCategory.CONNECTOR_PUNCTUATION,
      CharCategory.DASH_PUNCTUATION,
      CharCategory.START_PUNCTUATION,
      CharCategory.END_PUNCTUATION,
      CharCategory.INITIAL_QUOTE_PUNCTUATION,
      CharCategory.FINAL_QUOTE_PUNCTUATION,
      CharCategory.OTHER_PUNCTUATION,
      CharCategory.MATH_SYMBOL,
      CharCategory.CURRENCY_SYMBOL,
      CharCategory.MODIFIER_SYMBOL,
      CharCategory.OTHER_SYMBOL -> true
      else -> false
    }
  }
}
