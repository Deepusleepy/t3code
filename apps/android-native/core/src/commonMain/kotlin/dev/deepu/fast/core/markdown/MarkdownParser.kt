package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdListItem
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable

/**
 * Parsed markdown plus the source offset where each top-level block starts. When text grows by
 * appending, [MarkdownParser.parse] keeps every block but the last and re-parses from there.
 */
class MarkdownDocument internal constructor(
  val text: String,
  val blocks: List<MdBlock>,
  internal val blockStarts: IntArray,
  internal val blockHashes: LongArray = hashAll(blocks),
) {
  private companion object {
    fun hashAll(blocks: List<MdBlock>): LongArray {
      if (blocks.isEmpty()) return LongArray(0)
      val hasher = StableHasher()
      return LongArray(blocks.size) { index ->
        hasher.reset()
        BlockHash.block(hasher, blocks[index])
        hasher.finish()
      }
    }
  }
}

private class IntBuf(initialCapacity: Int = 16) {
  var data = IntArray(initialCapacity)
  var size = 0

  fun add(value: Int) {
    if (size == data.size) data = data.copyOf(data.size * 2)
    data[size++] = value
  }
}

object MarkdownParser {
  private val EMPTY = MarkdownDocument("", emptyList(), IntArray(0), LongArray(0))

  fun parse(text: String): List<MdBlock> = parse(text, null).blocks

  fun parse(text: String, previous: MarkdownDocument?): MarkdownDocument {
    if (text.isEmpty()) return EMPTY
    if (previous != null && previous.text.length <= text.length && previous.blocks.isNotEmpty()) {
      if (previous.text.length == text.length && previous.text == text) return previous
      if (text.startsWith(previous.text)) {
        val last = previous.blocks.size - 1
        val reuse = if (last > 0 && lastBlockMayJoinPrevious(previous, previous.blockStarts[last])) last - 1 else last
        val from = previous.blockStarts[reuse]
        val tail = parseFrom(text, from)
        val total = reuse + tail.blocks.size
        val blocks = ArrayList<MdBlock>(total)
        val hashes = LongArray(total)
        for (index in 0 until reuse) blocks.add(previous.blocks[index])
        previous.blockHashes.copyInto(hashes, 0, 0, reuse)
        for (index in tail.blocks.indices) {
          val block = tail.blocks[index]
          val target = reuse + index
          val old = if (target < previous.blocks.size) previous.blocks[target] else null
          val sameStart = target < previous.blockStarts.size && tail.blockStarts[index] == previous.blockStarts[target]
          val keep = old != null && sameStart && old == block
          blocks.add(if (keep) old!! else block)
          hashes[target] = if (keep) previous.blockHashes[target] else tail.blockHashes[index]
        }
        val starts = IntArray(total)
        previous.blockStarts.copyInto(starts, 0, 0, reuse)
        tail.blockStarts.copyInto(starts, reuse)
        return MarkdownDocument(text, blocks, starts, hashes)
      }
    }
    return parseFrom(text, 0)
  }

  private fun lastBlockMayJoinPrevious(previous: MarkdownDocument, start: Int): Boolean {
    val before = previous.blocks[previous.blocks.size - 2]
    if (before is MdCode || before is MdHeading || before == MdRule) return false
    val text = previous.text
    if (text.indexOf('\n', start) >= 0 || start < 2) return false
    val lineStart = text.lastIndexOf('\n', start - 2) + 1
    for (i in lineStart until start - 1) {
      if (!text[i].isWhitespace()) return true
    }
    return false
  }

  private fun parseFrom(text: String, from: Int): MarkdownDocument {
    val len = text.length
    val estLines = ((len - from) ushr 5) + 4
    val lines = ArrayList<String>(estLines)
    val lineStarts = IntBuf(estLines)
    var start = from
    while (start <= len) {
      val newline = text.indexOf('\n', start)
      val end = if (newline < 0) len else newline
      val trimmedEnd = if (end > start && text[end - 1] == '\r') end - 1 else end
      val raw = if (start == 0 && trimmedEnd == len) text else text.substring(start, trimmedEnd)
      lines.add(expandLeadingTabs(raw))
      lineStarts.add(start)
      if (newline < 0) break
      start = newline + 1
    }
    val blockLines = IntBuf(minOf(lines.size, 32).coerceAtLeast(4))
    val blocks = BlockParser(lines, blockLines).parse()
    val starts = IntArray(blockLines.size) { lineStarts.data[blockLines.data[it]] }
    return MarkdownDocument(text, blocks, starts)
  }

