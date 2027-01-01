package dev.deepu.fast.app.glass

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun Modifier.scrollEdgeMask(
  topFadeStart: Dp,
  topFadeEnd: Dp,
  bottomFadeStart: Dp = Dp.Infinity,
  bottomFadeEnd: Dp = Dp.Infinity,
): Modifier {
  if (!LocalGlass.current.tier.capturesBackdrop) {
    return drawWithCache {
      val top = (topFadeEnd - 6.dp).toPx()
      val bottom = minOf(size.height, bottomFadeEnd.toPx())
      onDrawWithContent { clipRect(top = top, bottom = bottom) { this@onDrawWithContent.drawContent() } }
    }
  }
  return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
    val top = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), topFadeStart.toPx(), topFadeEnd.toPx())
    val bottom = if (bottomFadeStart < bottomFadeEnd && bottomFadeStart.toPx() < size.height) {
      Brush.verticalGradient(listOf(Color.Black, Color.Transparent), bottomFadeStart.toPx(), bottomFadeEnd.toPx())
    } else null
    onDrawWithContent {
      drawContent()
      drawRect(top, blendMode = BlendMode.DstIn)
      if (bottom != null) drawRect(bottom, blendMode = BlendMode.DstIn)
    }
  }
}

@Composable
fun HeaderGuard(
  canvas: Color,
  headerBottom: Dp,
  thread: Boolean,
  expanded: Boolean = false,
  usage: Boolean = false,
) {
  if (thread && expanded) return
  Spacer(Modifier.fillMaxWidth().height(headerBottom + 10.dp).drawWithCache {
    val vertical = Brush.verticalGradient((if (usage) 0.80f else 0.86f) to canvas, 1f to canvas.copy(alpha = 0f))
    val across = if (thread) {
      Brush.horizontalGradient(0.07f to Color.Transparent, 0.14f to Color.Black, 0.86f to Color.Black, 0.93f to Color.Transparent)
    } else {
      Brush.horizontalGradient(0.72f to Color.Black, 0.92f to Color.Transparent)
    }
    val guard = Brush.composite(vertical, across, BlendMode.DstIn)
    onDrawBehind { drawRect(guard) }
  })
}
