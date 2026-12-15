package dev.deepu.fast.app.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp

@Immutable
class Glyph(private val pathData: String, val filled: Boolean = false) {
  val path: Path by lazy(LazyThreadSafetyMode.NONE) { PathParser().parsePathString(pathData).toPath() }
}

object Glyphs {
  val ArrowLeft = Glyph("M5 12h14 M5 12l6 6 M5 12l6 -6")
  val ArrowUp = Glyph("M12 5l0 14 M18 11l-6 -6 M6 11l6 -6")
  val ChevronDown = Glyph("M6 9l6 6l6 -6")
  val ChevronRight = Glyph("M9 6l6 6l-6 6")
  val ChevronUp = Glyph("M6 15l6 -6l6 6")
  val Plus = Glyph("M12 5l0 14 M5 12l14 0")
  val Close = Glyph("M18 6l-12 12 M6 6l12 12")
  val Check = Glyph("M5 12l5 5l10 -10")
  val Stop = Glyph("M7 5h10a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2z", filled = true)
  val DotsVertical =
    Glyph(
      "M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M11 19a1 1 0 1 0 2 0a1 1 0 1 0 -2 0 M11 5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0"
    )
  val Folder = Glyph("M5 4h4l3 3h7a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2")
  val Terminal =
    Glyph("M8 9l3 3l-3 3 M13 15l3 0 M3 6a2 2 0 0 1 2 -2h14a2 2 0 0 1 2 2v12a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2z")
  val GitMerge =
    Glyph(
      "M5 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M5 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M15 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M7 8l0 8 M7 8a4 4 0 0 0 4 4h4"
    )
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
  val CheckCircle = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M9 12l2 2l4 -4")
  val Clock = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 0 0 -18 0 M12 7v5l3 3")
  val Pin = Glyph("M15 4.5l-4 4l-4 1.5l-1.5 1.5l7 7l1.5 -1.5l1.5 -4l4 -4 M9 15l-4.5 4.5 M14.5 4l5.5 5.5")
  val WifiOff =
    Glyph(
      "M12 18h.01 M9.17 15.17a4 4 0 0 1 5.66 0 M6.34 12.34a8 8 0 0 1 4.17 -2.2 M3.51 9.51a12 12 0 0 1 3.5 -2.4 M3 3l18 18"
    )
  val Search = Glyph("M3 10a7 7 0 1 0 14 0a7 7 0 1 0 -14 0 M21 21l-6 -6")
  val Eye =
    Glyph(
      "M10 12a2 2 0 1 0 4 0a2 2 0 0 0 -4 0 M21 12c-2.4 4 -5.4 6 -9 6c-3.6 0 -6.6 -2 -9 -6c2.4 -4 5.4 -6 9 -6c3.6 0 6.6 2 9 6"
    )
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
  val ExternalLink = Glyph("M12 6h-6a2 2 0 0 0 -2 2v10a2 2 0 0 0 2 2h10a2 2 0 0 0 2 -2v-6 M11 13l9 -9 M15 4h5v5")
  val Refresh = Glyph("M20 11a8.1 8.1 0 0 0 -15.5 -2m-.5 -4v4h4 M4 13a8.1 8.1 0 0 0 15.5 2m.5 4v-4h-4")
  val Compress = Glyph("M4 4l5 5 M9 5v4h-4 M20 20l-5 -5 M15 19v-4h4")
  val PullRequest =
    Glyph("M4 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M4 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M16 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M6 8v8 M11 6h5a2 2 0 0 1 2 2v8 M14 9l-3 -3l3 -3")
  val Usage =
    Glyph("M3 13a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v6a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z M15 9a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v10a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z M9 5a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v14a1 1 0 0 1 -1 1h-4a1 1 0 0 1 -1 -1z")
  val Link = Glyph("M9 15l6 -6 M11 6l.46 -.54a5 5 0 0 1 7.07 7.07l-.53 .47 M13 18l-.4 .53a5 5 0 0 1 -7.07 -7.07l.47 -.46")
  val Queue = Glyph("M11 6h9 M11 12h9 M12 18h8 M4 16a2 2 0 1 1 4 0c0 .59 -.5 1 -1 1.5l-3 2.5h4 M6 10v-6l-2 2")
}

private val standardStroke = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round)

@Composable
fun Icon(glyph: Glyph, tint: Color, size: Dp, modifier: Modifier = Modifier, strokeWidth: Float = 2f) {
  Spacer(
    modifier.size(size).drawBehind {
      val factor = this.size.width / 24f
      scale(factor, factor, pivot = Offset.Zero) {
        if (glyph.filled) {
          drawPath(glyph.path, tint, style = Fill)
        } else {
          val stroke =
            if (strokeWidth == 2f) standardStroke
            else Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
          drawPath(glyph.path, tint, style = stroke)
        }
      }
    }
  )
}