  private fun expandLeadingTabs(line: String): String {
    val len = line.length
    if (len == 0) return line
    val c0 = line[0]
    if (c0 != '\t' && c0 != ' ') return line
    var hasTab = false
    val limit = minOf(len, 4)
    for (i in 0 until limit) {
      val c = line[i]
      if (c == '\t') {
        hasTab = true
        break
      }
      if (c != ' ') return line
    }
    if (!hasTab) return line
    val out = StringBuilder(len + 8)
    var index = 0
    while (index < len && (line[index] == ' ' || line[index] == '\t')) {
      if (line[index] == '\t') {
        do out.append(' ') while (out.length % 4 != 0)
      } else {
        out.append(' ')
      }
      index++
    }
    out.append(line, index, len)
    return out.toString()
  }
}

private class ListMarker(
  val ordered: Boolean,
  val symbol: Char,
  val start: Int,
  val markerIndent: Int,
  val contentIndent: Int,
  val content: String,
)

private class BlockParser(private val lines: List<String>, private val blockStartLines: IntBuf?) {
  fun parse(): List<MdBlock> {
    val blocks = ArrayList<MdBlock>(minOf(lines.size, 32).coerceAtLeast(4))
    var index = 0
    val count = lines.size
    while (index < count) {
      val line = lines[index]
      if (isBlank(line)) {
        index++
        continue
      }
      blockStartLines?.add(index)
      index = parseBlock(index, blocks)
    }
    return blocks
  }

  private fun parseBlock(start: Int, out: MutableList<MdBlock>): Int {
    val line = lines[start]
    val indent = indentOf(line)
    if (indent >= 4) return parseIndentedCode(start, out)
    if (indent < line.length) {
      val first = line[indent]
      if (first == '`' || first == '~') {
        fence(line, indent)?.let { return parseFence(start, it, out) }
      } else if (first == '#') {
        atxHeading(line, indent)?.let {
          out.add(it)
          return start + 1
        }
      } else if (first == '*' || first == '-' || first == '_') {
        if (isThematicBreak(line, indent)) {
          out.add(MdRule)
          return start + 1
        }
      } else if (first == '>') {
        return parseQuote(start, out)
      }
      if (first == '-' || first == '*' || first == '+' || first in '0'..'9') {
        listMarker(line, indent)?.let { return parseList(start, it, out) }
      }
    }
    if (start + 1 < lines.size && line.indexOf('|') >= 0) {
      val table = tableAt(start)
      if (table != null) {
        out.add(table.first)
        return table.second
      }
    }
    return parseParagraph(start, out)
  }

  private fun parseIndentedCode(start: Int, out: MutableList<MdBlock>): Int {
    var end = start
    var lastContent = start
    while (end < lines.size && (isBlank(lines[end]) || indentOf(lines[end]) >= 4)) {
      if (!isBlank(lines[end])) lastContent = end
      end++
    }
    val code = StringBuilder()
    for (i in start..lastContent) {
      if (i > start) code.append('\n')
      val line = lines[i]
      if (line.length >= 4) code.append(line, 4, line.length)
    }
    out.add(MdCode(null, code.toString(), emptyList()))
    return lastContent + 1
  }

  private class Fence(val char: Char, val length: Int, val indent: Int, val language: String?)

  private fun fence(line: String, indent: Int = indentOf(line)): Fence? {
    if (indent > 3 || indent >= line.length) return null
    val char = line[indent]
    if (char != '`' && char != '~') return null
    var end = indent
    while (end < line.length && line[end] == char) end++
    val length = end - indent
    if (length < 3) return null
    val info = line.substring(end).trim()
    if (char == '`' && info.indexOf('`') >= 0) return null
    val language = info.substringBefore(' ').substringBefore('{').trim().ifEmpty { null }
    return Fence(char, length, indent, language)
  }

  private fun isFenceStart(line: String, indent: Int): Boolean {
    if (indent > 3 || indent >= line.length) return false
    val char = line[indent]
    if (char != '`' && char != '~') return false
    var end = indent
    while (end < line.length && line[end] == char) end++
    if (end - indent < 3) return false
    if (char == '`') {
      for (i in end until line.length) if (line[i] == '`') return false
    }
    return true
  }

  private fun parseFence(start: Int, fence: Fence, out: MutableList<MdBlock>): Int {
    val code = StringBuilder()
    var index = start + 1
    var first = true
    while (index < lines.size) {
      val line = lines[index]
      if (isClosingFence(line, fence)) {
        index++
        break
      }
      if (!first) code.append('\n')
      first = false
      var strip = 0
      while (strip < fence.indent && strip < line.length && line[strip] == ' ') strip++
      code.append(line, strip, line.length)
      index++
    }
    val text = code.toString()
    out.add(MdCode(fence.language, text, CodeHighlighter.highlight(fence.language, text)))
    return index
  }

