package dev.deepu.fast.core.evidence

/** The last lines of a terminal's output, long ones cut. [count] is how many lines there are in all. */
internal data class TerminalTail(val text: String, val count: Int, val shortened: Boolean)

/**
 * Terminal output as a reader sees it, without colors. The newest [ROWS] lines form a screen the
 * cursor can move over and rewrite; older ones scroll into plain text. It holds about [maxChars]
 * whatever the input says, keeps the newest, and says so in [dropped].
 *
 * The rules are the host's own (`terminalOutput.ts`), since a frame may start with the codes that
 * rebuild its screen.
 */
internal class TerminalText(private val maxChars: Int) {
  private val settled = ArrayDeque<String>()
  private var settledChars = 0
  private val lineScratch = StringBuilder()
  private val rows = ArrayList<TerminalRow>().apply { add(TerminalRow()) }
  private val spares = ArrayList<TerminalRow>()
  private var row = 0
  private var column = 0
  private var savedRow = -1
  private var savedColumn = 0
  private var grown = 0

  private var parse = Parse.Text
  private var highSurrogate = NO_CHAR
  private var endsAtBell = false
  private var first = 0
  private var second = 0
  private var fields = 0
  private var readable = true

  var dropped: Boolean = false
    private set

  fun clear() {
    settled.clear()
    settledChars = 0
    clearScreen()
    savedRow = -1
    grown = 0
    parse = Parse.Text
    highSurrogate = NO_CHAR
    dropped = false
  }

  fun append(text: String) {
    var at = 0
    while (at < text.length) {
      if (parse == Parse.Text && highSurrogate == NO_CHAR) {
        var end = at
        while (end < text.length && text[end] in ' '..'~') end++
        if (end > at) {
          val stop = minOf(end, at + maxChars)
          rows[row].write(column, text, at, stop)
          column += stop - at
          grew(stop - at)
          at = stop
          continue
        }
      }
      accept(text[at++])
    }
    bound()
  }

  fun text(): String {
    val out = StringBuilder(settledChars + rows.sumOf { it.size + 1 })
    for (i in 0 until settled.size) {
      out.append(settled[i]).append('\n')
    }
    rows.forEachIndexed { index, line ->
      if (index > 0) out.append('\n')
      line.appendTo(out, line.count)
    }
    return out.toString()
  }

  fun tail(lines: Int, lineChars: Int): TerminalTail {
    val live = if (rows.size > 1 && rows.last().count == 0 || rows.size == 1 && rows[0].count == 0) rows.size - 1 else rows.size
    val count = settled.size + live
    val out = StringBuilder()
    var shortened = false
    val fromSettled = minOf(lines - minOf(lines, live), settled.size)
    if (fromSettled > 0) {
      for (i in settled.size - fromSettled until settled.size) {
        val line = settled[i]
        if (line.length > lineChars) {
          shortened = true
          out.append(line, 0, lineChars).append('…')
        } else {
          out.append(line)
        }
        out.append('\n')
      }
    }
    for (index in maxOf(0, live - lines) until live) {
      if (rows[index].count > lineChars) shortened = true
      rows[index].appendTo(out, lineChars)
      if (rows[index].count > lineChars) out.append('…')
      out.append('\n')
    }
    if (out.isNotEmpty()) out.setLength(out.length - 1)
    return TerminalTail(out.toString(), count, shortened)
  }

  private fun accept(c: Char) {
    if (highSurrogate != NO_CHAR) {
      val high = highSurrogate
      highSurrogate = NO_CHAR
      if (c.isLowSurrogate()) {
        if (parse == Parse.Text) print(0x10000 + ((high.code - 0xd800) shl 10) + (c.code - 0xdc00)) else parse = Parse.Text
        return
      }
      if (parse == Parse.Text) print(high.code) else parse = Parse.Text
    }
    when (parse) {
      Parse.Text -> text(c)
      Parse.Escape -> escape(c)
      Parse.Intermediate ->
        if (c != NUL && c !in ' '..'/') {
          parse = Parse.Text
          if (c !in '0'..'~') text(c)
        }
      Parse.Csi -> csi(c)
      Parse.Str ->
        when {
          c == ESC -> parse = Parse.StrEscape
          c == '\n' -> {
            parse = Parse.Text
            newline()
          }
          c == CAN || c == SUB || c == ST || (c == BEL && endsAtBell) -> parse = Parse.Text
        }
      Parse.StrEscape ->
        if (c == '\\') {
          parse = Parse.Text
        } else {
          parse = Parse.Escape
          escape(c)
        }
    }
  }

