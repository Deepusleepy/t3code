package dev.deepu.fast.app.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.glass.Backdrop
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.glass.rememberGlassBackdrop
import dev.deepu.fast.app.theme.Fast
import kotlin.math.roundToInt

@Composable
internal fun EffortSlider(step: Int, last: Int, select: (Int) -> Unit, modifier: Modifier) {
  val colors = Fast.colors
  val track = rememberGlassBackdrop()
  val onSelect = rememberUpdatedState(select)
  val width = 32.dp
  BoxWithConstraints(
    modifier.pointerInput(last) {
      awaitEachGesture {
        var change = awaitFirstDown()
        val inset = width.toPx() / 2
        val travel = (size.width - 2 * inset).coerceAtLeast(1f)
        while (change.pressed) {
          onSelect.value((last * (change.position.x - inset) / travel).roundToInt().coerceIn(0, last))
          change.consume()
          change = awaitPointerEvent().changes.first()
        }
      }
    },
    contentAlignment = AbsoluteAlignment.CenterLeft,
  ) {
    Backdrop(track, background = Color.Transparent) {
      Canvas(Modifier.fillMaxSize()) {
        val half = width.toPx() / 2
        val interval = (size.width - 2 * half) / last
        fun stop(index: Int) = Offset(half + interval * index, center.y)
        drawLine(colors.foreground.copy(alpha = 0.22f), stop(0), stop(last), 4.dp.toPx(), StrokeCap.Round)
        drawLine(colors.foreground, stop(0), stop(step), 4.dp.toPx(), StrokeCap.Round)
        repeat(last + 1) {
          val dot = if (it <= step) colors.screen else colors.foreground
          drawCircle(dot.copy(alpha = 0.54f), 1.4.dp.toPx(), stop(it))
        }
      }
    }
    CompositionLocalProvider(LocalGlassBackdrop provides track) {
      Spacer(
        Modifier.absoluteOffset(x = (maxWidth - width) * step / last)
          .size(width, 24.dp).glassSurface(GlassStyle.Thumb, 12.dp, Color.White),
      )
    }
  }
}
