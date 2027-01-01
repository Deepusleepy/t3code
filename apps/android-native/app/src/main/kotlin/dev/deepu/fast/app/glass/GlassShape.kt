package dev.deepu.fast.app.glass

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.innerShadow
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

internal data class PanelShape(val radius: Dp, val sheet: Boolean = false) : Shape {
  override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
    val r = with(density) { radius.toPx().coerceIn(0f, size.minDimension / 2f) }
    val path = Path()
    fun corner(cx: Float, cy: Float, sx: Int, sy: Int) {
      for (i in 0..24) {
        val angle = (if (sx == sy) i else 24 - i) * PI / 48
        val x = cos(angle).pow(2.0 / 2.639016).toFloat()
        val y = sin(angle).pow(2.0 / 2.639016).toFloat()
        path.lineTo(cx + sx * r * x, cy + sy * r * y)
      }
    }
    path.moveTo(r, 0f)
    corner(size.width - r, r, 1, -1)
    if (sheet) {
      path.lineTo(size.width, size.height)
      path.lineTo(0f, size.height)
    } else {
      corner(size.width - r, size.height - r, 1, 1)
      corner(r, size.height - r, -1, 1)
    }
    corner(r, r, -1, -1)
    path.close()
    return Outline.Generic(path)
  }
}

internal fun Modifier.glassShadow(shape: Shape, panel: Boolean, dark: Boolean): Modifier {
  fun Modifier.drop(y: Int, blur: Int, color: Long) =
    dropShadow(shape, Shadow(radius = blur.dp, color = Color(color), offset = DpOffset(0.dp, y.dp)))
  return when {
    panel && dark -> drop(2, 5, 0x44000000).drop(12, 32, 0x66000000)
    panel -> drop(1, 4, 0x21222942).drop(10, 32, 0x30202747)
    dark -> drop(2, 8, 0x22000000)
    else -> drop(2, 9, 0x1C1E2539).innerShadow(shape, Shadow(radius = 6.dp, color = Color(0x1429395E)))
  }
}
