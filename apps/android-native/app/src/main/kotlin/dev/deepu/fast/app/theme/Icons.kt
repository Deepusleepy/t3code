package dev.deepu.fast.app.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

@Immutable
class Glyph(private val pathData: String, val filled: Boolean = false) {
  val path: Path by lazy(LazyThreadSafetyMode.NONE) { parseSvgPath(pathData).apply { if (filled) fillType = PathFillType.EvenOdd } }
}

object Glyphs {
  val ArrowBackUp = Glyph("M9 14l-4 -4l4 -4 M5 10h11a4 4 0 1 1 0 8h-1")
  val ArrowUp = Glyph("M12 5l0 14 M18 11l-6 -6 M6 11l6 -6")
  val ChevronDown = Glyph("M6 9l6 6l6 -6")
  val ChevronLeft = Glyph("M15 6l-6 6l6 6")
  val ChevronRight = Glyph("M9 6l6 6l-6 6")
  val ChevronUp = Glyph("M6 15l6 -6l6 6")
  val Plus = Glyph("M12 5l0 14 M5 12l14 0")
  val Close = Glyph("M18 6l-12 12 M6 6l12 12")
  val Check = Glyph("M5 12l5 5l10 -10")
  val Stop = Glyph("M7 5h10a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2z", filled = true)
  val Dots = Glyph("M4 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M18 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0")
  val Folder = Glyph("M5 4h4l3 3h7a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2")
  val Terminal =
    Glyph("M8 9l3 3l-3 3 M13 15l3 0 M3 6a2 2 0 0 1 2 -2h14a2 2 0 0 1 2 2v12a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2z")
  val Settings =
    Glyph(
      "M10.3 4.3c.4 -1.8 3 -1.8 3.4 0a1.7 1.7 0 0 0 2.6 1.1c1.5 -.9 3.3 .8 2.4 2.4a1.7 1.7 0 0 0 1 2.5c1.8 .4 1.8 3 0 3.4a1.7 1.7 0 0 0 -1 2.6c.9 1.5 -.8 3.3 -2.4 2.4a1.7 1.7 0 0 0 -2.6 1c-.4 1.8 -3 1.8 -3.4 0a1.7 1.7 0 0 0 -2.6 -1c-1.5 .9 -3.3 -.8 -2.4 -2.4a1.7 1.7 0 0 0 -1 -2.6c-1.8 -.4 -1.8 -3 0 -3.4a1.7 1.7 0 0 0 1 -2.6c-.9 -1.5 .8 -3.3 2.4 -2.4c1 .6 2.3 .1 2.6 -1z M9 12a3 3 0 1 0 6 0a3 3 0 0 0 -6 0"
    )
  val Working = Glyph("M12 3a9 9 0 1 0 9 9 M12 12m-2.5 0a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0")
  val Waiting = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M12 12m-3 0a3 3 0 1 0 6 0a3 3 0 1 0 -6 0")
  val AlertCircle = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M12 8v4 M12 16h.01")
  val HelpCircle =
    Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M12 17v.01 M12 13.5a1.5 1.5 0 0 1 1 -1.5a2.6 2.6 0 1 0 -3 -4")
  val Shield =
    Glyph("M12 3a12 12 0 0 0 8.5 3a12 12 0 0 1 -8.5 15a12 12 0 0 1 -8.5 -15a12 12 0 0 0 8.5 -3 M12 9v2 M12 15v.01")
  val Person = Glyph("M8 7a4 4 0 1 0 8 0a4 4 0 0 0 -8 0 M6 21v-2a4 4 0 0 1 4 -4h4a4 4 0 0 1 4 4v2")
  val Circle = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0")
  val CheckCircle = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M9 12l2 2l4 -4")
  val Clock = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M12 7v5l3 3")
  val Pin = Glyph("M15 4.5l-4 4l-4 1.5l-1.5 1.5l7 7l1.5 -1.5l1.5 -4l4 -4 M9 15l-4.5 4.5 M14.5 4l5.5 5.5")
  val WifiOff =
    Glyph(
      "M12 18h.01 M9.17 15.17a4 4 0 0 1 5.66 0 M6.34 12.34a8 8 0 0 1 4.17 -2.2 M3.51 9.51a12 12 0 0 1 3.5 -2.4 M3 3l18 18"
    )
  val Changes = Glyph("M5 3h14v18H5z M9 9h6 M12 6v6 M9 16h6")
  val Filters = Glyph("M4 6h16 M7 12h10 M10 18h4")
  val Inbox = Glyph("M3 13l3 -9h12l3 9v6a1 1 0 0 1 -1 1h-16a1 1 0 0 1 -1 -1z M3 13h5l2 3h4l2 -3h5")
  val Search = Glyph("M3 10a7 7 0 1 0 14 0a7 7 0 1 0 -14 0 M21 21l-6 -6")
  val Eye =
    Glyph(
      "M10 12a2 2 0 1 0 4 0a2 2 0 0 0 -4 0 M21 12c-2.4 4 -5.4 6 -9 6c-3.6 0 -6.6 -2 -9 -6c2.4 -4 5.4 -6 9 -6c3.6 0 6.6 2 9 6"
    )
  val Archive = Glyph("M3 6a2 2 0 0 1 2 -2h14a2 2 0 0 1 2 2a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2 M5 8v10a2 2 0 0 0 2 2h10a2 2 0 0 0 2 -2v-10 M10 12h4")
  val Groups = Glyph("M0.55279 5.60557L11.5528 0.10557C11.8343 -0.03519 12.1657 -0.03519 12.4472 0.10557L23.4472 5.60557C23.9412 5.85256 24.1414 6.45324 23.8944 6.94721C23.7977 7.14074 23.6407 7.29766 23.4472 7.39443L12.4472 12.8944C12.1657 13.0352 11.8343 13.0352 11.5528 12.8944L0.55279 7.39443C0.05881 7.14744 -0.14142 6.54676 0.10557 6.05279C0.20234 5.85926 0.35926 5.70234 0.55279 5.60557ZM3.23607 6.5L12 10.882L20.7639 6.5L12 2.11803ZM1.44721 11.1056L12 16.382L22.5528 11.1056C23.0468 10.8586 23.6474 11.0588 23.8944 11.5528C24.1414 12.0468 23.9412 12.6474 23.4472 12.8944L12.4472 18.3944C12.1657 18.5352 11.8343 18.5352 11.5528 18.3944L0.55279 12.8944C0.05881 12.6474 -0.14142 12.0468 0.10557 11.5528C0.35256 11.0588 0.95324 10.8586 1.44721 11.1056ZM1.44721 16.6056L12 21.882L22.5528 16.6056C23.0468 16.3586 23.6474 16.5588 23.8944 17.0528C24.1414 17.5468 23.9412 18.1474 23.4472 18.3944L12.4472 23.8944C12.1657 24.0352 11.8343 24.0352 11.5528 23.8944L0.55279 18.3944C0.05881 18.1474 -0.14142 17.5468 0.10557 17.0528C0.35256 16.5588 0.95324 16.3586 1.44721 16.6056Z", filled = true)
  val ComposeFrame = Glyph("M15.45 5H8.05q-4.4 0-4.4 4.4v7.16q0 4.4 4.4 4.4h7.15q4.4 0 4.4-4.4V9.02")
  val ComposePencil = Glyph("m9.02 15.76.77-2.35L19.25 3.96l1.72 1.72-9.46 9.46-2.18.86q-.46.14-.31-.24ZM19.82 3.38l.81-.8q.64-.65 1.32.02l.37.37q.68.68.03 1.33l-.82.81Z", filled = true)
  val Pencil = Glyph("M4 20h4l10.5 -10.5a2.83 2.83 0 1 0 -4 -4l-10.5 10.5v4 M13.5 6.5l4 4")
  val Globe =
    Glyph(
      "M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M3.6 9h16.8 M3.6 15h16.8 M11.5 3a17 17 0 0 0 0 18 M12.5 3a17 17 0 0 1 0 18"
    )
  val Robot =
    Glyph(
      "M6 6h12a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-12a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2 M9 10v.01 M15 10v.01 M9 14h6 M12 6v-3"
    )
  val Tool = Glyph("M7 10h3v-3l-3.5 -3.5a6 6 0 0 1 8 8l6 6a2 2 0 0 1 -3 3l-6 -6a6 6 0 0 1 -8 -8l3.5 3.5")
  val Message =
    Glyph("M8 9h8 M8 13h6 M18 4a3 3 0 0 1 3 3v8a3 3 0 0 1 -3 3h-5l-5 3v-3h-2a3 3 0 0 1 -3 -3v-8a3 3 0 0 1 3 -3h12z")
  val Sparkle = Glyph("M12 3l1.9 5.1l5.1 1.9l-5.1 1.9l-1.9 5.1l-1.9 -5.1l-5.1 -1.9l5.1 -1.9z")
  val Copy =
    Glyph(
      "M8 10a2 2 0 0 1 2 -2h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2z M16 8v-2a2 2 0 0 0 -2 -2h-8a2 2 0 0 0 -2 2v8a2 2 0 0 0 2 2h2"
    )
  val Share =
    Glyph("M3 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M15 6a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M15 18a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M8.7 10.7l6.6 -3.4 M8.7 13.3l6.6 3.4")
  val SelectText = Glyph("M10 12h4 M9 4a3 3 0 0 1 3 3v10a3 3 0 0 1 -3 3 M15 4a3 3 0 0 0 -3 3v10a3 3 0 0 0 3 3")
  val Refresh = Glyph("M20 11a8.1 8.1 0 0 0 -15.5 -2m-.5 -4v4h4 M4 13a8.1 8.1 0 0 0 15.5 2m.5 4v-4h-4")
  val Compress = Glyph("M4 4l5 5 M9 5v4h-4 M20 20l-5 -5 M15 19v-4h4")
  val PullRequest =
    Glyph("M4 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M4 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M16 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M6 8v8 M11 6h5a2 2 0 0 1 2 2v8 M14 9l-3 -3l3 -3")
  val Usage =
    Glyph("M3 13a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v6a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z M15 9a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v10a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z M9 5a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v14a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z")
  val Link = Glyph("M9 15l6 -6 M11 6l.46 -.54a5 5 0 0 1 7.07 7.07l-.53 .47 M13 18l-.4 .53a5 5 0 0 1 -7.07 -7.07l.47 -.46")
  val Mail = Glyph("M3 7a2 2 0 0 1 2 -2h14a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-10z M3 7l9 6l9 -6")
  val Trash = Glyph("M4 7l16 0 M10 11l0 6 M14 11l0 6 M5 7l1 12a2 2 0 0 0 2 2h8a2 2 0 0 0 2 -2l1 -12 M9 7v-3a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v3")
  val Grip = Glyph("M9 5m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M9 12m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M9 19m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M15 5m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M15 12m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M15 19m-1 0a1 1 0 1 0 2 0a1 1 0 1 0 -2 0")
  val Queue = Glyph("M11 6h9 M11 12h9 M12 18h8 M4 16a2 2 0 1 1 4 0c0 .59 -.5 1 -1 1.5l-3 2.5h4 M6 10v-6l-2 2")
}

