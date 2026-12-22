package dev.deepu.fast.core.files

/** A file's text and where its lines start. Lines count from 0 here and from 1 on screen. A newline at the end starts no line of its own. */
class SourceText(val text: String) {
  private val starts: IntArray
  val lineCount: Int

  /** The widest line, in cells. */
  val widest: Int

  init {
    var found = IntArray(text.length / 32 + 16)
    var lines = 1
    var widestSoFar = 0
    var column = 0
    for (index in text.indices) {
      val char = text[index]
      if (char == '\n') {
        if (column > widestSoFar) widestSoFar = column
        column = 0
        if (index + 1 == text.length) break
        if (lines == found.size) found = found.copyOf(lines * 2)
        found[lines++] = index + 1
      } else if (char != '\r') {
        column += Cells.width(char, column)
      }
    }
    starts = if (found.size > lines * 2) found.copyOf(lines) else found
    lineCount = lines
    widest = maxOf(widestSoFar, column)
  }

  fun start(line: Int): Int = starts[line]

  /** Where [line]'s text ends, before its line break. */
  fun end(line: Int): Int {
    var end = if (line + 1 < lineCount) starts[line + 1] - 1 else text.length - if (text.endsWith('\n') && text.length > starts[line]) 1 else 0
    if (end > starts[line] && text[end - 1] == '\r') end--
    return end
  }

  fun lineAt(offset: Int): Int = starts.lastAtOrBefore(offset, lineCount)

  /** The text of lines [first] to [last], without the last line's break. */
  fun lines(first: Int, last: Int): String = text.substring(start(first), end(last))
}

private fun IntArray.lastAtOrBefore(value: Int, size: Int): Int {
  var low = 0
  var high = size - 1
  while (low < high) {
    val middle = (low + high + 1) ushr 1
    if (this[middle] <= value) low = middle else high = middle - 1
  }
  return low
}

/** Source is drawn on a grid of equal cells, as terminals do, so where a character sits never needs measuring. */
object Cells {
  const val TAB = 4

  /** The symbols below the CJK blocks that Unicode draws two cells wide, such as ✅ and ⭐. */
  private const val WIDE_SYMBOLS =
    "\u231A\u231B\u23E9\u23EA\u23EB\u23EC\u23F0\u23F3\u25FD\u25FE\u2614\u2615\u2648\u2649\u264A\u264B\u264C\u264D\u264E\u264F\u2650\u2651\u2652\u2653" +
      "\u267F\u2693\u26A1\u26AA\u26AB\u26BD\u26BE\u26C4\u26C5\u26CE\u26D4\u26EA\u26F2\u26F3\u26F5\u26FA\u26FD\u2705\u270A\u270B\u2728\u274C\u274E" +
      "\u2753\u2754\u2755\u2757\u2795\u2796\u2797\u27B0\u27BF\u2B1B\u2B1C\u2B50\u2B55"

  /** How many cells [char] takes when it starts at [column]. The second half of a surrogate pair and marks that combine take none. */
  fun width(char: Char, column: Int): Int {
    val code = char.code
    return when {
      code < 0x80 -> if (code == 9) TAB - column % TAB else 1
      code < 0x300 -> 1
      code <= 0x36F || code in 0x483..0x489 || code in 0x591..0x5BD || code in 0x64B..0x65F -> 0
      code < 0x1100 -> 1
      code in 0x231A..0x2B55 -> if (char in WIDE_SYMBOLS) 2 else 1
      code <= 0x115F -> 2
      code in 0x200B..0x200F || code in 0x20D0..0x20FF || code in 0xFE00..0xFE0F || code == 0xFEFF -> 0
      code in 0xD800..0xDBFF -> 2
      code in 0xDC00..0xDFFF -> 0
      code in 0x2E80..0xA4CF || code in 0xAC00..0xD7A3 || code in 0xF900..0xFAFF || code in 0xFE30..0xFE6F || code in 0xFF01..0xFF60 || code in 0xFFE0..0xFFE6 -> 2
      else -> 1
    }
  }

  /** The offset in [start] until [end] of the character that covers [cell], or [end] past the last one. */
  fun offsetAt(text: String, start: Int, end: Int, cell: Int): Int {
    var column = 0
    var index = start
    while (index < end) {
      column += width(text[index], column)
      if (column > cell) return index
      index++
    }
    return end
  }

  /** The cell where [offset] begins on the row that starts at [start]. */
  fun cellOf(text: String, start: Int, offset: Int): Int {
    var column = 0
    for (index in start until offset) column += width(text[index], column)
    return column
  }
}

/** [source] cut into rows of equal height: one a line, or as many as each line needs at [columns] cells across. */
class SourceRows private constructor(val source: SourceText, val columns: Int?, private val starts: IntArray?, val count: Int) {
  fun start(row: Int): Int = starts?.get(row) ?: source.start(row)

  fun end(row: Int): Int {
    if (starts == null) return source.end(row)
    val lineEnd = source.end(line(row))
    return if (row + 1 < count) minOf(starts[row + 1], lineEnd) else lineEnd
  }

  fun line(row: Int): Int = if (starts == null) row else source.lineAt(starts[row])

  /** The first row of [line]. */
  fun row(line: Int): Int = if (starts == null) line else rowAt(source.start(line))

  fun rowAt(offset: Int): Int = starts?.lastAtOrBefore(offset, count) ?: source.lineAt(offset)

  companion object {
    fun unwrapped(source: SourceText): SourceRows = SourceRows(source, null, null, source.lineCount)

    /** A row breaks after its last space when that leaves it at least half full, and anywhere otherwise. */
    fun wrapped(source: SourceText, columns: Int): SourceRows {
      require(columns >= 2)
      val text = source.text
      var starts = IntArray(source.lineCount + source.lineCount / 4 + 16)
      var count = 0
      fun add(start: Int) {
        if (count == starts.size) starts = starts.copyOf(count * 2)
        starts[count++] = start
      }
      for (line in 0 until source.lineCount) {
        val end = source.end(line)
        var rowStart = source.start(line)
        add(rowStart)
        if (end - rowStart <= columns / Cells.TAB) continue
        var column = 0
        var afterSpace = -1
        var spaceColumn = 0
        var index = rowStart
        while (index < end) {
          val char = text[index]
          val width = Cells.width(char, column)
          if (column + width > columns && index > rowStart) {
            rowStart = if (afterSpace > rowStart && spaceColumn * 2 >= columns) afterSpace else index
            add(rowStart)
            column = Cells.cellOf(text, rowStart, index)
            afterSpace = -1
            continue
          }
          column += width
          index++
          if (char == ' ' || char == '\t') {
            afterSpace = index
            spaceColumn = column
          }
        }
      }
      return SourceRows(source, columns, starts, count)
    }
  }
}
