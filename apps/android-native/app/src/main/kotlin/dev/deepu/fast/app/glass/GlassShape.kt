package dev.deepu.fast.app.glass

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal data class PanelShape(val radius: Dp, val sheet: Boolean = false) : Shape {
  val ambientShape = if (sheet) RoundedCornerShape(topStart = radius, topEnd = radius) else RoundedCornerShape(radius)

  override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
    val r = with(density) { radius.toPx().coerceIn(0f, size.minDimension / 2f) }
    val w = size.width
    val h = size.height
    val inset = r * 0.283f
    return Outline.Generic(Path().apply {
      moveTo(r, 0f)
      lineTo(w - r, 0f)
      cubicTo(w - inset, 0f, w, inset, w, r)
      if (sheet) {
        lineTo(w, h)
        lineTo(0f, h)
      } else {
        lineTo(w, h - r)
        cubicTo(w, h - inset, w - inset, h, w - r, h)
        lineTo(r, h)
        cubicTo(inset, h, 0f, h - inset, 0f, h - r)
      }
      lineTo(0f, r)
      cubicTo(0f, inset, inset, 0f, r, 0f)
      close()
    })
  }
}

internal fun Modifier.glassShadow(shape: Shape, style: GlassStyle, dark: Boolean): Modifier {
  fun Modifier.drop(y: Int, blur: Int, color: Long, outline: Shape = shape) =
    dropShadow(outline, Shadow(radius = blur.dp, color = Color(color), offset = DpOffset(0.dp, y.dp)))
  return when {
    shape is PanelShape && dark -> drop(2, 5, 0x44000000).drop(12, 32, 0x66000000, shape.ambientShape)
    shape is PanelShape -> drop(1, 4, 0x20222942).drop(10, 32, 0x30202747, shape.ambientShape)
    style == GlassStyle.Thumb -> drop(2, 4, if (dark) 0x66000000 else 0x38202945)
    dark -> drop(2, 8, 0x22000000)
    else -> drop(2, 8, 0x161E2539)
  }
}
