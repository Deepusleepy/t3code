package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdRule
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
  internal val open: String,
  internal val openFence: Boolean,
  internal val afterText: Boolean,
)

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
   * [previous] grown to [text], which must be [previous]'s text with characters appended. Null when
   * the grown text is over a guard and stays plain.
   */
  fun append(previous: StreamingMarkdown, text: TextChunks): StreamingMarkdown? {
    val before = previous.source.length
    require(text.length >= before) { "text shrank from $before to ${text.length}" }
    if (text.length == before) return previous
    if (text.length > MarkdownLimits.MAX_TEXT_CHARS) return null
    val added = text.slice(before, text.length)
    val lastLine = previous.open.lastIndexOf('\n') + 1
    if (longestLine(added, 0, previous.open.length - lastLine) > MarkdownLimits.MAX_LINE_CHARS) return null
    val open = previous.open + added
    if (previous.openFence && added.indexOf('\t') < 0 && added.indexOf('\r') < 0 && !closesFence(open, lastLine)) {
      val code = previous.blocks[previous.blocks.size - 1] as MdCode
      val grown = MdCode(code.language, code.code + added, emptyList())
      return StreamingMarkdown(text, previous.blocks.set(previous.blocks.size - 1, grown), previous.openStart, previous.joinStart, open, true, previous.afterText)
    }
    val count = previous.blocks.size
    if (count > 0 && growsOpenParagraph(previous, lastLine, added)) {
      val paragraph = MdParagraph(StreamingInline.parse(paragraphContent(open)))
      return StreamingMarkdown(text, previous.blocks.set(count - 1, paragraph), previous.openStart, previous.joinStart, open, false, previous.afterText)
    }
    return if (count >= 2 && mayJoinPrevious(previous)) {
      val slice = text.slice(previous.joinStart, previous.openStart) + open
      settle(text, previous.blocks, count - 2, previous.joinStart, slice, -1, false, previous)
    } else {
      settle(text, previous.blocks, maxOf(count - 1, 0), previous.openStart, open, previous.joinStart, previous.afterText, previous)
    }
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
    for (i in parsed.indices) {
      val block = parsed[i]
      val target = reuse + i
      val at = from + lineStarts.data[blockLines.data[i]]
      val old = previous?.let { if (target < it.blocks.size && at == startOf(it, target)) it.blocks[target] else null }
      tail.add(if (old != null && old == block) old else block)
    }
    val blocks = kept.withTail(reuse, tail)
    if (parsed.isEmpty()) {
      return StreamingMarkdown(source, blocks, from, if (reuse > 0) joinBefore else -1, slice, false, afterTextBefore)
    }
    val openAt = lineStarts.data[blockLines.data[parsed.size - 1]]
    val openStart = from + openAt
    val joinStart = if (parsed.size >= 2) from + lineStarts.data[blockLines.data[parsed.size - 2]] else joinBefore
    val open = if (openAt == 0) slice else slice.substring(openAt)
    val afterText = if (openAt == 0) afterTextBefore else lineBeforeHasText(slice, openAt)
    return StreamingMarkdown(source, blocks, openStart, joinStart, open, isPlainOpenFence(parsed.last(), open), afterText)
  }

  private fun growsOpenParagraph(previous: StreamingMarkdown, lastLine: Int, added: String): Boolean {
    if (previous.blocks[previous.blocks.size - 1] !is MdParagraph) return false
    if (lastLine >= previous.open.length || !previous.open[lastLine].isLetter()) return false
    return added.indexOf('\n') < 0 && added.indexOf('\r') < 0 && added.indexOf('\t') < 0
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
    return previous.afterText && previous.open.indexOf('\n') < 0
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
    return !closesFence(open, firstBreak + 1)
  }

  private fun closesFence(open: String, from: Int): Boolean {
    val char = open[0]
    var run = 0
    while (run < open.length && open[run] == char) run++
    var lineStart = from
    while (lineStart <= open.length) {
      val newline = open.indexOf('\n', lineStart)
      val lineEnd = if (newline < 0) open.length else newline
      if (isClosingLine(open, lineStart, lineEnd, char, run)) return true
      if (newline < 0) return false
      lineStart = newline + 1
    }
    return false
  }

  private fun isClosingLine(text: String, start: Int, end: Int, char: Char, length: Int): Boolean {
    var at = start
    while (at < end && text[at] == ' ') at++
    if (at - start > 3 || at >= end || text[at] != char) return false
    val runStart = at
    while (at < end && text[at] == char) at++
    if (at - runStart < length) return false
    while (at < end) if (!text[at++].isWhitespace()) return false
    return true
  }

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
