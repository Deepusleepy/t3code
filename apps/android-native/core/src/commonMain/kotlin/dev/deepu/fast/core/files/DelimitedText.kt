package dev.deepu.fast.core.files

class DelimitedTable(val rows: List<List<String>>, val truncated: Boolean)

private const val ROWS = 500
private const val COLUMNS = 32
private const val CELL_CHARS = 2048
private const val INPUT_CHARS = 2 * 1024 * 1024

fun readDelimited(delimiter: Char, read: () -> Int): DelimitedTable {
  require(delimiter == ',' || delimiter == '\t')
  val rows = ArrayList<List<String>>()
  var row = ArrayList<String>()
  val cell = StringBuilder()
  var quoted = false
  var closed = false
  var skipLf = false
  var truncated = false
  var started = false

  fun finishCell() {
    if (row.size < COLUMNS) row.add(cell.toString()) else truncated = true
    cell.clear()
    closed = false
  }

  fun append(c: Char) {
    if (cell.length < CELL_CHARS && row.size < COLUMNS) cell.append(c) else truncated = true
  }

  for (index in 0..INPUT_CHARS) {
    val code = read()
    if (code < 0) {
      require(!quoted)
      if (started) {
        finishCell()
        rows.add(row)
      }
      return DelimitedTable(rows, truncated)
    }
    val c = code.toChar()
    if (index == 0 && c == '\uFEFF') continue
    val afterCr = skipLf
    skipLf = false
    if (afterCr && c == '\n') continue
    if (rows.size == ROWS || index == INPUT_CHARS) return DelimitedTable(rows, true)
    started = true
    when {
      quoted && c == '"' -> {
        quoted = false
        closed = true
      }
      quoted -> append(c)
      c == delimiter -> finishCell()
      c == '\r' || c == '\n' -> {
        finishCell()
        rows.add(row)
        row = ArrayList()
        started = false
        skipLf = c == '\r'
      }
      c == '"' -> {
        if (closed) append('"') else require(cell.isEmpty())
        quoted = true
        closed = false
      }
      else -> {
        require(!closed)
        append(c)
      }
    }
  }
  return DelimitedTable(rows, true)
}
