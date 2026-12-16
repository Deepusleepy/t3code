package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable
import dev.deepu.fast.core.present.ChunkedList

/**
 * Markdown parsed while its text streams in. [blocks] are the blocks of [source]; every block but
 * the last is settled, and the last is re-parsed as text is appended.
 */
class StreamingMarkdown internal constructor(
  val source: TextChunks,
  internal val blocks: ChunkedList<MdBlock>,
  internal val openStart: Int,
  internal val joinStart: Int,
  internal val openHead: String,
  internal val openFence: Boolean,
  internal val afterText: Boolean,
  internal val cost: Long,
) {
  internal val openLength: Int
    get() = if (openFence) openHead.length + fenceCode().length else openHead.length

  internal fun fenceCode(): String = (blocks[blocks.size - 1] as MdCode).code
}

internal object MarkdownLimits {
  const val MAX_TEXT_CHARS = 65_536
  const val MAX_LINE_CHARS = 8_192
  const val MAX_NESTING = 16
  const val MAX_HIGHLIGHT_CHARS = 32_768
  const val MAX_TABLE_COLUMNS = 64
}

internal object StreamingParser {
  /** A full parse of [text], or null when the text is over a guard and stays plain. */
  fun parse(text: TextChunks): StreamingMarkdown? {
    if (text.length > MarkdownLimits.MAX_TEXT_CHARS) return null
    val whole = text.toString()
    if (longestLine(whole, 0, 0) > MarkdownLimits.MAX_LINE_CHARS) return null
    return settle(text, ChunkedList.empty(), 0, 0, whole, -1, false)
  }

  /**
   * [previous] grown to [text], which must be [previous]'s text with [added] appended. Null when
   * the grown text is over a guard and stays plain.
   */
  fun append(previous: StreamingMarkdown, text: TextChunks, added: String = text.slice(previous.source.length, text.length)): StreamingMarkdown? {
    val before = previous.source.length
    require(text.length == before + added.length) { "text grew from $before to ${text.length} by ${added.length}" }
    if (added.isEmpty()) return previous
    if (text.length > MarkdownLimits.MAX_TEXT_CHARS) return null
    val count = previous.blocks.size
    if (previous.openFence) {
      val code = previous.blocks[count - 1] as MdCode
      val lineStart = code.code.lastIndexOf('\n') + 1
      if (longestLine(added, 0, code.code.length - lineStart) > MarkdownLimits.MAX_LINE_CHARS) return null
      if (added.indexOf('\t') < 0 && added.indexOf('\r') < 0 && !closesFence(previous.openHead, code.code, lineStart, added)) {
        val grown = MdCode(code.language, code.code + added, emptyList())
        val cost = previous.cost + 4L * added.length
        return StreamingMarkdown(text, previous.blocks.set(count - 1, grown), previous.openStart, previous.joinStart, previous.openHead, true, previous.afterText, cost)
      }
      val open = previous.openHead + code.code + added
      return settle(text, previous.blocks, count - 1, previous.openStart, open, previous.joinStart, previous.afterText, previous)
    }
    val lastLine = previous.openHead.lastIndexOf('\n') + 1
    if (longestLine(added, 0, previous.openHead.length - lastLine) > MarkdownLimits.MAX_LINE_CHARS) return null
    val open = previous.openHead + added
    if (count > 0 && growsOpenParagraph(previous, lastLine, added)) {
      val paragraph = MdParagraph(StreamingInline.parse(paragraphContent(open)))
      val cost = previous.cost + 2L * added.length - MarkdownCost.block(previous.blocks[count - 1]) + MarkdownCost.block(paragraph)
      return StreamingMarkdown(text, previous.blocks.set(count - 1, paragraph), previous.openStart, previous.joinStart, open, false, previous.afterText, cost)
    }
    return if (count >= 2 && mayJoinPrevious(previous)) {
      val slice = text.slice(previous.joinStart, previous.openStart) + open
      settle(text, previous.blocks, count - 2, previous.joinStart, slice, -1, false, previous)
    } else {
      settle(text, previous.blocks, maxOf(count - 1, 0), previous.openStart, open, previous.joinStart, previous.afterText, previous)
    }
  }

  fun mayCloseFence(previous: StreamingMarkdown, added: String): Boolean {
    if (previous.openFence) {
      val code = previous.fenceCode()
      return closesFence(previous.openHead, code, code.lastIndexOf('\n') + 1, added)
    }
    val open = previous.openHead
    var run = 0
    var marker = ' '
    for (at in maxOf(0, open.length - 2) until open.length + added.length) {
      val char = if (at < open.length) open[at] else added[at - open.length]
      if (char == '`' || char == '~') {
        run = if (char == marker) run + 1 else 1
        marker = char
        if (run >= 3) return true
      } else {
        run = 0
        marker = ' '
      }
    }
    return false
  }