  private fun text(c: Char) {
    when {
      c == ESC -> parse = Parse.Escape
      control(c) -> Unit
      c < ' ' || c == '\u007f' -> Unit
      c in '\u0080'..'\u009f' ->
        when (c) {
          '\u0084' -> index()
          '\u0085' -> newline()
          '\u008d' -> reverseIndex()
          '\u009b' -> beginCsi()
          '\u0090', '\u0098', '\u009d', '\u009e', '\u009f' -> beginString(c == '\u009d')
          else -> Unit
        }
      c.isHighSurrogate() -> highSurrogate = c
      else -> print(c.code)
    }
  }

  private fun control(c: Char): Boolean {
    when (c) {
      '\n', '\u000b', '\u000c' -> newline()
      '\r' -> column = 0
      '\b' -> column = maxOf(0, column - 1)
      '\t' -> moveTo(row, (column / TAB + 1) * TAB)
      BEL, NUL -> Unit
      else -> return false
    }
    return true
  }

  private fun escape(c: Char) {
    if (c == ESC || control(c)) return
    parse = Parse.Text
    when (c) {
      '[' -> beginCsi()
      ']' -> beginString(true)
      'P', 'X', '^', '_' -> beginString(false)
      in ' '..'/' -> parse = Parse.Intermediate
      '7' -> save()
      '8' -> restore()
      'c' -> {
        dropSettled()
        clearScreen()
        savedRow = -1
      }
      'D' -> index()
      'E' -> newline()
      'M' -> reverseIndex()
      else ->
        if (c.isHighSurrogate()) {
          parse = Parse.Escape
          highSurrogate = c
        }
    }
  }

  private fun beginString(bell: Boolean) {
    parse = Parse.Str
    endsAtBell = bell
  }

  private fun beginCsi() {
    parse = Parse.Csi
    first = 0
    second = 0
    fields = 1
    readable = true
  }

  private fun csi(c: Char) {
    when {
      c in '0'..'9' -> if (fields == 1) first = digit(first, c) else if (fields == 2) second = digit(second, c)
      c == ';' -> fields++
      c == ESC -> parse = Parse.Escape
      control(c) -> Unit
      c == CAN || c == SUB -> parse = Parse.Text
      c in '@'..'~' -> {
        parse = Parse.Text
        if (readable) run(c)
      }
      c.isHighSurrogate() -> highSurrogate = c
      c >= '\u0080' -> parse = Parse.Text
      else -> readable = false
    }
  }

  private fun digit(value: Int, c: Char) = minOf(value * 10 + (c - '0'), MAX_PARAMETER)

  private fun run(final: Char) {
    val count = maxOf(1, first)
    val line = rows[row]
    when (final) {
      '@' -> grew(line.insert(column, minOf(count, MAX_MOVE)))
      'A' -> moveTo(row - count, column)
      'B', 'e' -> moveTo(row + count, column)
      'C', 'a' -> moveTo(row, column + count)
      'D' -> moveTo(row, column - count)
      'E' -> moveTo(row + count, 0)
      'F' -> moveTo(row - count, 0)
      'G', '`' -> moveTo(row, count - 1)
      'I' -> moveTo(row, (column / TAB + count) * TAB)
      'Z' -> moveTo(row, ((column + TAB - 1) / TAB - count) * TAB)
      'd' -> moveTo(count - 1, column)
      'H', 'f' -> moveTo(count - 1, maxOf(1, second) - 1)
      'b' -> repeatLast(minOf(count, MAX_MOVE))
      'X' -> line.blank(column, minOf(line.count, column + count))
      'K' ->
        when (first) {
          0 -> line.cut(column)
          1 -> line.blank(0, minOf(line.count, column + 1))
          2 -> line.cut(0)
        }
      'M' -> {
        val deleted = minOf(count, rows.size - row)
        repeat(deleted) { rows.add(rows.removeAt(row).also { it.cut(0) }) }
        column = 0
      }
      'L' -> {
        insertRows(row, minOf(count, ROWS))
        column = 0
      }
      'J' ->
        when (first) {
          0 -> {
            line.cut(column)
            while (rows.size > row + 1) discard(rows.lastIndex)
          }
          1 -> {
            for (above in 0 until row) rows[above].cut(0)
            line.blank(0, minOf(line.count, column + 1))
          }
          2 -> clearScreen()
          3 -> dropSettled()
        }
      'S', 'T' ->
        if (fields == 1) {
          val by = minOf(count, ROWS)
          if (final == 'S') repeat(minOf(by, rows.size)) { discard(0) } else insertRows(0, by)
          while (rows.size > row + 1 && rows.last().count == 0) discard(rows.lastIndex)
          moveTo(row, column)
        }
      's' -> save()
      'u' -> restore()
    }
  }

