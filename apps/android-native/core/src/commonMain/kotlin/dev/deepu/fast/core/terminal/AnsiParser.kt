package dev.deepu.fast.core.terminal

class AnsiParser(val grid: TerminalGrid = TerminalGrid()) {
  private enum class Mode { Ground, Escape, Intermediate, Csi, StringControl, Osc }

  private var mode = Mode.Ground
  private var skipping = false
  private var high = 0
  private var pending = 0
  private var utf8 = 0
  private var minimum = 0
  private val params = IntArray(32)
  private var last = 0
  private var privateMode = false
  private var ignore = false
  var bracketedPaste = false
    private set

  fun reset() {
    grid.reset()
    discardPartialInput()
    bracketedPaste = false
  }

  internal fun clearHistory() {
    discardPartialInput()
    grid.move(0, 0)
    grid.erase(2, display = true)
    grid.erase(3, display = true)
  }

  private fun discardPartialInput() {
    mode = Mode.Ground
    skipping = false
    high = 0
    pending = 0
  }

  internal fun skipContinuation(state: Int) {
    mode = when (state and 7) {
      1 -> Mode.Escape
      2 -> Mode.Intermediate
      3 -> Mode.Csi
      4, 5 -> Mode.StringControl
      6 -> Mode.Osc
      else -> Mode.Ground
    }
    high = state ushr 3
    skipping = mode != Mode.Escape && mode != Mode.Ground
  }

  private fun skipCode(code: Int) {
    when {
      code == 27 -> mode = Mode.Escape
      code == 24 || code == 26 -> mode = Mode.Ground
      mode == Mode.Osc -> if (code == 7) mode = Mode.Ground
      code >= 128 -> skipContinuationBytes(code)
      mode == Mode.Csi && code in 64..126 -> mode = Mode.Ground
      mode == Mode.Intermediate && code in 48..126 -> mode = Mode.Ground
      mode == Mode.Csi && code < 16 -> control(code)
    }
    skipping = mode != Mode.Escape && mode != Mode.Ground
  }

  private fun skipContinuationBytes(code: Int) {
    var shift = if (code > 0xffff) 12 else if (code > 0x7ff) 6 else 0
    while (shift >= 0) {
      when (val byte = 0x80 or ((code ushr shift) and 63)) {
        in 0xa0..0xbf -> Unit
        0x9d -> {
          mode = Mode.Osc
          return
        }
        0x90, 0x98, 0x9e, 0x9f -> mode = Mode.StringControl
        0x9b -> mode = Mode.Csi
        else -> {
          mode = Mode.Ground
          if (byte == 0x84 || byte == 0x85) {
            if (byte == 0x85) grid.move(0, grid.y)
            grid.lineFeed()
          }
          repeat(shift / 6) { grid.print(0xfffd) }
          return
        }
      }
      shift -= 6
    }
  }

  fun feed(text: String) {
    for (char in text) {
      if (high != 0) {
        val lead = high
        high = 0
        if (char.isLowSurrogate()) {
          accept(0x10000 + ((lead - 0xd800) shl 10) + char.code - 0xdc00)
          continue
        }
        if (!skipping) accept(0xfffd)
      }
      when {
        skipping && char.isLowSurrogate() -> continue
        char.isHighSurrogate() -> high = char.code
        char.isLowSurrogate() -> accept(0xfffd)
        else -> accept(char.code)
      }
    }
  }

  fun feed(bytes: ByteArray) {
    for (byte in bytes) {
      val b = byte.toInt() and 255
      if (pending > 0) {
        if (b in 0x80..0xbf) {
          utf8 = (utf8 shl 6) or (b and 63)
          if (--pending == 0) accept(if (utf8 in minimum..0x10ffff && utf8 !in 0xd800..0xdfff) utf8 else 0xfffd)
          continue
        }
        pending = 0
        accept(0xfffd)
      }
      when (b) {
        in 0..127 -> accept(b)
        in 0xc2..0xdf -> beginUtf8(b and 31, 1, 128)
        in 0xe0..0xef -> beginUtf8(b and 15, 2, 0x800)
        in 0xf0..0xf4 -> beginUtf8(b and 7, 3, 0x10000)
        else -> accept(0xfffd)
      }
    }
  }

  private fun beginUtf8(prefix: Int, count: Int, min: Int) {
    utf8 = prefix
    pending = count
    minimum = min
  }