private val strokes = android.util.SparseArray<Stroke>()

private fun glyphStroke(width: Float): Stroke {
  val key = width.toBits()
  return strokes[key] ?: Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round).also { strokes.put(key, it) }
}

@Composable
@NonRestartableComposable
fun Icon(glyph: Glyph, tint: Color, size: Dp, modifier: Modifier = Modifier, strokeWidth: Float = 2f) {
  val style = if (glyph.filled) Fill else glyphStroke(strokeWidth)
  Spacer(modifier.size(size).drawBehind { drawGlyph(glyph, tint, this.size.width, style) })
}

fun DrawScope.drawGlyph(glyph: Glyph, tint: Color, width: Float, strokeWidth: Float = 2f) {
  drawGlyph(glyph, tint, width, if (glyph.filled) Fill else glyphStroke(strokeWidth))
}

private fun DrawScope.drawGlyph(glyph: Glyph, tint: Color, width: Float, style: androidx.compose.ui.graphics.drawscope.DrawStyle) {
  val factor = width / 24f
  scale(factor, factor, pivot = Offset.Zero) {
    drawPath(glyph.path, tint, style = style)
  }
}

internal fun parseSvgPath(d: String): Path {
  val path = Path()
  val len = d.length
  var pos = 0
  var cx = 0f
  var cy = 0f
  var sx = 0f
  var sy = 0f
  var cmd = '\u0000'

  fun skipSep() {
    while (pos < len) {
      val c = d[pos]
      if (c == ' ' || c == ',' || c == '\t' || c == '\n' || c == '\r') pos++ else break
    }
  }

  fun nextFloat(): Float {
    skipSep()
    var neg = false
    if (pos < len) {
      when (d[pos]) {
        '-' -> {
          neg = true
          pos++
        }
        '+' -> pos++
      }
    }
    val start = pos
    var value = 0.0
    while (pos < len) {
      val c = d[pos]
      if (c in '0'..'9') {
        value = value * 10.0 + (c - '0')
        pos++
      } else break
    }
    if (pos < len && d[pos] == '.') {
      pos++
      var scale = 0.1
      while (pos < len) {
        val c = d[pos]
        if (c in '0'..'9') {
          value += (c - '0') * scale
          scale *= 0.1
          pos++
        } else break
      }
    }
    require(pos > start && (d[start] != '.' || pos > start + 1)) { "Expected SVG coordinate at $start" }
    return (if (neg) -value else value).toFloat()
  }

  fun nextFlag(): Boolean {
    skipSep()
    require(pos < len && (d[pos] == '0' || d[pos] == '1')) { "Expected SVG flag at $pos" }
    return d[pos++] == '1'
  }

  while (true) {
    skipSep()
    if (pos >= len) break
    val start = pos
    val peek = d[pos]
    if (peek in 'A'..'Z' || peek in 'a'..'z') {
      cmd = peek
      pos++
    }
    when (cmd) {
      'Z', 'z' -> {
        path.close()
        cmd = '\u0000'
        cx = sx
        cy = sy
      }
      'M' -> {
        cx = nextFloat()
        cy = nextFloat()
        sx = cx
        sy = cy
        path.moveTo(cx, cy)
        cmd = 'L'
      }
      'm' -> {
        cx += nextFloat()
        cy += nextFloat()
        sx = cx
        sy = cy
        path.moveTo(cx, cy)
        cmd = 'l'
      }
      'L' -> {
        cx = nextFloat()
        cy = nextFloat()
        path.lineTo(cx, cy)
      }
      'l' -> {
        cx += nextFloat()
        cy += nextFloat()
        path.lineTo(cx, cy)
      }
      'H' -> {
        cx = nextFloat()
        path.lineTo(cx, cy)
      }
      'h' -> {
        cx += nextFloat()
        path.lineTo(cx, cy)
      }
      'V' -> {
        cy = nextFloat()
        path.lineTo(cx, cy)
      }
      'v' -> {
        cy += nextFloat()
        path.lineTo(cx, cy)
      }
      'C' -> {
        val x1 = nextFloat()
        val y1 = nextFloat()
        val x2 = nextFloat()
        val y2 = nextFloat()
        cx = nextFloat()
        cy = nextFloat()
        path.cubicTo(x1, y1, x2, y2, cx, cy)
      }
      'c' -> {
        val x1 = cx + nextFloat()
        val y1 = cy + nextFloat()
        val x2 = cx + nextFloat()
        val y2 = cy + nextFloat()
        cx += nextFloat()
        cy += nextFloat()
        path.cubicTo(x1, y1, x2, y2, cx, cy)
      }
      'q' -> {
        val x1 = cx + nextFloat()
        val y1 = cy + nextFloat()
        cx += nextFloat()
        cy += nextFloat()
        path.quadraticTo(x1, y1, cx, cy)
      }
      'A', 'a' -> {
        val rx = nextFloat()
        val ry = nextFloat()
        val rot = nextFloat()
        val largeArc = nextFlag()
        val sweep = nextFlag()
        var tx = nextFloat()
        var ty = nextFloat()
        if (cmd == 'a') {
          tx += cx
          ty += cy
        }
        drawSvgArc(path, cx.toDouble(), cy.toDouble(), tx.toDouble(), ty.toDouble(), rx.toDouble(), ry.toDouble(), rot.toDouble(), largeArc, sweep)
        cx = tx
        cy = ty
      }
      else -> throw IllegalArgumentException("Unsupported SVG command '$peek' at $start")
    }
  }
  return path
}

