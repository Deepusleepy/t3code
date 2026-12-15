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
  internal val blockHashes: LongArray = LongArray(blocks.size) { BlockHash.of(blocks[it]) },
)

object MarkdownParser {
  private val EMPTY = MarkdownDocument("", emptyList(), IntArray(0))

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
        val blocks = ArrayList<MdBlock>(reuse + tail.blocks.size)
        val hashes = LongArray(reuse + tail.blocks.size)
        for (index in 0 until reuse) blocks.add(previous.blocks[index])
        previous.blockHashes.copyInto(hashes, 0, 0, reuse)
        tail.blocks.forEachIndexed { index, block ->
          val old = previous.blocks.getOrNull(reuse + index)
          val sameStart = reuse + index < previous.blockStarts.size && tail.blockStarts[index] == previous.blockStarts[reuse + index]
          val keep = old != null && sameStart && old == block
          blocks.add(if (keep) old!! else block)
          hashes[reuse + index] = if (keep) previous.blockHashes[reuse + index] else tail.blockHashes[index]
        }
        val starts = IntArray(reuse + tail.blockStarts.size)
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
    return text.substring(lineStart, start - 1).isNotBlank()
  }

  private fun parseFrom(text: String, from: Int): MarkdownDocument {
    val lines = ArrayList<String>()
    val lineStarts = ArrayList<Int>()
    var start = from
    while (start <= text.length) {
      val newline = text.indexOf('\n', start)
      val end = if (newline < 0) text.length else newline
      val raw = if (end > start && text[end - 1] == '\r') text.substring(start, end - 1) else text.substring(start, end)
      lines.add(expandLeadingTabs(raw))
      lineStarts.add(start)
      if (newline < 0) break
      start = newline + 1
    }
    val blockLines = ArrayList<Int>()
    val blocks = BlockParser(lines, blockLines).parse()
    val starts = IntArray(blockLines.size) { lineStarts[blockLines[it]] }
    return MarkdownDocument(text, blocks, starts)
  }

  private fun expandLeadingTabs(line: String): String {
    if (!line.startsWith('\t') && !line.startsWith(" \t") && !line.startsWith("  \t") && !line.startsWith("   \t")) {
      return line
    }
    val out = StringBuilder(line.length + 8)
    var index = 0
    while (index < line.length && (line[index] == ' ' || line[index] == '\t')) {
      if (line[index] == '\t') {
        do out.append(' ') while (out.length % 4 != 0)
      } else {
        out.append(' ')
      }
      index++
    }
    out.append(line, index, line.length)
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

private class BlockParser(private val lines: List<String>, private val blockStartLines: MutableList<Int>?) {
  fun parse(): List<MdBlock> {
    val blocks = ArrayList<MdBlock>()
    var index = 0
    while (index < lines.size) {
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
    fence(line)?.let { return parseFence(start, it, out) }
    atxHeading(line)?.let {
      out.add(it)
      return start + 1
    }
    if (isThematicBreak(line)) {
      out.add(MdRule)
      return start + 1
    }
    if (isQuote(line)) return parseQuote(start, out)
    listMarker(line)?.let { return parseList(start, it, out) }
    if (start + 1 < lines.size && line.contains('|')) {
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
    val code = (start..lastContent).joinToString("\n") { lines[it].let { line -> if (line.length >= 4) line.substring(4) else "" } }
    out.add(MdCode(null, code, emptyList()))
    return lastContent + 1
  }

  private class Fence(val char: Char, val length: Int, val indent: Int, val language: String?)

  private fun fence(line: String): Fence? {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length) return null
    val char = line[indent]
    if (char != '`' && char != '~') return null
    var end = indent
    while (end < line.length && line[end] == char) end++
    val length = end - indent
    if (length < 3) return null
    val info = line.substring(end).trim()
    if (char == '`' && info.contains('`')) return null
    val language = info.substringBefore(' ').substringBefore('{').trim().ifEmpty { null }
    return Fence(char, length, indent, language)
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
    if (indent > 3) return false
    var end = indent
    while (end < line.length && line[end] == fence.char) end++
    return end - indent >= fence.length && line.substring(end).isBlank()
  }

  private fun atxHeading(line: String): MdHeading? {
    val indent = indentOf(line)
    if (indent > 3) return null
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

  private fun isThematicBreak(line: String): Boolean {
    if (indentOf(line) > 3) return false
    var marker = ' '
    var count = 0
    for (char in line) {
      when {
        char == ' ' || char == '\t' -> continue
        char != '*' && char != '-' && char != '_' -> return false
        marker == ' ' -> {
          marker = char
          count = 1
        }
        char != marker -> return false
        else -> count++
      }
    }
    return count >= 3
  }

  private fun isQuote(line: String): Boolean {
    val indent = indentOf(line)
    return indent <= 3 && indent < line.length && line[indent] == '>'
  }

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

  private fun listMarker(line: String): ListMarker? {
    val indent = indentOf(line)
    if (indent > 3 || indent >= line.length) return null
    val first = line[indent]
    val ordered: Boolean
    val symbol: Char
    var number = 0
    var markerEnd: Int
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

  private fun parseList(start: Int, first: ListMarker, out: MutableList<MdBlock>): Int {
    val items = ArrayList<MdListItem>()
    var index = start
    var marker: ListMarker? = first
    while (marker != null) {
      val itemLines = ArrayList<String>()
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
    for (line in itemLines) {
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
    val header = splitRow(lines[start])
    val delimiter = lines.getOrNull(start + 1) ?: return null
    if (!isDelimiterRow(delimiter)) return null
    if (splitRow(delimiter).size != header.size) return null
    val rows = ArrayList<List<dev.deepu.fast.core.model.MdInline>>()
    var index = start + 2
    while (index < lines.size) {
      val line = lines[index]
      if (isBlank(line) || startsBlock(line)) break
      val cells = splitRow(line)
      rows.add(List(header.size) { InlineParser.parse(cells.getOrNull(it) ?: "") })
      index++
    }
    return MdTable(header.map(InlineParser::parse), rows) to index
  }

  private fun isDelimiterRow(line: String): Boolean {
    if (indentOf(line) > 3 || !line.contains('-')) return false
    val cells = splitRow(line)
    if (cells.isEmpty()) return false
    return cells.all { cell ->
      val trimmed = cell.trim()
      trimmed.isNotEmpty() && trimmed.trim(':').let { it.isNotEmpty() && it.all { char -> char == '-' } }
    } && (line.contains('|') || cells.size > 1)
  }

  private fun splitRow(line: String): List<String> {
    var content = line.trim()
    if (content.startsWith('|')) content = content.substring(1)
    if (content.endsWith('|') && !content.endsWith("\\|")) content = content.substring(0, content.length - 1)
    val cells = ArrayList<String>()
    val cell = StringBuilder()
    var inCode = false
    var index = 0
    while (index < content.length) {
      val char = content[index]
      when {
        char == '\\' && index + 1 < content.length && content[index + 1] == '|' -> {
          cell.append('|')
          index++
        }
        char == '`' -> {
          inCode = !inCode
          cell.append(char)
        }
        char == '|' && !inCode -> {
          cells.add(cell.toString().trim())
          cell.setLength(0)
        }
        else -> cell.append(char)
      }
      index++
    }
    cells.add(cell.toString().trim())
    return cells
  }

  private fun parseParagraph(start: Int, out: MutableList<MdBlock>): Int {
    val text = StringBuilder(lines[start].trim())
    var index = start + 1
    var setextLevel = 0
    while (index < lines.size) {
      val line = lines[index]
      if (isBlank(line)) break
      val level = setextLevel(line)
      if (level > 0) {
        setextLevel = level
        index++
        break
      }
      if (line.contains('|') && index + 1 < lines.size && isDelimiterRow(lines[index + 1]) &&
        splitRow(lines[index + 1]).size == splitRow(line).size
      ) {
        break
      }
      if (interruptsParagraph(line)) break
      text.append('\n').append(line.trim())
      index++
    }
    val content = text.toString()
    if (setextLevel > 0) {
      out.add(MdHeading(setextLevel, InlineParser.parse(content)))
      return index
    }
    out.add(standaloneImage(content) ?: MdParagraph(InlineParser.parse(content)))
    return index
  }

  private fun setextLevel(line: String): Int {
    if (indentOf(line) > 3) return 0
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return 0
    return when {
      trimmed.all { it == '=' } -> 1
      trimmed.all { it == '-' } -> 2
      else -> 0
    }
  }

  private fun standaloneImage(content: String): MdImage? {
    if (!content.startsWith("![") || !content.endsWith(")")) return null
    val labelEnd = content.indexOf("](")
    if (labelEnd < 0 || content.indexOf('\n') >= 0) return null
    val url = content.substring(labelEnd + 2, content.length - 1).trim().substringBefore(' ').removeSurrounding("<", ">")
    if (url.isEmpty() || url.contains(')')) return null
    return MdImage(url, content.substring(2, labelEnd))
  }

  private fun interruptsParagraph(line: String): Boolean {
    if (indentOf(line) > 3) return false
    if (fence(line) != null || atxHeading(line) != null || isThematicBreak(line) || isQuote(line)) return true
    val marker = listMarker(line) ?: return false
    return marker.content.isNotBlank() && (!marker.ordered || marker.start == 1)
  }

  private fun startsBlock(line: String): Boolean =
    indentOf(line) <= 3 &&
      (fence(line) != null || atxHeading(line) != null || isThematicBreak(line) || isQuote(line) || listMarker(line) != null)

  private fun indentOf(line: String): Int {
    var index = 0
    while (index < line.length && line[index] == ' ') index++
    return index
  }

  private fun isBlank(line: String): Boolean = line.isBlank()
}