  private fun control(code: Int) {
    when (code) {
      8 -> grid.move(grid.x - 1, grid.y)
      9 -> grid.move((grid.x / 8 + 1) * 8, grid.y)
      10, 11, 12 -> grid.lineFeed()
      13 -> grid.move(0, grid.y)
    }
  }

  private fun accept(code: Int) {
    when {
      skipping -> skipCode(code)
      code == 27 -> mode = Mode.Escape
      code == 24 || code == 26 || code == 0x9c -> mode = Mode.Ground
      mode == Mode.Osc -> if (code == 7) mode = Mode.Ground
      mode == Mode.StringControl -> return
      code == 0x9b -> beginCsi()
      code == 0x9d -> mode = Mode.Osc
      code < 32 -> control(code)
      code in 127..159 -> return
      mode == Mode.Ground -> grid.print(code)
      mode == Mode.Csi -> csi(code)
      code in 32..47 -> mode = Mode.Intermediate
      mode == Mode.Intermediate || code > 127 -> mode = Mode.Ground
      else -> {
        mode = Mode.Ground
        when (code.toChar()) {
          '[' -> beginCsi()
          ']' -> mode = Mode.Osc
          'P', 'X', '^', '_' -> mode = Mode.StringControl
          'D' -> grid.lineFeed()
          'E' -> {
            grid.move(0, grid.y)
            grid.lineFeed()
          }
          'c' -> reset()
        }
      }
    }
  }

  private fun beginCsi() {
    mode = Mode.Csi
    last = 0
    params[0] = 0
    privateMode = false
    ignore = false
  }

  private fun csi(code: Int) {
    when {
      code >= 64 -> {
        mode = Mode.Ground
        if (!ignore && code <= 126) dispatch(code.toChar())
      }
      ignore -> return
      code == 63 && last == 0 && params[0] == 0 -> privateMode = true
      code in 48..57 -> params[last] = minOf(1_000_000, params[last] * 10 + code - 48)
      code == 59 && last < params.lastIndex -> params[++last] = 0
      else -> ignore = true
    }
  }

  private fun dispatch(final: Char) {
    if (privateMode) {
      if (final != 'h' && final != 'l') return
      val enable = final == 'h'
      for (i in 0..last) when (params[i]) {
        25 -> grid.cursorVisible = enable
        1049 -> grid.alternate(enable)
        2004 -> bracketedPaste = enable
      }
      return
    }
    val step = maxOf(1, params[0])
    when (final) {
      'A' -> grid.move(grid.x, grid.y - step)
      'B' -> grid.move(grid.x, grid.y + step)
      'C' -> grid.move(grid.x + step, grid.y)
      'D' -> grid.move(grid.x - step, grid.y)
      'G' -> grid.move(step - 1, grid.y)
      'H', 'f' -> grid.move(if (last >= 1) params[1] - 1 else 0, step - 1)
      'J', 'K' -> grid.erase(params[0], display = final == 'J')
      'm' -> style()
    }
  }

  private fun style() = with(TerminalStyle) {
    var i = 0
    while (i <= last) {
      when (val p = params[i++]) {
        0 -> {
          grid.flags = 0
          grid.fg = DEFAULT
          grid.bg = DEFAULT
        }
        1 -> grid.flags = grid.flags or BOLD
        2 -> grid.flags = grid.flags or DIM
        3 -> grid.flags = grid.flags or ITALIC
        4 -> grid.flags = grid.flags or UNDERLINE
        7 -> grid.flags = grid.flags or INVERSE
        22 -> grid.flags = grid.flags and (BOLD or DIM).inv()
        23 -> grid.flags = grid.flags and ITALIC.inv()
        24 -> grid.flags = grid.flags and UNDERLINE.inv()
        27 -> grid.flags = grid.flags and INVERSE.inv()
        in 30..37 -> grid.fg = INDEXED + p - 30
        in 40..47 -> grid.bg = INDEXED + p - 40
        in 90..97 -> grid.fg = INDEXED + p - 90 + 8
        in 100..107 -> grid.bg = INDEXED + p - 100 + 8
        39 -> grid.fg = DEFAULT
        49 -> grid.bg = DEFAULT
        38, 48 -> {
          if (i > last) break
          val color = when (params[i++]) {
            5 -> if (i <= last) INDEXED + params[i++].coerceAtMost(255) else break
            2 -> {
              if (i + 2 > last) break
              (params[i++].coerceAtMost(255) shl 16) or (params[i++].coerceAtMost(255) shl 8) or params[i++].coerceAtMost(255)
            }
            else -> continue
          }
          if (p == 38) grid.fg = color else grid.bg = color
        }
      }
    }
  }
}
