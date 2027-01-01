package dev.deepu.fast.app.terminal

import android.graphics.Canvas as NativeCanvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.terminal.TerminalFrame
import dev.deepu.fast.core.terminal.TerminalRow
import dev.deepu.fast.core.terminal.TerminalSize
import dev.deepu.fast.core.terminal.TerminalSnapshot
import dev.deepu.fast.core.terminal.TerminalStyle
import dev.deepu.fast.core.terminal.TerminalStatus
import kotlin.math.ceil
import kotlinx.coroutines.flow.conflate

enum class TerminalCursor { Block, Bar, Underline }

internal class TerminalPainter(fontSize: Float, colors: FastColors) {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    typeface = Typeface.MONOSPACE
    textSize = fontSize
    fontFeatureSettings = "'liga' 0, 'kern' 0"
  }
  val cellWidth = paint.measureText("M").coerceAtLeast(1f)
  val cellHeight = ceil(maxOf(fontSize * 1.32f, paint.descent() - paint.ascent()))
  private val baseline = (cellHeight - paint.descent() - paint.ascent()) / 2
  private val foreground = colors.foreground.toArgb()
  private val background = colors.screen.toArgb()
  private val cursor = colors.primaryText.toArgb()
  private val chars = CharArray(1000)
  private val palette = if (colors.isDark) {
    intArrayOf(0x202124, 0xff7777, 0x71d693, 0xe8c975, 0x76abff, 0xe099ff, 0x62d5df, 0xd4d4d8,
      0x92929b, 0xff9c99, 0x98efb4, 0xffe28d, 0x9ac5ff, 0xefb8ff, 0x95eff5, 0xffffff)
  } else {
    intArrayOf(0x18181b, 0xb32032, 0x087038, 0x875500, 0x154fc4, 0x8628ae, 0x056575, 0xb4b4ba,
      0x686870, 0xd02538, 0x078342, 0x996400, 0x2661db, 0xa435ba, 0x00798a, 0xfafafa)
  }

  fun viewport(size: IntSize) = if (size.width > 0 && size.height > 0) {
    TerminalSize.clamped((size.width / cellWidth).toInt(), (size.height / cellHeight).toInt())
  } else null

  private fun level(index: Int) = if (index == 0) 0 else 55 + index * 40

  internal fun color(value: Int, fallback: Int): Int {
    if (value == TerminalStyle.DEFAULT) return fallback
    val index = value - TerminalStyle.INDEXED
    return when {
      index < 0 -> Color.BLACK or value
      index < 16 -> Color.BLACK or palette[index]
      index < 232 -> {
        val n = index - 16
        Color.rgb(level(n / 36), level(n / 6 % 6), level(n % 6))
      }
      else -> Color.BLACK or ((8 + (index - 232) * 10) * 0x010101)
    }
  }

  fun draw(canvas: NativeCanvas, screen: TerminalSnapshot, shape: TerminalCursor, firstRow: Int, shift: Float) {
    for (y in firstRow until screen.size.rows) {
      val top = (y - firstRow) * cellHeight + shift
      if (top >= canvas.height) break
      val row = screen[y]
      var x = 0
      while (x < row.cols) {
        val start = x
        val fg = row.foreground(x)
        val bg = row.background(x)
        val flags = row.flags(x)
        do { x++ } while (x < row.cols && row.foreground(x) == fg && row.background(x) == bg && row.flags(x) == flags)
        val ink = color(fg, foreground)
        val paper = color(bg, background)
        val inverse = flags and TerminalStyle.INVERSE != 0
        paint.color = if (inverse) ink else paper
        if (paint.color != background) canvas.drawRect(start * cellWidth, top, x * cellWidth, top + cellHeight, paint)
        paint.color = if (inverse) paper else ink
        if (flags and TerminalStyle.DIM != 0) paint.alpha = 150
        paint.isFakeBoldText = flags and TerminalStyle.BOLD != 0
        paint.textSkewX = if (flags and TerminalStyle.ITALIC != 0) -0.22f else 0f
        if (flags and TerminalStyle.UNDERLINE != 0) {
          canvas.drawRect(start * cellWidth, top + baseline + 1f, x * cellWidth, top + baseline + 1f + cellHeight / 18f, paint)
        }
        drawRun(canvas, row, start, x, top + baseline)
      }
    }
    if (!screen.cursorVisible || screen.cursorRow < firstRow) return
    val left = screen.cursorCol * cellWidth
    val top = (screen.cursorRow - firstRow) * cellHeight + shift
    paint.color = cursor
    when (shape) {
      TerminalCursor.Block -> {
        paint.alpha = 155
        canvas.drawRect(left, top, left + cellWidth, top + cellHeight, paint)
      }
      TerminalCursor.Bar -> canvas.drawRect(left, top, left + cellWidth / 5, top + cellHeight, paint)
      TerminalCursor.Underline -> canvas.drawRect(left, top + cellHeight * .89f, left + cellWidth, top + cellHeight, paint)
    }
  }

  private fun drawRun(canvas: NativeCanvas, row: TerminalRow, start: Int, end: Int, y: Float) {
    var col = start
    while (col < end) {
      val code = row.codePoint(col)
      val marks = row.combining(col)
      if (code !in 32..126 || marks.isNotEmpty()) {
        if (code != 0) {
          val count = Character.toChars(code, chars, 0)
          marks.toCharArray(chars, count)
          canvas.drawText(chars, 0, count + marks.length, col * cellWidth, y, paint)
        }
        col++
      } else {
        val first = col
        var length = 0
        do {
          val c = row.codePoint(col)
          chars[col - first] = c.toChar()
          if (c != 32) length = col - first + 1
          col++
        } while (col < end && row.codePoint(col) in 32..126 && row.combining(col).isEmpty())
        if (length > 0) canvas.drawText(chars, 0, length, first * cellWidth, y, paint)
      }
    }
  }
}

