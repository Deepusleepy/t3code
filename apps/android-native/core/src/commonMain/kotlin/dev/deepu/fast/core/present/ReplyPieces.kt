package dev.deepu.fast.core.present

import dev.deepu.fast.core.markdown.CodeSpan
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdTable

enum class PieceKind {
  /** `[from, to)` of the reply's text, for a reply shown unparsed. */
  Text,

  /** Block [ReplyPiece.block] whole. */
  Block,

  /** Lines of a code block: `[from, to)` of its code. */
  Code,

  /** Body rows `[from, to)` of a table. */
  Table,

  /** Items `[from, to)` of a list. */
  List,
}

/**
 * One list item's worth of a long reply. [part] counts pieces within one block, or text pieces of an
 * unparsed reply. [ends] is true on the last piece of its block.
 */
class ReplyPiece internal constructor(val kind: PieceKind, val block: Int, val part: Int, val from: Int, val to: Int, val ends: Boolean) {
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
      PieceKind.Code -> (whole as MdCode).lines(from, to)
      PieceKind.Table -> (whole as MdTable).let { MdTable(it.header, it.rows.subList(from, to)) }
      PieceKind.List -> (whole as MdList).let { MdList(it.ordered, it.start + from, it.items.subList(from, to)) }
      PieceKind.Block, PieceKind.Text -> whole
    }
  }

  companion object {
    const val BLOCK_PREFIX = "block:"
    const val TEXT_PREFIX = "text:"
  }
}

/**
 * How a finished reply is laid out as list items, so no single item asks the list to measure more than a
 * screenful or two. Short replies stay one item.
 */
object ReplyPieces {
  const val SPLIT_CHARS = 4_000
  const val TEXT_CHARS = 3_000
  const val CODE_LINES = 60
  const val TABLE_ROWS = 30
  const val LIST_ITEMS = 30

  /** One piece per block, for a reply still streaming. Null when it has one block or none. */
  fun ofBlocks(blocks: List<MdBlock>?): List<ReplyPiece>? {
    if (blocks == null || blocks.size < 2) return null
    return List(blocks.size) { ReplyPiece(PieceKind.Block, it, 0, 0, 0, ends = true) }
  }

  /** Null when the reply draws as one item. */
  fun of(text: String, blocks: List<MdBlock>?): List<ReplyPiece>? {
    if (text.length < SPLIT_CHARS) return null
    val pieces = if (blocks == null) ofText(text) else ofParsed(blocks)
    return pieces.takeIf { it.size > 1 }
  }

  private fun ofParsed(blocks: List<MdBlock>): List<ReplyPiece> {
    val pieces = ArrayList<ReplyPiece>(blocks.size)
    blocks.forEachIndexed { b, block ->
      when {
        block is MdCode -> codePieces(b, block.code, pieces)
        block is MdTable && block.rows.size > TABLE_ROWS -> counted(PieceKind.Table, b, block.rows.size, TABLE_ROWS, pieces)
        block is MdList && block.items.size > LIST_ITEMS -> counted(PieceKind.List, b, block.items.size, LIST_ITEMS, pieces)
        else -> pieces += ReplyPiece(PieceKind.Block, b, 0, 0, 0, ends = true)
      }
    }
    return pieces
  }

  private fun codePieces(b: Int, code: String, out: MutableList<ReplyPiece>) {
    var start = 0
    var part = 0
    var lines = 0
    var index = 0
    while (index < code.length) {
      if (code[index] == '\n') {
        lines++
        if (lines == CODE_LINES && index + 1 < code.length) {
          out += ReplyPiece(PieceKind.Code, b, part++, start, index, ends = false)
          start = index + 1
          lines = 0
        }
      }
      index++
    }
    out += if (part == 0) ReplyPiece(PieceKind.Block, b, 0, 0, 0, ends = true) else ReplyPiece(PieceKind.Code, b, part, start, code.length, ends = true)
  }

  private fun counted(kind: PieceKind, b: Int, size: Int, per: Int, out: MutableList<ReplyPiece>) {
    var from = 0
    var part = 0
    while (from < size) {
      val to = minOf(size, from + per)
      out += ReplyPiece(kind, b, part++, from, to, ends = to == size)
      from = to
    }
  }

  private fun ofText(text: String): List<ReplyPiece> {
    val pieces = ArrayList<ReplyPiece>(text.length / TEXT_CHARS + 1)
    var start = 0
    while (start < text.length) {
      val end = textCut(text, start)
      pieces += ReplyPiece(PieceKind.Text, -1, pieces.size, start, end, ends = end == text.length)
      start = end
    }
    return pieces
  }

  private fun textCut(text: String, start: Int): Int {
    val target = start + TEXT_CHARS
    if (target >= text.length) return text.length
    val back = text.lastIndexOf('\n', target)
    if (back > start + TEXT_CHARS / 2) return back + 1
    val ahead = text.indexOf('\n', target)
    if (ahead in 0 until target + TEXT_CHARS) return ahead + 1
    val space = text.lastIndexOf(' ', target)
    if (space > start + TEXT_CHARS / 2) return space + 1
    return if (text[target - 1].isHighSurrogate()) target + 1 else target
  }
}

/** Lines `[from, to)` of this block's code, with the highlights that fall in them. */
internal fun MdCode.lines(from: Int, to: Int): MdCode {
  if (from == 0 && to >= code.length) return this
  var low = 0
  var high = highlights.size
  while (low < high) {
    val mid = (low + high) ushr 1
    if (highlights[mid].end <= from) low = mid + 1 else high = mid
  }
  val spans = ArrayList<CodeSpan>()
  var index = low
  while (index < highlights.size) {
    val span = highlights[index++]
    if (span.start >= to) break
    val start = maxOf(span.start, from) - from
    val end = minOf(span.end, to) - from
    if (end > start) spans += CodeSpan(start, end, span.token)
  }
  return MdCode(language, code.substring(from, to), spans)
}
