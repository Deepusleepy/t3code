package dev.deepu.fast.core.present

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.TextCuts
import dev.deepu.fast.core.markdown.CodeSpan
import dev.deepu.fast.core.markdown.InlineSpan
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.MdImage
import dev.deepu.fast.core.markdown.MdInline
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.markdown.MdQuote
import dev.deepu.fast.core.markdown.MdRule
import dev.deepu.fast.core.markdown.MdTable

enum class PieceKind {
  /** `[from, to)` of the reply's text, for a reply shown unparsed. */
  Text,

  /** Block [ReplyPiece.block] whole. */
  Block,

  /** `[from, to)` of a paragraph's text. */
  Paragraph,

  /** `[from, to)` of a code block's code. */
  Code,

  /** Body rows `[from, to)` of a table. */
  Table,

  /** Items `[from, to)` of a list. */
  List,
}

/**
 * One list item's worth of a long reply. [part] counts pieces within one block, or text pieces of an
 * unparsed reply. [ends] is true on the last piece of its block. [widest] is what the block's pieces
 * share so they line up: a code block's longest line, or a table's longest cell in each column.
 */
class ReplyPiece internal constructor(
  val kind: PieceKind,
  val block: Int,
  val part: Int,
  val from: Int,
  val to: Int,
  val ends: Boolean,
  val widest: List<String> = emptyList(),
) {
  /** Characters at the end of a code line too long to lay out, which this piece does not draw. */
  val hidden: Int
    get() = if (kind == PieceKind.Code) maxOf(0, to - from - ReplyPieces.CODE_CHARS) else 0

  /** Names the piece within its reply, the same whenever the reply's layout is the same. */
  val designator: String
    get() =
      when {
        kind == PieceKind.Text -> "$TEXT_PREFIX$part"
        part == 0 -> "$BLOCK_PREFIX$block"
        else -> "$BLOCK_PREFIX$block.$part"
      }

  /** The markdown this piece draws, cut from [blocks]. */
  fun slice(blocks: List<MdBlock>): MdBlock {
    val whole = blocks[block]
    return when (kind) {
      PieceKind.Paragraph -> MdParagraph((whole as MdParagraph).text.withoutLastBreak(from, to))
      PieceKind.Code -> (whole as MdCode).withoutLastBreak(from, to - hidden)
      PieceKind.Table -> (whole as MdTable).let { MdTable(it.header, it.rows.subList(from, to)) }
      PieceKind.List -> (whole as MdList).let { MdList(it.ordered, it.start + from, it.items.subList(from, to)) }
      PieceKind.Block, PieceKind.Text -> whole
    }
  }

  companion object {
    private const val BLOCK_PREFIX = "block:"
    private const val TEXT_PREFIX = "text:"

    /** Where the designator that starts [key] ends, at the colon before the row's own key; -1 when none does. */
    fun designatorEnd(key: String): Int {
      val prefix = if (key.startsWith(BLOCK_PREFIX)) BLOCK_PREFIX else if (key.startsWith(TEXT_PREFIX)) TEXT_PREFIX else return -1
      var at = prefix.length
      while (at < key.length && (key[at] in '0'..'9' || key[at] == '.')) at++
      return if (at > prefix.length && at < key.length && key[at] == ':') at else -1
    }

    internal fun placeOf(designator: String): Pair<Int, Int>? {
      val numbers = designator.substringAfter(':').split('.')
      val first = numbers[0].toIntOrNull() ?: return null
      return if (designator.startsWith(TEXT_PREFIX)) -1 to first else first to (numbers.getOrNull(1)?.toIntOrNull() ?: 0)
    }
  }
}

/**
 * How a finished reply is laid out as list items, so no single item asks the list to measure more than a
 * few screens. Short replies stay one item.
 */
object ReplyPieces {
  const val SPLIT_CHARS = 4_000
  const val CODE_CHARS = 4_000
  const val TABLE_ROWS = 30
  const val LIST_ITEMS = 30

  /** One piece per block, for a reply still streaming. Null when it has one block or none. */
  fun ofBlocks(blocks: List<MdBlock>?): List<ReplyPiece>? {
    if (blocks == null || blocks.size < 2) return null
    return List(blocks.size) { ReplyPiece(PieceKind.Block, it, 0, 0, 0, ends = true) }
  }

  /** Null when the reply draws as one item. */
  fun of(text: TextChunks, blocks: List<MdBlock>?): List<ReplyPiece>? {
    if (text.length < SPLIT_CHARS) return null
    val pieces = if (blocks == null) ofText(text.toString()) else ofParsed(blocks)
    return pieces.takeIf { it.size > 1 || it.any { piece -> piece.hidden > 0 } }
  }

  /** The index in [pieces] of the one [designator] names, or -1. */
  fun indexOf(pieces: List<ReplyPiece>, designator: String): Int {
    val (block, part) = ReplyPiece.placeOf(designator) ?: return -1
    return pieces.indexOfFirst { it.block == block && it.part == part }
  }