  private fun settle(
    source: TextChunks,
    kept: ChunkedList<MdBlock>,
    reuse: Int,
    from: Int,
    slice: String,
    joinBefore: Int,
    afterTextBefore: Boolean,
    previous: StreamingMarkdown? = null,
  ): StreamingMarkdown {
    val lines = ArrayList<String>(((slice.length ushr 5) + 4))
    val lineStarts = IntBuf(lines.size + 4)
    var start = 0
    val length = slice.length
    while (start <= length) {
      val newline = slice.indexOf('\n', start)
      val end = if (newline < 0) length else newline
      val trimmedEnd = if (end > start && slice[end - 1] == '\r') end - 1 else end
      lines.add(MarkdownParser.expandLeadingTabs(if (start == 0 && trimmedEnd == length) slice else slice.substring(start, trimmedEnd)))
      lineStarts.add(start)
      if (newline < 0) break
      start = newline + 1
    }
    val blockLines = IntBuf(8)
    val parsed = BlockParser(lines, blockLines, 1).parse()
    val tail = ArrayList<MdBlock>(parsed.size)
    var cost = 2L * source.length
    if (previous != null) {
      cost += previous.cost - 2L * previous.source.length
      for (index in reuse until previous.blocks.size) cost -= MarkdownCost.block(previous.blocks[index])
    }
    for (i in parsed.indices) {
      val block = parsed[i]
      val target = reuse + i
      val at = from + lineStarts.data[blockLines.data[i]]
      val old = previous?.let { if (target < it.blocks.size && at == startOf(it, target)) it.blocks[target] else null }
      val chosen = if (old != null && old == block) old else block
      cost += MarkdownCost.block(chosen)
      tail.add(chosen)
    }
    val blocks = kept.withTail(reuse, tail)
    if (parsed.isEmpty()) {
      return StreamingMarkdown(source, blocks, from, if (reuse > 0) joinBefore else -1, slice, false, afterTextBefore, cost)
    }
    val openAt = lineStarts.data[blockLines.data[parsed.size - 1]]
    val openStart = from + openAt
    val joinStart = if (parsed.size >= 2) from + lineStarts.data[blockLines.data[parsed.size - 2]] else joinBefore
    val open = if (openAt == 0) slice else slice.substring(openAt)
    val afterText = if (openAt == 0) afterTextBefore else lineBeforeHasText(slice, openAt)
    val fence = isPlainOpenFence(parsed.last(), open)
    val head = if (fence) open.substring(0, open.indexOf('\n') + 1) else open
    return StreamingMarkdown(source, blocks, openStart, joinStart, head, fence, afterText, cost)
  }

  private fun growsOpenParagraph(previous: StreamingMarkdown, lastLine: Int, added: String): Boolean {
    if (previous.blocks[previous.blocks.size - 1] !is MdParagraph) return false
    if (added.indexOf('\n') >= 0 || added.indexOf('\r') >= 0 || added.indexOf('\t') >= 0) return false
    return isSettledText(previous.openHead, lastLine)
  }

  private fun isSettledText(open: String, start: Int): Boolean {
    if (start >= open.length) return false
    val first = open[start]
    if (first.isLetter()) return true
    return when (first) {
      '>' -> false
      '!' -> start > 0 || (start + 1 < open.length && open[start + 1] != '[')
      '`', '~' -> {
        var end = start
        while (end < open.length && open[end] == first) end++
        end - start < 3 && end < open.length
      }
      '#' -> {
        var end = start
        while (end < open.length && open[end] == '#') end++
        end - start > 6 || (end < open.length && open[end] != ' ')
      }
      '*', '-', '_', '+', '=', '|', ':' -> start + 1 < open.length && !open[start + 1].isWhitespace() && hasLetterOrDigit(open, start)
      in '0'..'9' -> {
        var end = start
        while (end < open.length && open[end] in '0'..'9') end++
        when {
          end >= open.length -> false
          open[end] != '.' && open[end] != ')' -> true
          else -> end + 1 < open.length && open[end + 1] != ' '
        }
      }
      else -> !first.isWhitespace()
    }
  }

  private fun hasLetterOrDigit(text: String, from: Int): Boolean {
    for (at in from until text.length) if (text[at].isLetterOrDigit()) return true
    return false
  }

  private fun paragraphContent(open: String): String {
    if (open.indexOf('\n') < 0) return open.trim()
    val content = StringBuilder(open.length)
    var start = 0
    while (true) {
      val newline = open.indexOf('\n', start)
      val end = if (newline < 0) open.length else newline
      var s = start
      var e = end
      while (s < e && open[s].isWhitespace()) s++
      while (e > s && open[e - 1].isWhitespace()) e--
      if (start > 0) content.append('\n')
      content.append(open, s, e)
      if (newline < 0) return content.toString()
      start = newline + 1
    }
  }