private fun drawSvgArc(
  path: Path,
  x0: Double,
  y0: Double,
  x1: Double,
  y1: Double,
  rawRx: Double,
  rawRy: Double,
  thetaDeg: Double,
  isMoreThanHalf: Boolean,
  isPositiveArc: Boolean,
) {
  if (rawRx == 0.0 || rawRy == 0.0 || (x0 == x1 && y0 == y1)) {
    path.lineTo(x1.toFloat(), y1.toFloat())
    return
  }
  val rx = abs(rawRx)
  val ry = abs(rawRy)
  val thetaD = thetaDeg * (PI / 180.0)
  val cosTheta = cos(thetaD)
  val sinTheta = sin(thetaD)
  val x0p = (x0 * cosTheta + y0 * sinTheta) / rx
  val y0p = (-x0 * sinTheta + y0 * cosTheta) / ry
  val x1p = (x1 * cosTheta + y1 * sinTheta) / rx
  val y1p = (-x1 * sinTheta + y1 * cosTheta) / ry
  val dx = x0p - x1p
  val dy = y0p - y1p
  val xm = (x0p + x1p) * 0.5
  val ym = (y0p + y1p) * 0.5
  val dsq = dx * dx + dy * dy
  if (dsq == 0.0) return
  val disc = 1.0 / dsq - 0.25
  if (disc < 0.0) {
    val adjust = sqrt(dsq) / 1.99999
    drawSvgArc(path, x0, y0, x1, y1, rx * adjust, ry * adjust, thetaDeg, isMoreThanHalf, isPositiveArc)
    return
  }
  val s = sqrt(disc)
  val sdx = s * dx
  val sdy = s * dy
  var cx: Double
  var cy: Double
  if (isMoreThanHalf == isPositiveArc) {
    cx = xm - sdy
    cy = ym + sdx
  } else {
    cx = xm + sdy
    cy = ym - sdx
  }
  val eta0 = atan2(y0p - cy, x0p - cx)
  val eta1 = atan2(y1p - cy, x1p - cx)
  var sweep = eta1 - eta0
  if (isPositiveArc != (sweep >= 0.0)) {
    if (sweep > 0.0) sweep -= 2.0 * PI else sweep += 2.0 * PI
  }
  cx *= rx
  cy *= ry
  val tcx = cx
  cx = cx * cosTheta - cy * sinTheta
  cy = tcx * sinTheta + cy * cosTheta

  val numSegments = maxOf(1, ceil(abs(sweep * 4.0 / PI)).toInt())
  var etaCur = eta0
  var e1x = -rx * cosTheta * sin(etaCur) - ry * sinTheta * cos(etaCur)
  var e1y = -rx * sinTheta * sin(etaCur) + ry * cosTheta * cos(etaCur)
  val anglePerSegment = sweep / numSegments
  var ep1x = x0
  var ep1y = y0
  for (i in 0 until numSegments) {
    val eta2 = etaCur + anglePerSegment
    val sinEta2 = sin(eta2)
    val cosEta2 = cos(eta2)
    val ep2x = cx + rx * cosTheta * cosEta2 - ry * sinTheta * sinEta2
    val ep2y = cy + rx * sinTheta * cosEta2 + ry * cosTheta * sinEta2
    val e2x = -rx * cosTheta * sinEta2 - ry * sinTheta * cosEta2
    val e2y = -rx * sinTheta * sinEta2 + ry * cosTheta * cosEta2
    val tanDiff2 = tan((eta2 - etaCur) * 0.5)
    val alpha = sin(eta2 - etaCur) * (sqrt(4.0 + 3.0 * tanDiff2 * tanDiff2) - 1.0) / 3.0
    val q1x = ep1x + alpha * e1x
    val q1y = ep1y + alpha * e1y
    val q2x = ep2x - alpha * e2x
    val q2y = ep2y - alpha * e2y
    path.cubicTo(q1x.toFloat(), q1y.toFloat(), q2x.toFloat(), q2y.toFloat(), ep2x.toFloat(), ep2y.toFloat())
    etaCur = eta2
    ep1x = ep2x
    ep1y = ep2y
    e1x = e2x
    e1y = e2y
  }
}