  private fun insertRows(at: Int, count: Int) {
    repeat(count) {
      if (rows.size == ROWS) discard(rows.lastIndex)
      rows.add(minOf(at, rows.size), blankRow())
    }
  }

  private fun blankRow(): TerminalRow = spares.removeLastOrNull() ?: TerminalRow()

  private fun discard(index: Int) {
    val gone = rows.removeAt(index)
    gone.cut(0)
    if (spares.size < ROWS) spares.add(gone)
  }

  private fun clearScreen() {
    while (rows.size > 1) discard(rows.lastIndex)
    rows[0].cut(0)
    row = 0
    column = 0
  }

  private fun dropSettled() {
    if (settledChars > 0) dropped = true
    settled.clear()
    settledChars = 0
  }

  private fun save() {
    savedRow = row
    savedColumn = column
  }

  private fun restore() {
    if (savedRow >= 0) moveTo(savedRow, savedColumn)
  }

  private fun moveTo(toRow: Int, toColumn: Int) {
    row = toRow.coerceIn(0, ROWS - 1)
    while (rows.size <= row) rows.add(blankRow())
    column = toColumn.coerceIn(0, maxOf(MAX_MOVE, rows[row].count))
  }

  private fun newline() {
    row++
    if (row >= ROWS) scrollOut()
    if (row >= rows.size) rows.add(blankRow())
    column = 0
  }

  private fun index() {
    val kept = column
    newline()
    column = kept
  }

  private fun reverseIndex() {
    if (row > 0) {
      moveTo(row - 1, column)
      return
    }
    if (rows.size == ROWS || rows.last().count == 0) discard(rows.lastIndex)
    rows.add(0, blankRow())
  }

  private fun print(code: Int) {
    val width = CellWidth.of(code)
    val line = rows[row]
    if (width == 0) {
      line.join(column, code)
      grew(1)
      return
    }
    val before = line.count
    line.put(column, code, width)
    column += width
    grew(maxOf(1, line.count - before))
  }

  private fun repeatLast(count: Int) {
    val code = rows[row].codeBefore(column)
    if (code >= 0) repeat(count) { print(code) }
  }

  private fun grew(by: Int) {
    grown += by
    if (grown > maxChars) bound()
  }

  private fun scrollOut() {
    lineScratch.setLength(0)
    rows[0].appendTo(lineScratch, rows[0].count)
    val line = lineScratch.toString()
    settled.addLast(line)
    settledChars += line.length + 1
    discard(0)
    row--
    if (savedRow > 0) savedRow--
    if (settledChars > maxChars + maxChars / 4) trimSettled(maxChars)
  }

  private fun bound() {
    grown = 0
    var held = rows.sumOf { it.size }
    while (held > maxChars && row > 0) {
      held -= rows[0].size
      scrollOut()
    }
    while (held > maxChars) {
      val longest = rows.indices.maxBy { rows[it].size }
      val removed = rows[longest].dropStart(held - maxChars)
      if (longest == row) column = maxOf(0, column - removed)
      if (longest == savedRow) savedColumn = maxOf(0, savedColumn - removed)
      dropped = true
      held = rows.sumOf { it.size }
    }
    if (settledChars + held > maxChars + maxChars / 4) trimSettled(maxChars - held)
  }

  private fun trimSettled(keep: Int) {
    if (settledChars <= keep) return
    dropped = true
    val maxOvershoot = maxChars / 4
    while (settled.isNotEmpty() && settledChars > keep) {
      val first = settled.first()
      val firstLen = first.length + 1
      val excess = settledChars - keep
      if (firstLen - 1 > excess + maxOvershoot) {
        settled[0] = first.substring(excess)
        settledChars -= excess
        break
      }
      settled.removeFirst()
      settledChars -= firstLen
    }
  }

  private enum class Parse { Text, Escape, Intermediate, Csi, Str, StrEscape }

  companion object {
    private const val ROWS = 64
    private const val TAB = 8
    private const val MAX_MOVE = 4_096
    private const val MAX_PARAMETER = 1_000_000
    private const val NO_CHAR = '\u0000'
    private const val NUL = '\u0000'
    private const val BEL = '\u0007'
    private const val CAN = '\u0018'
    private const val SUB = '\u001a'
    private const val ESC = '\u001b'
    private const val ST = '\u009c'

    fun isPlain(raw: String): Boolean = raw.none { (it < ' ' && it != '\n' && it != '\t') || it in '\u007f'..'\u009f' }
  }
}

private class TerminalRow {
  private var cells = NONE
  private var marks: HashMap<Int, String>? = null

