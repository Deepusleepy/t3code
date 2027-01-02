package dev.deepu.fast.app.files

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.theme.FastTheme
import dev.deepu.fast.core.files.Cells
import dev.deepu.fast.core.files.SourceColors
import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.markdown.CodeToken
import kotlin.math.ceil

private const val CLUSTER = 256
private val ROW_HEIGHT = 19.sp

/** Draws source straight onto the canvas, one call a colored run, at places the cell grid already knows. No text layout is made. */
internal class SourcePainter(theme: FastTheme, density: Density, diff: Boolean = false) {
  private val paint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      typeface = Typeface.MONOSPACE
      textSize = with(density) { if (diff) 14.sp.toPx() else theme.type.captionMono.fontSize.toPx() }
    }
  private val plain = theme.colors.foreground.toArgb()
  private val muted = theme.colors.foregroundTertiary.toArgb()
  private val tokens = IntArray(CodeToken.entries.size) {
    val token = CodeToken.entries[it]
    if (diff && token == CodeToken.Keyword) {
      if (theme.colors.isDark) 0xFFC9A0FF.toInt() else 0xFF7435AB.toInt()
    } else theme.syntax.of(token).toArgb()
  }
  private val buffer = CharArray(CLUSTER)

  /** One character's width, in pixels. */
  val cell: Float = paint.measureText("0")
  val rowHeight: Int = ceil(with(density) { ROW_HEIGHT.toPx() }).toInt()
  private val baseline = (rowHeight - paint.descent() - paint.ascent()) / 2

  /** Draws the part of [row] between two cells, with the row's top at [y]. */
  fun row(canvas: Canvas, rows: SourceRows, row: Int, y: Float, fromCell: Int, toCell: Int, colors: SourceColors) {
    val text = rows.source.text
    val end = rows.end(row)
    var index = if (fromCell <= 0) rows.start(row) else rows.offsetAt(row, fromCell)
    var column = if (fromCell <= 0) 0 else rows.cellOf(row, index)
    var run = colors.firstAfter(index)
    val baseY = y + baseline
    while (index < end && column < toCell) {
      while (run < colors.count && colors.end(run) <= index) run++
      val isColored = run < colors.count && colors.start(run) <= index
      val stop = minOf(end, if (run == colors.count) end else if (isColored) colors.end(run) else colors.start(run))
      paint.color = if (isColored) tokens[colors.token(run).ordinal] else plain
      while (index < stop && column < toCell) {
        val char = text[index]
        if (char == ' ') {
          column++
          index++
          continue
        }
        if (isAscii(char)) {
          val most = minOf(stop - index, toCell - column, CLUSTER)
          var count = 1
          while (count < most && isAscii(text[index + count])) count++
          canvas.drawText(text, index, index + count, column * cell, baseY, paint)
          column += count
          index += count
        } else {
          val width = Cells.width(char, column)
          var count = 1
          while (index + count < end && count < CLUSTER && Cells.width(text[index + count], column) == 0) count++
          if (char >= ' ') {
            text.toCharArray(buffer, 0, index, index + count)
            val narrowed = fitTo(width, count)
            canvas.drawText(buffer, 0, count, column * cell, baseY, paint)
            if (narrowed) paint.textScaleX = 1f
          }
          column += width
          index += count
        }
      }
    }
  }

  /** Draws [number] so that it ends at [right]. */
  fun number(canvas: Canvas, number: Int, right: Float, y: Float) {
    var left = number
    var at = CLUSTER
    while (left > 0) {
      buffer[--at] = '0' + left % 10
      left /= 10
    }
    paint.color = muted
    canvas.drawText(buffer, at, CLUSTER - at, right - (CLUSTER - at) * cell, y + baseline, paint)
  }

  /** A fallback font may draw a character wider than its cells, so it is narrowed to keep off its neighbor. */
  private fun fitTo(cells: Int, count: Int): Boolean {
    val drawn = paint.measureText(buffer, 0, count)
    if (drawn > cells * cell) {
      paint.textScaleX = cells * cell / drawn
      return true
    }
    return false
  }

  private fun isAscii(char: Char): Boolean = char in ' '..'~'
}
