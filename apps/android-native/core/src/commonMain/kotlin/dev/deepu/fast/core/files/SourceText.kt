package dev.deepu.fast.core.files

import dev.deepu.fast.core.evidence.CellWidth

/** A file's text and where its lines start. Lines count from 0 here and from 1 on screen. A newline at the end starts no line of its own. */
class SourceText(val text: String) {
  private val starts: IntArray

  /** The cell in its line where every [STRIDE]th character begins, so a place far along a long line is found without counting up to it. */
  private val stops = IntArray(text.length / STRIDE + 1)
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
      if (index % STRIDE == 0) stops[index / STRIDE] = column
      if (char == '\n') {
        if (column > widestSoFar) widestSoFar = column
        column = 0
        if (index + 1 == text.length) break
        if (lines == found.size) found = found.copyOf(lines * 2)
        found[lines++] = index + 1
      } else {
        column += Cells.width(char, column)
      }
    }
    if (text.length % STRIDE == 0) stops[text.length / STRIDE] = column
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

  /** The cell where [offset] begins on [line]. */
  fun cellOf(line: Int, offset: Int): Int {
    val stop = offset / STRIDE
    return if (stop * STRIDE > starts[line]) Cells.after(text, stop * STRIDE, offset, stops[stop]) else Cells.cellOf(text, starts[line], offset)
  }

  /** The offset on [line] of the character that covers [cell], or the line's end past the last one. */
  fun offsetAt(line: Int, cell: Int): Int {
    var low = starts[line] / STRIDE
    var high = maxOf(low, end(line) / STRIDE)
    while (low < high) {
      val middle = (low + high + 1) ushr 1
      if (stops[middle] <= cell) low = middle else high = middle - 1
    }
    return if (low * STRIDE > starts[line]) Cells.offsetAt(text, low * STRIDE, end(line), cell, stops[low]) else Cells.offsetAt(text, starts[line], end(line), cell)
  }

  /** The text of lines [first] to [last], without the last line's break. */
  fun lines(first: Int, last: Int): String = text.substring(start(first), end(last))

  private companion object {
    const val STRIDE = 1_024
  }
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

  /** How many cells [char] takes when it starts at [column]. The second half of a surrogate pair and marks that combine take none. */
  fun width(char: Char, column: Int): Int {
    val code = char.code
    return when {
      code < 0x80 -> if (code == 9) TAB - column % TAB else 1
      char.isHighSurrogate() -> 2
      char.isLowSurrogate() -> 0
      else -> CellWidth.of(code)
    }
  }

  /** The offset in [start] until [end] of the character that covers [cell], or [end] past the last one. [start] is at cell [from]. */
  fun offsetAt(text: String, start: Int, end: Int, cell: Int, from: Int = 0): Int {
    var column = from
    var index = start
    while (index < end) {
      column += width(text[index], column)
      if (column > cell) return index
      index++
    }
    return end
  }

  /** The cell where [offset] begins on the row that starts at [start]. */
  fun cellOf(text: String, start: Int, offset: Int): Int = after(text, start, offset, 0)

  /** The cell where [offset] begins when [start], before it on the same row, begins at cell [from]. */
  fun after(text: String, start: Int, offset: Int, from: Int): Int {
    var column = from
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

  /** The cell where [offset] begins on [row]. */
  fun cellOf(row: Int, offset: Int): Int = if (starts == null) source.cellOf(row, offset) else Cells.cellOf(source.text, starts[row], offset)

  /** The offset on [row] of the character that covers [cell], or the row's end past the last one. */
  fun offsetAt(row: Int, cell: Int): Int = if (starts == null) source.offsetAt(row, cell) else Cells.offsetAt(source.text, starts[row], end(row), cell)

  /** Every part of [matches] that stands on [row] within [cells], as its index and the cells it covers. Matches out of view cost nothing. */
  inline fun eachMatch(matches: Matches, row: Int, cells: IntRange, found: (index: Int, left: Int, right: Int) -> Unit) {
    val from = offsetAt(row, cells.first)
    val until = minOf(end(row), offsetAt(row, cells.last) + 1)
    var index = matches.firstFrom(from - matches.query.length + 1)
    var at = from
    var cell = cellOf(row, from)
    while (index < matches.count && matches.start(index) < until) {
      val start = maxOf(from, matches.start(index))
      val left = Cells.after(source.text, at, start, cell)
      at = minOf(until, matches.end(index))
      cell = Cells.after(source.text, start, at, left)
      found(index, left, cell)
      index++
    }
  }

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