  private fun isClosingFence(line: String, fence: Fence): Boolean {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length || line[indent] != fence.char) return false
    var end = indent
    while (end < line.length && line[end] == fence.char) end++
    if (end - indent < fence.length) return false
    for (i in end until line.length) if (!line[i].isWhitespace()) return false
    return true
  }

  private fun atxHeading(line: String, indent: Int = indentOf(line)): MdHeading? {
    if (indent > 3 || indent >= line.length || line[indent] != '#') return null
    var level = 0
    var index = indent
    while (index < line.length && line[index] == '#') {
      level++
      index++
    }
    if (level == 0 || level > 6) return null
    if (index < line.length && line[index] != ' ' && line[index] != '\t') return null
    var content = line.substring(index).trim()
    val closing = content.trimEnd('#')
    if (closing.length < content.length && (closing.isEmpty() || closing.endsWith(' '))) content = closing.trim()
    return MdHeading(level, InlineParser.parse(content))
  }

  private fun isAtxHeading(line: String, indent: Int): Boolean {
    if (indent > 3 || indent >= line.length || line[indent] != '#') return false
    var index = indent
    while (index < line.length && line[index] == '#') index++
    val level = index - indent
    if (level == 0 || level > 6) return false
    return index >= line.length || line[index] == ' ' || line[index] == '\t'
  }

  private fun isThematicBreak(line: String, indent: Int = indentOf(line)): Boolean {
    if (indent > 3 || indent >= line.length) return false
    val marker = line[indent]
    if (marker != '*' && marker != '-' && marker != '_') return false
    var count = 0
    for (i in indent until line.length) {
      val char = line[i]
      if (char == marker) count++
      else if (char != ' ' && char != '\t') return false
    }
    return count >= 3
  }

  private fun isQuote(line: String, indent: Int = indentOf(line)): Boolean =
    indent <= 3 && indent < line.length && line[indent] == '>'

  private fun stripQuote(line: String): String {
    val indent = indentOf(line)
    var index = indent + 1
    if (index < line.length && line[index] == ' ') index++
    return line.substring(index)
  }

  private fun parseQuote(start: Int, out: MutableList<MdBlock>): Int {
    val quoted = ArrayList<String>()
    var index = start
    while (index < lines.size) {
      val line = lines[index]
      if (isQuote(line)) {
        quoted.add(stripQuote(line))
      } else if (!isBlank(line) && quoted.isNotEmpty() && !isBlank(quoted.last()) && !startsBlock(line)) {
        quoted.add(line)
      } else {
        break
      }
      index++
    }
    out.add(MdQuote(BlockParser(quoted, null).parse()))
    return index
  }

  private fun listMarker(line: String, indent: Int = indentOf(line)): ListMarker? {
    if (indent > 3 || indent >= line.length) return null
    val first = line[indent]
    val ordered: Boolean
    val symbol: Char
    var number = 0
    val markerEnd: Int
    if (first == '-' || first == '*' || first == '+') {
      ordered = false
      symbol = first
      markerEnd = indent + 1
    } else if (first in '0'..'9') {
      var index = indent
      while (index < line.length && line[index] in '0'..'9' && index - indent < 9) {
        number = number * 10 + (line[index] - '0')
        index++
      }
      if (index >= line.length || (line[index] != '.' && line[index] != ')')) return null
      ordered = true
      symbol = line[index]
      markerEnd = index + 1
    } else {
      return null
    }
    if (markerEnd < line.length && line[markerEnd] != ' ') return null
    var spaces = 0
    while (markerEnd + spaces < line.length && line[markerEnd + spaces] == ' ') spaces++
    val rest = line.substring(markerEnd + spaces)
    val padding = if (rest.isEmpty() || spaces > 4) 1 else spaces
    val content = if (spaces > 4) line.substring(markerEnd + 1) else rest
    return ListMarker(ordered, symbol, number, indent, markerEnd + padding, content)
  }

  private fun isListMarker(line: String, indent: Int, paragraphInterrupt: Boolean): Boolean {
    if (indent > 3 || indent >= line.length) return false
    val first = line[indent]
    val ordered: Boolean
    var number = 0
    val markerEnd: Int
    if (first == '-' || first == '*' || first == '+') {
      ordered = false
      markerEnd = indent + 1
    } else if (first in '0'..'9') {
      var index = indent
      while (index < line.length && line[index] in '0'..'9' && index - indent < 9) {
        number = number * 10 + (line[index] - '0')
        index++
      }
      if (index >= line.length || (line[index] != '.' && line[index] != ')')) return false
      ordered = true
      markerEnd = index + 1
    } else {
      return false
    }
    if (markerEnd < line.length && line[markerEnd] != ' ') return false
    if (!paragraphInterrupt) return true
    if (ordered && number != 1) return false
    for (i in markerEnd until line.length) if (!line[i].isWhitespace()) return true
    return false
  }

  private fun parseList(start: Int, first: ListMarker, out: MutableList<MdBlock>): Int {
    val items = ArrayList<MdListItem>()
    var index = start
    var marker: ListMarker? = first
    while (marker != null) {
      val itemLines = ArrayList<String>(4)
      itemLines.add(marker.content)
      var cursor = index + 1
      while (cursor < lines.size) {
        val line = lines[cursor]
        if (isBlank(line)) {
          itemLines.add("")
          cursor++
          continue
        }
        if (indentOf(line) >= marker.contentIndent) {
          itemLines.add(line.substring(marker.contentIndent))
          cursor++
          continue
        }
        if (!isBlank(itemLines.last()) && !startsBlock(line) && !lastLineIsFenceOpen(itemLines)) {
          itemLines.add(line.trimStart())
          cursor++
          continue
        }
        break
      }
      while (itemLines.size > 1 && isBlank(itemLines.last())) itemLines.removeAt(itemLines.size - 1)
      var checked: Boolean? = null
      val head = itemLines[0]
      if (head.length >= 3 && head[0] == '[' && head[2] == ']' && (head.length == 3 || head[3] == ' ')) {
        when (head[1]) {
          ' ' -> checked = false
          'x', 'X' -> checked = true
        }
        if (checked != null) itemLines[0] = head.substring(minOf(4, head.length))
      }
      items.add(MdListItem(checked, BlockParser(itemLines, null).parse()))
      index = cursor
      val next = if (index < lines.size) listMarker(lines[index]) else null
      marker =
        if (next != null && next.ordered == first.ordered && next.symbol == first.symbol && !isThematicBreak(lines[index])) {
          next
        } else {
          null
        }
    }
    out.add(MdList(first.ordered, if (first.ordered) first.start else 1, items))
    return index
  }

  private fun lastLineIsFenceOpen(itemLines: List<String>): Boolean {
    var open: Fence? = null
    for (i in itemLines.indices) {
      val line = itemLines[i]
      val current = open
      if (current == null) {
        open = fence(line)
      } else if (isClosingFence(line, current)) {
        open = null
      }
    }
    return open != null
  }

  private fun tableAt(start: Int): kotlin.Pair<MdTable, Int>? {
    val delimiter = lines.getOrNull(start + 1) ?: return null
    val delimCells = delimiterRowCells(delimiter) ?: return null
    val header = splitRow(lines[start])
    if (delimCells.size != header.size) return null
    val rows = ArrayList<List<dev.deepu.fast.core.model.MdInline>>()
    var index = start + 2
    while (index < lines.size) {
      val line = lines[index]
      if (isBlank(line) || startsBlock(line)) break
      val cells = splitRow(line)
      rows.add(List(header.size) { InlineParser.parse(if (it < cells.size) cells[it] else "") })
      index++
    }
    return MdTable(header.map(InlineParser::parse), rows) to index
  }

  private fun delimiterRowCells(line: String): List<String>? {
    if (indentOf(line) > 3 || line.indexOf('-') < 0) return null
    val cells = splitRow(line)
    if (cells.isEmpty()) return null
    if (cells.size <= 1 && line.indexOf('|') < 0) return null
    for (i in cells.indices) {
      val cell = cells[i]
      var s = 0
      var e = cell.length
      while (s < e && cell[s].isWhitespace()) s++
      while (e > s && cell[e - 1].isWhitespace()) e--
      if (s == e) return null
      if (cell[s] == ':') s++
      if (e > s && cell[e - 1] == ':') e--
      if (s == e) return null
      for (j in s until e) if (cell[j] != '-') return null
    }
    return cells
  }

  private fun splitRow(line: String): List<String> {
    var s = 0
    var e = line.length
    while (s < e && line[s].isWhitespace()) s++
    while (e > s && line[e - 1].isWhitespace()) e--
    if (s < e && line[s] == '|') s++
    if (e > s && line[e - 1] == '|' && !(e - 2 >= s && line[e - 2] == '\\')) e--
    val cells = ArrayList<String>(4)
    var cellBuf: StringBuilder? = null
    var sliceStart = s
    var inCode = false
    var index = s
    while (index < e) {
      val char = line[index]
      when {
        char == '\\' && index + 1 < e && line[index + 1] == '|' -> {
          val b = cellBuf ?: StringBuilder(e - sliceStart).also { it.append(line, sliceStart, index); cellBuf = it }
          b.append('|')
          index += 2
          continue
        }
        char == '`' -> {
          inCode = !inCode
          cellBuf?.append(char)
        }
        char == '|' && !inCode -> {
          val b = cellBuf
          if (b != null) {
            cells.add(b.toString().trim())
            b.setLength(0)
            cellBuf = null
          } else {
            cells.add(trimmedSlice(line, sliceStart, index))
          }
          sliceStart = index + 1
        }
        else -> cellBuf?.append(char)
      }
      index++
    }
    val b = cellBuf
    cells.add(if (b != null) b.toString().trim() else trimmedSlice(line, sliceStart, e))
    return cells
  }

  private fun trimmedSlice(line: String, start: Int, end: Int): String {
    var s = start
    var e = end
    while (s < e && line[s].isWhitespace()) s++
    while (e > s && line[e - 1].isWhitespace()) e--
    return if (s == e) "" else line.substring(s, e)
  }

  private fun parseParagraph(start: Int, out: MutableList<MdBlock>): Int {
    val firstTrimmed = lines[start].trim()
    var index = start + 1
    var setextLevel = 0
    var multi: StringBuilder? = null
    while (index < lines.size) {
      val line = lines[index]
      if (isBlank(line)) break
      val level = setextLevel(line)
      if (level > 0) {
        setextLevel = level
        index++
        break
      }
      if (line.indexOf('|') >= 0 && index + 1 < lines.size) {
        val delim = delimiterRowCells(lines[index + 1])
        if (delim != null && delim.size == splitRow(line).size) break
      }
      if (interruptsParagraph(line)) break
      val sb = multi ?: StringBuilder(firstTrimmed.length + line.length + 1).also { it.append(firstTrimmed); multi = it }
      sb.append('\n').append(line.trim())
      index++
    }
    val content = multi?.toString() ?: firstTrimmed
    if (setextLevel > 0) {
      out.add(MdHeading(setextLevel, InlineParser.parse(content)))
      return index
    }
    out.add(standaloneImage(content) ?: MdParagraph(InlineParser.parse(content)))
    return index
  }

  private fun setextLevel(line: String): Int {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length) return 0
    val first = line[indent]
    if (first != '=' && first != '-') return 0
    var end = line.length
    while (end > indent && line[end - 1].isWhitespace()) end--
    for (i in indent until end) if (line[i] != first) return 0
    return if (first == '=') 1 else 2
  }

  private fun standaloneImage(content: String): MdImage? {
    if (content.length < 5 || content[0] != '!' || content[1] != '[' || content[content.length - 1] != ')') return null
    val labelEnd = content.indexOf("](")
    if (labelEnd < 0 || content.indexOf('\n') >= 0) return null
    val url = content.substring(labelEnd + 2, content.length - 1).trim().substringBefore(' ').removeSurrounding("<", ">")
    if (url.isEmpty() || url.indexOf(')') >= 0) return null
    return MdImage(url, content.substring(2, labelEnd))
  }

  private fun interruptsParagraph(line: String): Boolean {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length) return false
    return when (line[indent]) {
      '`', '~' -> isFenceStart(line, indent)
      '#' -> isAtxHeading(line, indent)
      '>' -> true
      '*', '-' -> isThematicBreak(line, indent) || isListMarker(line, indent, paragraphInterrupt = true)
      '_' -> isThematicBreak(line, indent)
      '+' -> isListMarker(line, indent, paragraphInterrupt = true)
      in '0'..'9' -> isListMarker(line, indent, paragraphInterrupt = true)
      else -> false
    }
  }

  private fun startsBlock(line: String): Boolean {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length) return false
    return when (line[indent]) {
      '`', '~' -> isFenceStart(line, indent)
      '#' -> isAtxHeading(line, indent)
      '>' -> true
      '*', '-' -> isThematicBreak(line, indent) || isListMarker(line, indent, paragraphInterrupt = false)
      '_' -> isThematicBreak(line, indent)
      '+' -> isListMarker(line, indent, paragraphInterrupt = false)
      in '0'..'9' -> isListMarker(line, indent, paragraphInterrupt = false)
      else -> false
    }
  }

  private fun indentOf(line: String): Int {
    var index = 0
    val len = line.length
    while (index < len && line[index] == ' ') index++
    return index
  }

  private fun isBlank(line: String): Boolean {
    for (i in 0 until line.length) if (!line[i].isWhitespace()) return false
    return true
  }
}