  /** The piece of [now] a reader was at when piece [at] of [before], the same reply laid out differently, was on screen. */
  fun sameSpot(before: AssistantMessageRow, at: Int, now: AssistantMessageRow): Int {
    val old = before.pieces ?: ofBlocks(before.blocks) ?: return 0
    val new = now.pieces ?: ofBlocks(now.blocks) ?: return 0
    val total = old.sumOf { sizeOf(it, before.blocks) }
    val passed = (0 until at.coerceAtMost(old.size)).sumOf { sizeOf(old[it], before.blocks) }
    val target = new.sumOf { sizeOf(it, now.blocks) } * passed / total.coerceAtLeast(1)
    var reached = 0L
    for (index in new.indices) {
      reached += sizeOf(new[index], now.blocks)
      if (reached > target) return index
    }
    return new.lastIndex
  }

  private fun sizeOf(piece: ReplyPiece, blocks: List<MdBlock>?): Long =
    if (blocks == null || piece.kind == PieceKind.Paragraph || piece.kind == PieceKind.Code) (piece.to - piece.from).toLong() else sizeOf(piece.slice(blocks))

  private fun sizeOf(block: MdBlock): Long =
    when (block) {
      is MdParagraph -> block.text.text.length.toLong()
      is MdHeading -> block.text.text.length.toLong()
      is MdCode -> block.code.length.toLong()
      is MdList -> block.items.sumOf { item -> item.blocks.sumOf(::sizeOf) }
      is MdQuote -> block.blocks.sumOf(::sizeOf)
      is MdTable -> block.header.sumOf { it.text.length.toLong() } + block.rows.sumOf { row -> row.sumOf { it.text.length.toLong() } }
      is MdRule, is MdImage -> 1L
    }

  private fun ofParsed(blocks: List<MdBlock>): List<ReplyPiece> {
    val pieces = ArrayList<ReplyPiece>(blocks.size)
    blocks.forEachIndexed { b, block ->
      when {
        block is MdCode && (block.code.length > CODE_CHARS || block.code.count { it == '\n' } > TextCuts.MAX_LINES) ->
          cut(PieceKind.Code, b, TextCuts.lineEnds(block.code, CODE_CHARS), pieces, listOf(block.code.lineSequence().maxBy { it.length }.take(CODE_CHARS)))
        block is MdParagraph && block.text.text.length > TextCuts.MAX_CHARS -> cut(PieceKind.Paragraph, b, TextCuts.ends(block.text.text), pieces)
        block is MdTable && block.rows.size > TABLE_ROWS -> counted(PieceKind.Table, b, block.rows.size, TABLE_ROWS, pieces, block.widest())
        block is MdList && block.items.size > LIST_ITEMS -> counted(PieceKind.List, b, block.items.size, LIST_ITEMS, pieces)
        else -> pieces += ReplyPiece(PieceKind.Block, b, 0, 0, 0, ends = true)
      }
    }
    return pieces
  }

  private fun MdTable.widest(): List<String> {
    val longest = header.mapTo(ArrayList()) { it.text }
    for (row in rows) {
      row.forEachIndexed { column, cell ->
        if (column == longest.size) longest += cell.text else if (cell.text.length > longest[column].length) longest[column] = cell.text
      }
    }
    return longest
  }

  private fun cut(kind: PieceKind, b: Int, ends: IntArray, out: MutableList<ReplyPiece>, widest: List<String> = emptyList()) =
    ends.forEachIndexed { part, end -> out += ReplyPiece(kind, b, part, if (part == 0) 0 else ends[part - 1], end, ends = part == ends.lastIndex, widest) }

  private fun counted(kind: PieceKind, b: Int, size: Int, per: Int, out: MutableList<ReplyPiece>, widest: List<String> = emptyList()) {
    var from = 0
    var part = 0
    while (from < size) {
      val to = minOf(size, from + per)
      out += ReplyPiece(kind, b, part++, from, to, ends = to == size, widest)
      from = to
    }
  }

  private fun ofText(text: String): List<ReplyPiece> {
    val ends = TextCuts.ends(text)
    return List(ends.size) { ReplyPiece(PieceKind.Text, -1, it, if (it == 0) 0 else ends[it - 1], ends[it], ends = it == ends.lastIndex) }
  }
}

private fun MdInline.withoutLastBreak(from: Int, to: Int): MdInline {
  val end = if (to > from && text[to - 1] == '\n') to - 1 else to
  return MdInline(
    text.substring(from, end),
    spans.mapNotNull { span ->
      val start = maxOf(span.start, from)
      val stop = minOf(span.end, end)
      if (stop > start) InlineSpan(start - from, stop - from, span.style, span.url) else null
    },
  )
}

private fun MdCode.withoutLastBreak(from: Int, to: Int): MdCode {
  val end = if (to > from && code[to - 1] == '\n') to - 1 else to
  var low = 0
  var high = highlights.size
  while (low < high) {
    val mid = (low + high) ushr 1
    if (highlights[mid].end <= from) low = mid + 1 else high = mid
  }
  val spans = ArrayList<CodeSpan>()
  while (low < highlights.size && highlights[low].start < end) {
    val span = highlights[low++]
    spans += CodeSpan(maxOf(span.start, from) - from, minOf(span.end, end) - from, span.token)
  }
  return MdCode(language, code.substring(from, end), spans)
}
