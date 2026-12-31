package dev.deepu.fast.core.terminal

import dev.deepu.fast.core.evidence.CellWidth

data class TerminalSize(val cols: Int, val rows: Int) {
  init {
    require(cols in 1..1000 && rows in 1..500)
  }

  companion object {
    fun clamped(cols: Int, rows: Int) = TerminalSize(cols.coerceIn(1, 1000), rows.coerceIn(1, 500))
  }
}

object TerminalStyle {
  const val DEFAULT = -1
  const val INDEXED = 0x1000000
  const val BOLD = 1
  const val DIM = 2
  const val ITALIC = 4
  const val UNDERLINE = 8
  const val INVERSE = 16
}

private const val CODE_MASK = 0x1fffff
private const val FLAGS_SHIFT = 21
private const val STRIDE = 3

private fun StringBuilder.appendCode(code: Int) {
  if (code <= 0xffff) append(code.toChar())
  else {
    append((0xd800 + ((code - 0x10000) shr 10)).toChar())
    append((0xdc00 + (code and 1023)).toChar())
  }
}

class TerminalRow internal constructor(
  private val cells: IntArray,
  private val marks: Map<Int, String>?,
) {
  val cols get() = cells.size / STRIDE
  fun codePoint(col: Int) = cells[col * STRIDE] and CODE_MASK
  fun flags(col: Int) = cells[col * STRIDE] ushr FLAGS_SHIFT
  fun foreground(col: Int) = cells[col * STRIDE + 1]
  fun background(col: Int) = cells[col * STRIDE + 2]
  fun combining(col: Int) = marks?.get(col).orEmpty()

  fun text() = buildString(cols) {
    for (col in 0 until cols) {
      val code = codePoint(col)
      if (code != 0) appendCode(code)
      append(combining(col))
    }
  }
}

class TerminalSnapshot internal constructor(
  val size: TerminalSize,
  val cursorCol: Int,
  val cursorRow: Int,
  val cursorVisible: Boolean,
  val alternate: Boolean,
  val scrollback: Int,
  val offset: Int,
  private val lines: Array<TerminalRow>,
) {
  operator fun get(row: Int) = lines[row]
}

private class Line(cols: Int, background: Int = TerminalStyle.DEFAULT) {
  val cells = IntArray(cols * STRIDE)
  var marks: MutableMap<Int, String>? = null
  private var view: TerminalRow? = null

  init {
    clear(0, cols, background)
  }

  fun snapshot() = view ?: TerminalRow(cells, marks).also { view = it }

  fun writable(cols: Int): Line {
    if (view == null && cells.size == cols * STRIDE) return this
    val copy = Line(cols)
    val end = minOf(cells.size, copy.cells.size)
    cells.copyInto(copy.cells, endIndex = end)
    copy.marks = marks?.filterKeys { it < cols }?.toMutableMap()
    if (end < cells.size && cells[end] and CODE_MASK == 0) copy.clear(cols - 1, cols, TerminalStyle.DEFAULT)
    return copy
  }

  fun clear(start: Int, end: Int, background: Int) {
    val from = if (start > 0 && cells[start * STRIDE] and CODE_MASK == 0) start - 1 else start
    val to = if (end * STRIDE < cells.size && cells[end * STRIDE] and CODE_MASK == 0) end + 1 else end
    for (col in from until to) put(col, 32, TerminalStyle.DEFAULT, background)
    marks?.keys?.removeAll { it in from until to }
  }

  fun put(col: Int, glyph: Int, fg: Int, bg: Int) {
    val i = col * STRIDE
    cells[i] = glyph
    cells[i + 1] = fg
    cells[i + 2] = bg
  }

  fun combine(col: Int, code: Int) {
    val target = if (col > 0 && cells[col * STRIDE] and CODE_MASK == 0) col - 1 else col
    val suffixes = marks ?: mutableMapOf<Int, String>().also { marks = it }
    val current = suffixes[target].orEmpty()
    if (current.length < 16) suffixes[target] = buildString { append(current); appendCode(code) }
  }
}

private class Screen(var size: TerminalSize, val limit: Int) {
  var x = 0
  var y = 0
  var wrap = false
  var fg = TerminalStyle.DEFAULT
  var bg = TerminalStyle.DEFAULT
  var flags = 0
  var history = 0
  private var head = 0
  private var lines = arrayOfNulls<Line>(size.rows + limit)

  private fun index(row: Int) = (head + history + row) % lines.size

