package dev.deepu.fast.core.evidence

/**
 * Terminal output as a reader sees it: escape sequences dropped, carriage returns and backspaces
 * applied to the line they move on, other control characters dropped. Keeps the newest whole lines
 * within [maxChars] and says so in [dropped].
 */
internal class TerminalText(private val maxChars: Int) {
  private val done = StringBuilder()
  private val line = StringBuilder()
  private var column = 0
  private var escape = NONE

  var dropped: Boolean = false
    private set

  val length: Int
    get() = done.length + line.length

  fun clear() {
    done.setLength(0)
    line.setLength(0)
    column = 0
    escape = NONE
    dropped = false
  }

  fun append(text: String) {
    for (c in text) feed(c)
    trim()
  }

  fun text(): String = if (line.isEmpty()) done.toString() else StringBuilder(done.length + line.length).append(done).append(line).toString()

  private fun feed(c: Char) {
    when (escape) {
      NONE -> plain(c)
      AFTER_ESC ->
        escape =
          when (c) {
            '[' -> CSI
            ']', 'P', '^', '_', 'X' -> STRING
            in ' '..'/' -> INTERMEDIATE
            else -> NONE
          }
      INTERMEDIATE -> if (c !in ' '..'/') escape = NONE
      CSI -> csi(c)
      STRING ->
        when (c) {
          BEL -> escape = NONE
          ESC -> escape = STRING_ESC
          else -> Unit
        }
      STRING_ESC -> escape = if (c == '\\') NONE else STRING
    }
  }

  private var csiParam = 0
  private var csiFirst = true

  private fun csi(c: Char) {
    when {
      c in '0'..'9' -> if (csiFirst) csiParam = (csiParam * 10 + (c - '0')).coerceAtMost(9_999)
      c == ';' -> csiFirst = false
      c in '@'..'~' -> {
        when (c) {
          'K' -> if (csiParam == 0) line.setLength(column.coerceAtMost(line.length)) else if (csiParam == 2) line.setLength(0)
          'G' -> column = (csiParam.coerceAtLeast(1) - 1)
          'C' -> column += csiParam.coerceAtLeast(1)
          'D' -> column = (column - csiParam.coerceAtLeast(1)).coerceAtLeast(0)
          else -> Unit
        }
        escape = NONE
      }
      else -> Unit
    }
  }

  private fun plain(c: Char) {
    when {
      c == '\n' -> {
        done.append(line).append('\n')
        line.setLength(0)
        column = 0
      }
      c == '\r' -> column = 0
      c == '\b' -> if (column > 0) column--
      c == '\t' -> put(c)
      c == ESC -> escape = AFTER_ESC
      c == C1_CSI -> startCsi()
      c < ' ' || c == '\u007f' -> Unit
      else -> put(c)
    }
    if (escape == AFTER_ESC) {
      csiParam = 0
      csiFirst = true
    }
  }

  private fun startCsi() {
    escape = CSI
    csiParam = 0
    csiFirst = true
  }

  private fun put(c: Char) {
    while (line.length < column) line.append(' ')
    if (column < line.length) line[column] = c else line.append(c)
    column++
  }

  private fun trim() {
    if (length <= maxChars + maxChars / 4) return
    val excess = length - maxChars
    if (excess <= 0) return
    if (excess >= done.length) {
      done.setLength(0)
      if (line.length > maxChars) {
        val cut = line.length - maxChars
        line.deleteRange(0, cut)
        column = (column - cut).coerceAtLeast(0)
      }
    } else {
      val newline = done.indexOf('\n', excess)
      done.deleteRange(0, if (newline < 0) done.length else newline + 1)
    }
    dropped = true
  }

  companion object {
    private const val NONE = 0
    private const val AFTER_ESC = 1
    private const val INTERMEDIATE = 2
    private const val CSI = 3
    private const val STRING = 4
    private const val STRING_ESC = 5
    private const val ESC = '\u001b'
    private const val BEL = '\u0007'
    private const val C1_CSI = '\u009b'

    /** [raw] as a terminal shows it, or [raw] itself when nothing in it moves the cursor or styles text. */
    fun readable(raw: String): String {
      var plain = true
      for (c in raw) {
        if ((c < ' ' && c != '\n' && c != '\t') || c == '\u007f' || c == C1_CSI) {
          plain = false
          break
        }
      }
      if (plain) return raw
      return TerminalText(Int.MAX_VALUE / 2).also { it.append(raw) }.text()
    }
  }
}