  private var firstColumnMarkKey = 0
  private var markChars = 0

  var count = 0
    private set

  val size: Int
    get() = count + markChars

  fun write(column: Int, text: String, from: Int, to: Int) {
    val end = column + (to - from)
    open(column, end)
    for (at in from until to) cells[column + at - from] = text[at].code
  }

  fun put(column: Int, code: Int, width: Int) {
    open(column, column + width)
    cells[column] = code
    if (width == 2) cells[column + 1] = REST
  }

  private fun open(column: Int, end: Int) {
    if (end > cells.size) cells = cells.copyOf(maxOf(end, cells.size * 2, 32))
    if (column > count) cells.fill(BLANK, count, column) else clearWideGlyphAt(column)
    if (end < count) clearWideGlyphAt(end)
    forget(column, end)
    count = maxOf(count, end)
  }

  private fun clearWideGlyphAt(column: Int) {
    if (column >= count || cells[column] != REST) return
    forget(column - 1, column)
    cells[column - 1] = BLANK
    cells[column] = BLANK
  }

  fun join(column: Int, code: Int) {
    var base = minOf(column, count) - 1
    if (base < 0) return
    if (cells[base] == REST) base--
    val held = marks ?: HashMap<Int, String>().also { marks = it }
    val now = held[base + firstColumnMarkKey].orEmpty()
    if (now.length >= MAX_MARKS) return
    val next = StringBuilder(now).also { it.appendCode(code) }.toString()
    held[base + firstColumnMarkKey] = next
    markChars += next.length - now.length
  }

  fun codeBefore(column: Int): Int {
    if (column !in 1..count) return -1
    val code = cells[column - 1]
    return if (code == REST) cells[column - 2] else code
  }

  fun cut(column: Int) {
    if (column >= count) return
    clearWideGlyphAt(column)
    forget(column, count)
    count = column
    release()
  }

  private fun release() {
    if (cells.size > SMALL && count < cells.size / 4) cells = cells.copyOf(maxOf(count, SMALL))
  }

  fun blank(from: Int, to: Int) {
    if (from >= to) return
    clearWideGlyphAt(from)
    if (to < count) clearWideGlyphAt(to)
    forget(from, to)
    cells.fill(BLANK, from, to)
  }

  fun insert(column: Int, blanks: Int): Int {
    if (column >= count) return 0
    clearWideGlyphAt(column)
    if (count + blanks > cells.size) cells = cells.copyOf(maxOf(count + blanks, cells.size * 2))
    cells.copyInto(cells, column + blanks, column, count)
    cells.fill(BLANK, column, column + blanks)
    shiftMarks(column, blanks)
    count += blanks
    return blanks
  }

  /** Drops about [chars] from the start and returns the columns that went. */
  fun dropStart(chars: Int): Int {
    var columns = minOf(chars, count)
    if (columns < count && cells[columns] == REST) columns++
    if (columns == 0) return 0
    forget(0, columns)
    cells.copyInto(cells, 0, columns, count)
    firstColumnMarkKey += columns
    count -= columns
    release()
    return columns
  }

  private fun forget(from: Int, to: Int) {
    val held = marks ?: return
    if (to - from < held.size) {
      for (at in from until to) held.remove(at + firstColumnMarkKey)?.let { markChars -= it.length }
    } else {
      val keys = held.keys.iterator()
      while (keys.hasNext()) {
        val at = keys.next()
        if (at - firstColumnMarkKey !in from until to) continue
        markChars -= held.getValue(at).length
        keys.remove()
      }
    }
    if (held.isEmpty()) {
      marks = null
      firstColumnMarkKey = 0
    }
  }

  private fun shiftMarks(from: Int, by: Int) {
    val held = marks ?: return
    marks = held.entries.associateTo(HashMap(held.size)) { (at, text) -> (if (at - firstColumnMarkKey >= from) at + by else at) to text }
  }

  fun appendTo(out: StringBuilder, columns: Int) {
    for (at in 0 until minOf(columns, count)) {
      if (cells[at] == REST) continue
      out.appendCode(cells[at])
      marks?.get(at + firstColumnMarkKey)?.let(out::append)
    }
  }

  private fun StringBuilder.appendCode(code: Int) {
    if (code < 0x10000) {
      append(code.toChar())
    } else {
      append((0xd800 + ((code - 0x10000) shr 10)).toChar())
      append((0xdc00 + ((code - 0x10000) and 0x3ff)).toChar())
    }
  }

  private companion object {
    const val REST = -1
    const val BLANK = 0x20
    const val MAX_MARKS = 16
    const val SMALL = 8_192
    val NONE = IntArray(0)
  }
}