  fun line(row: Int, write: Boolean = true): Line {
    val index = index(row)
    val old = lines[index]
    if (!write && old != null && old.cells.size == size.cols * STRIDE) return old
    return (old?.writable(size.cols) ?: Line(size.cols)).also { lines[index] = it }
  }

  fun move(col: Int, row: Int) {
    x = col.coerceIn(0, size.cols - 1)
    y = row.coerceIn(0, size.rows - 1)
    wrap = false
  }

  fun down() {
    wrap = false
    if (y < size.rows - 1) {
      y++
      return
    }
    if (history < limit) history++ else head = (head + 1) % lines.size
    val bottom = index(y)
    if (lines[bottom] == null && bg == TerminalStyle.DEFAULT) return
    line(y).clear(0, size.cols, bg)
  }

  fun dropHistory() {
    for (row in -history until 0) lines[index(row)] = null
    head = index(0)
    history = 0
  }

  fun resize(next: TerminalSize) {
    if (size == next) return
    val shift = (y + 1 - next.rows).coerceAtLeast(0)
    val retained = minOf(limit, history + shift)
    val resized = arrayOfNulls<Line>(next.rows + limit)
    for (row in -retained until minOf(next.rows, size.rows - shift)) {
      val old = lines[index(row + shift)] ?: continue
      resized[row + retained] = if (row >= 0 && size.cols != next.cols) old.writable(next.cols) else old
    }
    lines = resized
    head = 0
    history = retained
    size = next
    move(x, y - shift)
  }
}

class TerminalGrid(cols: Int = 80, rows: Int = 24, scrollback: Int = 2000) {
  private val limit = scrollback.coerceIn(0, 2000)
  private var primary = Screen(TerminalSize.clamped(cols, rows), limit)
  private var screen = primary
  val size get() = screen.size
  val alternate get() = screen !== primary
  internal val x get() = screen.x
  internal val y get() = screen.y
  internal var cursorVisible = true
  internal var flags: Int
    get() = screen.flags
    set(value) { screen.flags = value }
  internal var fg: Int
    get() = screen.fg
    set(value) { screen.fg = value }
  internal var bg: Int
    get() = screen.bg
    set(value) { screen.bg = value }

  fun snapshot(offset: Int = 0): TerminalSnapshot {
    val back = offset.coerceIn(0, screen.history)
    return TerminalSnapshot(size, x, y + back, cursorVisible && y + back < size.rows, alternate, screen.history, back,
      Array(size.rows) { screen.line(it - back, write = false).snapshot() })
  }

  fun resize(cols: Int, rows: Int) {
    val next = TerminalSize.clamped(cols, rows)
    primary.resize(next)
    if (alternate) screen.resize(next)
  }

  internal fun reset() {
    primary = Screen(size, limit)
    screen = primary
    cursorVisible = true
  }

  internal fun alternate(enabled: Boolean) {
    if (enabled != alternate) screen = if (enabled) Screen(size, 0) else primary
  }

  internal fun move(col: Int, row: Int) = screen.move(col, row)
  internal fun lineFeed() = screen.down()

  internal fun print(code: Int) {
    val width = minOf(CellWidth.of(code), size.cols)
    if (width == 0) {
      if (screen.wrap || x > 0) screen.line(y).combine(if (screen.wrap) x else x - 1, code)
      return
    }
    if (screen.wrap || x + width > size.cols) {
      screen.x = 0
      lineFeed()
    }
    val line = screen.line(y)
    val end = x + width
    if (line.marks != null || line.cells[x * STRIDE] and CODE_MASK == 0 ||
      (end < size.cols && line.cells[end * STRIDE] and CODE_MASK == 0)) line.clear(x, end, bg)
    line.put(x, code or (flags shl FLAGS_SHIFT), fg, bg)
    if (width == 2) line.put(x + 1, flags shl FLAGS_SHIFT, fg, bg)
    screen.wrap = end == size.cols
    if (screen.wrap) screen.x = size.cols - 1 else screen.x = end
  }

  internal fun erase(mode: Int, display: Boolean) {
    when (mode) {
      0 -> {
        screen.line(y).clear(x, size.cols, bg)
        if (display) for (row in y + 1 until size.rows) screen.line(row).clear(0, size.cols, bg)
      }
      1 -> {
        screen.line(y).clear(0, x + 1, bg)
        if (display) for (row in 0 until y) screen.line(row).clear(0, size.cols, bg)
      }
      2 -> if (display) for (row in 0 until size.rows) screen.line(row).clear(0, size.cols, bg)
           else screen.line(y).clear(0, size.cols, bg)
      3 -> if (display) screen.dropHistory()
    }
    screen.wrap = false
  }
}