  private fun startOf(markdown: StreamingMarkdown, index: Int): Int =
    when (index) {
      markdown.blocks.size - 1 -> markdown.openStart
      markdown.blocks.size - 2 -> markdown.joinStart
      else -> -1
    }

  private fun mayJoinPrevious(previous: StreamingMarkdown): Boolean {
    val before = previous.blocks[previous.blocks.size - 2]
    if (before is MdCode || before is MdHeading || before == MdRule) return false
    if (previous.joinStart < 0 || previous.openStart < 2) return false
    return previous.afterText && previous.openHead.indexOf('\n') < 0
  }

  private fun lineBeforeHasText(slice: String, lineStart: Int): Boolean {
    if (lineStart < 2) return false
    val start = slice.lastIndexOf('\n', lineStart - 2) + 1
    for (i in start until lineStart - 1) if (!slice[i].isWhitespace()) return true
    return false
  }

  private fun isPlainOpenFence(last: MdBlock, open: String): Boolean {
    if (last !is MdCode || last.highlights.isNotEmpty()) return false
    val firstBreak = open.indexOf('\n')
    if (firstBreak < 0) return false
    val char = open[0]
    if (char != '`' && char != '~') return false
    var run = 0
    while (run < firstBreak && open[run] == char) run++
    if (run < 3) return false
    if (open.indexOf('\t') >= 0 || open.indexOf('\r') >= 0) return false
    return !closesFence(open, open, firstBreak + 1, "")
  }

  private fun closesFence(fenceLine: String, code: String, from: Int, added: String): Boolean {
    val char = fenceLine[0]
    var run = 0
    while (run < fenceLine.length && fenceLine[run] == char) run++
    var start = from
    while (true) {
      val newline = code.indexOf('\n', start)
      if (newline < 0) break
      if (isClosingLine(code, start, newline - start, "", 0, char, run)) return true
      start = newline + 1
    }
    val firstBreak = added.indexOf('\n')
    if (isClosingLine(code, start, code.length - start, added, if (firstBreak < 0) added.length else firstBreak, char, run)) return true
    if (firstBreak < 0) return false
    start = firstBreak + 1
    while (true) {
      val newline = added.indexOf('\n', start)
      val end = if (newline < 0) added.length else newline
      if (isClosingLine(added, start, end - start, "", 0, char, run)) return true
      if (newline < 0) return false
      start = newline + 1
    }
  }

  private fun isClosingLine(text: String, from: Int, textChars: Int, rest: String, restChars: Int, char: Char, length: Int): Boolean {
    val end = textChars + restChars
    var at = 0
    while (at < end && lineChar(text, from, textChars, rest, at) == ' ') at++
    if (at > 3 || at >= end || lineChar(text, from, textChars, rest, at) != char) return false
    val runStart = at
    while (at < end && lineChar(text, from, textChars, rest, at) == char) at++
    if (at - runStart < length) return false
    while (at < end) if (!lineChar(text, from, textChars, rest, at++).isWhitespace()) return false
    return true
  }

  private fun lineChar(text: String, from: Int, textChars: Int, rest: String, at: Int): Char = if (at < textChars) text[from + at] else rest[at - textChars]

  private fun longestLine(text: String, from: Int, carried: Int): Int {
    var longest = 0
    var lineStart = from
    var carry = carried
    while (true) {
      val newline = text.indexOf('\n', lineStart)
      val lineEnd = if (newline < 0) text.length else newline
      longest = maxOf(longest, carry + lineEnd - lineStart)
      if (newline < 0) return longest
      carry = 0
      lineStart = newline + 1
    }
  }
}

/** The heap a parsed row is estimated to hold. Checked against the measured heap by the retention gate. */
internal object MarkdownCost {
  fun of(doc: StreamingMarkdown): Long = doc.cost

  fun measure(source: TextChunks, blocks: List<MdBlock>): Long {
    var sum = source.length * 2L
    for (index in 0 until blocks.size) sum += block(blocks[index])
    return sum
  }

  fun block(block: MdBlock): Long =
    when (block) {
      is MdParagraph -> inline(block.text)
      is MdHeading -> inline(block.text)
      is MdCode -> block.code.length * 2L + 40L * block.highlights.size
      is MdList -> block.items.sumOf { item -> 96L + item.blocks.sumOf(::block) }
      is MdQuote -> block.blocks.sumOf(::block)
      is MdTable -> 64L * (block.header.size + block.rows.sumOf { it.size }) + block.header.sumOf { it.spans.size * 48L } + block.rows.sumOf { row -> row.sumOf { it.spans.size * 48L } }
      MdRule -> 16L
      is MdImage -> 64L + block.url.length * 2L
    }

  private fun inline(text: MdInline): Long = 96L + 48L * text.spans.size
}