private fun TerminalFrame.liveTop(extra: Int): Int {
  if (extra == 0) return screen.scrollback
  val last = screen.size.rows - 1
  if (screen.cursorVisible && summary?.status == TerminalStatus.Running) {
    return screen.scrollback + (screen.cursorRow - screen.offset - last + extra).coerceIn(0, extra)
  }
  for (y in last downTo last - extra + 1) {
    val row = screen[y]
    for (x in 0 until row.cols) {
      if (row.codePoint(x) != 32 || row.background(x) != TerminalStyle.DEFAULT) {
        return screen.scrollback + y - last + extra
      }
    }
  }
  return screen.scrollback
}

@Composable
internal fun TerminalCanvas(
  frame: State<TerminalFrame>?,
  cursor: TerminalCursor,
  onViewport: (TerminalSize?) -> Unit,
  scrollTo: suspend (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = dev.deepu.fast.app.theme.DarkTheme.colors
  val density = LocalDensity.current
  val fontSize = with(density) { 13.sp.toPx() }
  val painter = remember(fontSize, colors) { TerminalPainter(fontSize, colors) }
  var pixels by remember { mutableStateOf(IntSize.Zero) }
  val viewport = remember(pixels, painter) { painter.viewport(pixels) }
  LaunchedEffect(viewport) { onViewport(viewport) }
  val bounds = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)
    .onSizeChanged { pixels = it }.testTag("terminal-viewport").clipToBounds()
  if (frame == null || viewport == null) {
    Box(modifier.then(bounds))
    return
  }

  val grid by remember { derivedStateOf { frame.value.screen.size } }
  val extra = (grid.rows - viewport.rows).coerceAtLeast(0)
  var anchor by remember { mutableFloatStateOf(Float.NaN) }
  val scroll = rememberScrollableState { delta ->
    val bottom = (frame.value.screen.scrollback + extra).toFloat()
    val live = frame.value.liveTop(extra).toFloat()
    val old = if (anchor.isNaN()) live else minOf(anchor, bottom)
    val next = (old - delta / painter.cellHeight).coerceIn(0f, bottom)
    anchor = if (next == live) Float.NaN else next
    (old - next) * painter.cellHeight
  }
  LaunchedEffect(frame) {
    var previousHistory = 0
    snapshotFlow {
      val screen = frame.value.screen
      if (screen.offset > 0) screen.scrollback else 0
    }.collect { history ->
      if (history == 0 && anchor < previousHistory) anchor = Float.NaN
      previousHistory = history
    }
  }
  LaunchedEffect(extra) {
    snapshotFlow {
      if (anchor.isNaN()) 0 else {
        val history = frame.value.screen.scrollback
        if (anchor > history + extra || history + extra == 0) -1 else (history - anchor.toInt()).coerceAtLeast(0)
      }
    }.conflate().collect { lines ->
      if (lines < 0) anchor = Float.NaN
      else if (frame.value.screen.offset != lines) scrollTo(lines)
    }
  }
  val browsing by remember { derivedStateOf { !anchor.isNaN() } }
  Box(modifier.clipToBounds().scrollable(scroll, Orientation.Vertical)) {
    Box(bounds.horizontalScroll(rememberScrollState())) {
      val width = with(density) { (grid.cols * painter.cellWidth).toDp() }
      Canvas(Modifier.fillMaxHeight().width(width)) {
        val screen = frame.value.screen
        val line = if (anchor.isNaN()) frame.value.liveTop(extra).toFloat() else anchor
        val first = (line.toInt() - screen.scrollback).coerceIn(0, extra)
        val topLine = screen.scrollback - screen.offset + first
        val shift = if (anchor.isNaN()) 0f else (topLine - line) * painter.cellHeight
        painter.draw(drawContext.canvas.nativeCanvas, screen, cursor, first, shift)
      }
    }
    if (browsing) {
      Pressable(
        { anchor = Float.NaN },
        Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).heightIn(min = 48.dp).clip(CircleShape).background(colors.primary),
      ) {
        Txt(TerminalWords.Jump, Fast.type.captionMedium, colors.primaryForeground, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
      }
    }
  }
}
