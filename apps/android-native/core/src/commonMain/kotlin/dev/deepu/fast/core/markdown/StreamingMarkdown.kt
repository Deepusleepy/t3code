package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.domain.TextChunks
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
  internal val lastLineLen: Int = 0,
  internal val openHasBreak: Boolean = false,
  internal val lastLineSettled: Boolean = false,
  internal val fenceTail: String = "",
  internal val fenceChar: Char = '\u0000',
  internal val fenceRun: Int = 0,
  internal val headingPrefixLen: Int = -1,
) {
  internal val openLength: Int
    get() = source.length - openStart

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
  fun parse(text: TextChunks): StreamingMarkdown? {
    if (text.length > MarkdownLimits.MAX_TEXT_CHARS) return null
    val whole = text.toString()
    if (longestLine(whole, 0, 0) > MarkdownLimits.MAX_LINE_CHARS) return null
    return settle(text, ChunkedList.empty(), 0, 0, whole, -1, false)
  }

  fun append(previous: StreamingMarkdown, text: TextChunks, added: String = text.slice(previous.source.length, text.length)): StreamingMarkdown? {
    val before = previous.source.length
    require(text.length == before + added.length) { "text grew from $before to ${text.length} by ${added.length}" }
    if (added.isEmpty()) return previous
    if (text.length > MarkdownLimits.MAX_TEXT_CHARS) return null
    val count = previous.blocks.size
    if (previous.openFence) {
      if (longestLine(added, 0, previous.fenceTail.length) > MarkdownLimits.MAX_LINE_CHARS) return null
      if (added.indexOf('\r') < 0 && added.indexOf('\t') < 0 && !closesFenceLine(previous.fenceChar, previous.fenceRun, previous.fenceTail, added)) {
        val code = previous.blocks[count - 1] as MdCode
        val grown = MdCode(code.language, code.code + added, emptyList())
        val cost = previous.cost + 4L * added.length
        val nextTail = trailingLine(previous.fenceTail, added)
        return StreamingMarkdown(
          source = text,
          blocks = previous.blocks.set(count - 1, grown),
          openStart = previous.openStart,
          joinStart = previous.joinStart,
          openHead = previous.openHead,
          openFence = true,
          afterText = previous.afterText,
          cost = cost,
          lastLineLen = nextTail.length,
          openHasBreak = true,
          fenceTail = nextTail,
          fenceChar = previous.fenceChar,
          fenceRun = previous.fenceRun,
        )
      }
      val open = text.slice(previous.openStart, text.length)
      return settle(text, previous.blocks, count - 1, previous.openStart, open, previous.joinStart, previous.afterText, previous)
    }
    if (longestLine(added, 0, previous.lastLineLen) > MarkdownLimits.MAX_LINE_CHARS) return null
    val singleLineAdded = added.indexOf('\n') < 0 && added.indexOf('\r') < 0 && added.indexOf('\t') < 0
    if (count > 0 && singleLineAdded) {
      val lastBlock = previous.blocks[count - 1]
      if (lastBlock is MdParagraph && previous.lastLineSettled) {
        val paragraph = MdParagraph(InlineParser.parse(paragraphContent(text, previous.openStart, previous.openHasBreak)))
        val cost = previous.cost + 2L * added.length - MarkdownCost.block(lastBlock) + MarkdownCost.block(paragraph)
        return StreamingMarkdown(
          source = text,
          blocks = previous.blocks.set(count - 1, paragraph),
          openStart = previous.openStart,
          joinStart = previous.joinStart,
          openHead = "",
          openFence = false,
          afterText = previous.afterText,
          cost = cost,
          lastLineLen = previous.lastLineLen + added.length,
          openHasBreak = previous.openHasBreak,
          lastLineSettled = true,
        )
      }
      if (lastBlock is MdHeading && previous.headingPrefixLen > 0 && added.indexOf('#') < 0) {
        val body = text.slice(previous.openStart + previous.headingPrefixLen, text.length).trim()
        val heading = MdHeading(lastBlock.level, InlineParser.parse(body))
        val cost = previous.cost + 2L * added.length - MarkdownCost.block(lastBlock) + MarkdownCost.block(heading)
        return StreamingMarkdown(
          source = text,
          blocks = previous.blocks.set(count - 1, heading),
          openStart = previous.openStart,
          joinStart = previous.joinStart,
          openHead = "",
          openFence = false,
          afterText = previous.afterText,
          cost = cost,
          lastLineLen = previous.lastLineLen + added.length,
          openHasBreak = false,
          headingPrefixLen = previous.headingPrefixLen,
        )
      }
    }
    return if (count >= 2 && mayJoinPrevious(previous)) {
      val slice = text.slice(previous.joinStart, text.length)
      settle(text, previous.blocks, count - 2, previous.joinStart, slice, -1, false, previous)
    } else {
      val open = text.slice(previous.openStart, text.length)
      settle(text, previous.blocks, maxOf(count - 1, 0), previous.openStart, open, previous.joinStart, previous.afterText, previous)
    }
  }

  fun mayCloseFence(previous: StreamingMarkdown, added: String): Boolean {
    if (previous.openFence) {
      return closesFenceLine(previous.fenceChar, previous.fenceRun, previous.fenceTail, added)
    }
    val tailLen = minOf(2, previous.source.length - previous.openStart)
    val tailStart = previous.source.length - tailLen
    val tail = if (tailLen > 0) previous.source.slice(tailStart, previous.source.length) else ""
    var run = 0
    var marker = ' '
    val total = tail.length + added.length
    for (at in 0 until total) {
      val char = if (at < tail.length) tail[at] else added[at - tail.length]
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
    val estimatedLines = (slice.length ushr 5) + 4
    val lines = ArrayList<String>(estimatedLines)
    val lineStarts = IntBuf(estimatedLines)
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
      val lastBreak = slice.lastIndexOf('\n')
      val lastLen = slice.length - (lastBreak + 1)
      return StreamingMarkdown(
        source = source,
        blocks = blocks,
        openStart = from,
        joinStart = if (reuse > 0) joinBefore else -1,
        openHead = "",
        openFence = false,
        afterText = afterTextBefore,
        cost = cost,
        lastLineLen = lastLen,
        openHasBreak = lastBreak >= 0,
      )
    }
    val openAt = lineStarts.data[blockLines.data[parsed.size - 1]]
    val openStart = from + openAt
    val joinStart = if (parsed.size >= 2) from + lineStarts.data[blockLines.data[parsed.size - 2]] else joinBefore
    val afterText = if (openAt == 0) afterTextBefore else lineBeforeHasText(slice, openAt)
    val lastParsed = parsed.last()
    val fence = isPlainOpenFence(lastParsed, slice, openAt)
    if (fence) {
      val firstBreak = slice.indexOf('\n', openAt)
      val head = slice.substring(openAt, firstBreak + 1)
      val fChar = head[0]
      var fRun = 0
      while (fRun < head.length && head[fRun] == fChar) fRun++
      val code = (lastParsed as MdCode).code
      val tailBreak = code.lastIndexOf('\n')
      val fTail = if (tailBreak < 0) code else code.substring(tailBreak + 1)
      return StreamingMarkdown(
        source = source,
        blocks = blocks,
        openStart = openStart,
        joinStart = joinStart,
        openHead = head,
        openFence = true,
        afterText = afterText,
        cost = cost,
        lastLineLen = fTail.length,
        openHasBreak = true,
        fenceTail = fTail,
        fenceChar = fChar,
        fenceRun = fRun,
      )
    }
    val lastBreak = slice.lastIndexOf('\n')
    val lastLineOffset = if (lastBreak < openAt) openAt else lastBreak + 1
    val openHasBreak = lastBreak >= openAt
    val lastLen = slice.length - lastLineOffset
    val settled = lastParsed is MdParagraph && isSettledText(slice, lastLineOffset, openAt)
    val headingPrefix = if (lastParsed is MdHeading && !openHasBreak) atxHeadingPrefix(slice, openAt) else -1
    return StreamingMarkdown(
      source = source,
      blocks = blocks,
      openStart = openStart,
      joinStart = joinStart,
      openHead = "",
      openFence = false,
      afterText = afterText,
      cost = cost,
      lastLineLen = lastLen,
      openHasBreak = openHasBreak,
      lastLineSettled = settled,
      headingPrefixLen = headingPrefix,
    )
  }

  private fun atxHeadingPrefix(slice: String, start: Int): Int {
    val len = slice.length
    var at = start
    while (at < len && at - start < 3 && slice[at] == ' ') at++
    val hashesStart = at
    while (at < len && slice[at] == '#') at++
    val level = at - hashesStart
    if (level !in 1..6) return -1
    if (at >= len || slice[at] != ' ') return -1
    if (slice.indexOf('\r', start) >= 0 || slice.indexOf('\t', start) >= 0) return -1
    for (i in at until len) if (slice[i] == '#') return -1
    return at + 1 - start
  }

  private fun trailingLine(previousTail: String, added: String): String {
    val nl = added.lastIndexOf('\n')
    return if (nl >= 0) added.substring(nl + 1) else previousTail + added
  }

  private fun closesFenceLine(char: Char, run: Int, tail: String, added: String): Boolean {
    val firstBreak = added.indexOf('\n')
    if (isClosingLine(tail, 0, tail.length, added, if (firstBreak < 0) added.length else firstBreak, char, run)) return true
    if (firstBreak < 0) return false
    var start = firstBreak + 1
    while (true) {
      val newline = added.indexOf('\n', start)
      val end = if (newline < 0) added.length else newline
      if (isClosingLine(added, start, end - start, "", 0, char, run)) return true
      if (newline < 0) return false
      start = newline + 1
    }
  }

  private fun isSettledText(open: String, start: Int, blockStart: Int): Boolean {
    if (start >= open.length) return false
    val first = open[start]
    if (first.isLetter()) return true
    return when (first) {
      '>' -> false
      '!' -> start > blockStart || (start + 1 < open.length && open[start + 1] != '[')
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

  private fun paragraphContent(source: TextChunks, from: Int, hasBreak: Boolean): String {
    val open = source.slice(from, source.length)
    if (!hasBreak) return open.trim()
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
    return previous.afterText && !previous.openHasBreak
  }

  private fun lineBeforeHasText(slice: String, lineStart: Int): Boolean {
    if (lineStart < 2) return false
    val start = slice.lastIndexOf('\n', lineStart - 2) + 1
    for (i in start until lineStart - 1) if (!slice[i].isWhitespace()) return true
    return false
  }

  private fun isPlainOpenFence(last: MdBlock, slice: String, from: Int): Boolean {
    if (last !is MdCode || last.highlights.isNotEmpty()) return false
    val firstBreak = slice.indexOf('\n', from)
    if (firstBreak < 0) return false
    val char = slice[from]
    if (char != '`' && char != '~') return false
    var run = 0
    while (from + run < firstBreak && slice[from + run] == char) run++
    if (run < 3) return false
    if (slice.indexOf('\t', from) >= 0 || slice.indexOf('\r', from) >= 0) return false
    return !closesFence(slice, from, run, char, firstBreak + 1)
  }

  private fun closesFence(slice: String, fenceStart: Int, run: Int, char: Char, bodyStart: Int): Boolean {
    var start = bodyStart
    val len = slice.length
    while (true) {
      val newline = slice.indexOf('\n', start)
      val end = if (newline < 0) len else newline
      if (isClosingLine(slice, start, end - start, "", 0, char, run)) return true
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
