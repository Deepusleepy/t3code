package dev.deepu.fast.app.glass

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast

private fun fade(canvas: Color, start: Float, end: Float) = Brush.verticalGradient(
  0f to canvas, 0.2f to canvas.copy(alpha = 0.88f), 0.4f to canvas.copy(alpha = 0.62f),
  0.6f to canvas.copy(alpha = 0.30f), 0.8f to canvas.copy(alpha = 0.09f), 1f to canvas.copy(alpha = 0f),
  startY = start, endY = end,
)

@Composable
fun Modifier.scrollEdgeMask(
  headerBottom: Dp,
  bottomFadeStartInset: Dp,
  bottomFadeEndInset: Dp,
): Modifier {
  val canvas = Fast.colors.screen
  if (!LocalGlass.current.tier.capturesBackdrop) {
    return drawWithCache {
      val top = headerBottom.toPx()
      val bottom = (size.height - bottomFadeStartInset.toPx()).coerceAtLeast(top)
      onDrawWithContent { clipRect(top = top, bottom = bottom) { this@onDrawWithContent.drawContent() } }
    }
  }
  val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  return drawWithCache {
    val topEnd = (headerBottom + 6.dp).toPx()
    val top = fade(canvas, status.toPx().coerceAtMost(topEnd - 1f), topEnd)
    val start = (size.height - bottomFadeStartInset.toPx()).coerceIn(0f, size.height)
    val end = (size.height - bottomFadeEndInset.toPx()).coerceAtLeast(start + 1f)
    val bottom = fade(canvas, end, start)
    onDrawWithContent {
      clipRect(bottom = end) { this@onDrawWithContent.drawContent() }
      drawRect(top, size = Size(size.width, topEnd))
      drawRect(bottom, topLeft = Offset(0f, start), size = Size(size.width, end - start))
    }
  }
}

@Composable
@NonRestartableComposable
fun HeaderGuard(
  canvas: Color,
  headerBottom: Dp,
  thread: Boolean,
  expanded: Boolean = false,
  usage: Boolean = false,
) {
  if (!LocalGlass.current.tier.capturesBackdrop || (thread && expanded)) return
  Spacer(Modifier.fillMaxWidth().height(headerBottom + 10.dp).drawWithCache {
    val vertical = fade(canvas, (headerBottom - if (usage) 34.dp else 26.dp).toPx(), size.height)
    val across = if (thread) {
      Brush.horizontalGradient(0.07f to Color.Transparent, 0.14f to Color.Black, 0.86f to Color.Black, 0.93f to Color.Transparent)
    } else {
      Brush.horizontalGradient(0.72f to Color.Black, 0.92f to Color.Transparent)
    }
    val guard = Brush.composite(vertical, across, BlendMode.DstIn)
    onDrawBehind { drawRect(guard) }
  })
}
