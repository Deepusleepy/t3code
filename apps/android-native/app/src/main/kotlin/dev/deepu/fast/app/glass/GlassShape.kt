package dev.deepu.fast.app.glass

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.roundToInt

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

private data class ShadowKey(
  val squircle: Boolean,
  val sheet: Boolean,
  val tileW: Int,
  val tileH: Int,
  val radiusPx: Int,
  val blurPx: Int,
)

private object ShadowBitmaps {
  val cache = object : LruCache<ShadowKey, Bitmap>(4 * 1024 * 1024) {
    override fun sizeOf(key: ShadowKey, value: Bitmap) = value.allocationByteCount.coerceAtLeast(1)
  }

  fun getOrCreate(key: ShadowKey, pad: Int): Bitmap {
    synchronized(cache) {
      cache.get(key)?.let { return it }
    }
    val bmpW = (key.tileW + 2 * pad).coerceAtLeast(1)
    val bmpH = (key.tileH + 2 * pad).coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ALPHA_8)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = android.graphics.Color.BLACK
      if (key.blurPx > 0) maskFilter = BlurMaskFilter(key.blurPx.toFloat(), BlurMaskFilter.Blur.NORMAL)
    }
    val w = key.tileW.toFloat()
    val h = key.tileH.toFloat()
    val r = key.radiusPx.toFloat().coerceIn(0f, minOf(w, h) / 2f)
    val ox = pad.toFloat()
    val oy = pad.toFloat()
    if (key.squircle) {
      val path = AndroidPath()
      val inset = r * 0.283f
      path.moveTo(ox + r, oy)
      path.lineTo(ox + w - r, oy)
      path.cubicTo(ox + w - inset, oy, ox + w, oy + inset, ox + w, oy + r)
      if (key.sheet) {
        path.lineTo(ox + w, oy + h)
        path.lineTo(ox, oy + h)
      } else {
        path.lineTo(ox + w, oy + h - r)
        path.cubicTo(ox + w, oy + h - inset, ox + w - inset, oy + h, ox + w - r, oy + h)
        path.lineTo(ox + r, oy + h)
        path.cubicTo(ox + inset, oy + h, ox, oy + h - inset, ox, oy + h - r)
      }
      path.lineTo(ox, oy + r)
      path.cubicTo(ox, oy + inset, ox + inset, oy, ox + r, oy)
      path.close()
      canvas.drawPath(path, paint)
    } else if (key.sheet) {
      val path = AndroidPath()
      path.addRoundRect(RectF(ox, oy, ox + w, oy + h), floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), AndroidPath.Direction.CW)
      canvas.drawPath(path, paint)
    } else {
      canvas.drawRoundRect(ox, oy, ox + w, oy + h, r, r, paint)
    }
    bitmap.prepareToDraw()
    synchronized(cache) {
      cache.put(key, bitmap)
    }
    return bitmap
  }
}

private data class GlassShadowElement(
  val style: GlassStyle,
  val radius: Dp,
  val sheet: Boolean,
  val dark: Boolean,
) : ModifierNodeElement<GlassShadowNode>() {
  override fun create() = GlassShadowNode(style, radius, sheet, dark)
  override fun update(node: GlassShadowNode) = node.update(style, radius, sheet, dark)
}

private class GlassShadowNode(
  private var style: GlassStyle,
  private var radius: Dp,
  private var sheet: Boolean,
  private var dark: Boolean,
) : Modifier.Node(), DrawModifierNode {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val src = Rect()
  private val dst = RectF()
  private val sx = IntArray(4)
  private val dx = FloatArray(4)
  private val sy = IntArray(4)
  private val dy = FloatArray(4)

  fun update(style: GlassStyle, radius: Dp, sheet: Boolean, dark: Boolean) {
    if (this.style != style || this.radius != radius || this.sheet != sheet || this.dark != dark) {
      this.style = style
      this.radius = radius
      this.sheet = sheet
      this.dark = dark
      invalidateDraw()
    }
  }

  override fun ContentDrawScope.draw() {
    val w = size.width
    val h = size.height
    if (w >= 1f && h >= 1f) {
      val rPx = radius.toPx().coerceIn(0f, minOf(w, h) / 2f)
      val native = drawContext.canvas.nativeCanvas
      when {
        style.panel && dark -> {
          drawShadowLayer(native, w, h, rPx, 2.dp.toPx(), 5.dp.toPx(), 0x44000000, squircle = true)
          drawShadowLayer(native, w, h, rPx, 12.dp.toPx(), 32.dp.toPx(), 0x66000000, squircle = false)
        }
        style.panel -> {
          drawShadowLayer(native, w, h, rPx, 1.dp.toPx(), 4.dp.toPx(), 0x20222942, squircle = true)
          drawShadowLayer(native, w, h, rPx, 10.dp.toPx(), 32.dp.toPx(), 0x30202747, squircle = false)
        }
        style == GlassStyle.Thumb ->
          drawShadowLayer(native, w, h, rPx, 2.dp.toPx(), 4.dp.toPx(), if (dark) 0x66000000 else 0x38202945, squircle = false)
        dark ->
          drawShadowLayer(native, w, h, rPx, 2.dp.toPx(), 8.dp.toPx(), 0x22000000, squircle = false)
        else ->
          drawShadowLayer(native, w, h, rPx, 2.dp.toPx(), 8.dp.toPx(), 0x161E2539, squircle = false)
      }
    }
    drawContent()
  }

  private fun drawShadowLayer(
    canvas: Canvas,
    w: Float,
    h: Float,
    rPx: Float,
    offsetY: Float,
    blurPx: Float,
    argb: Long,
    squircle: Boolean,
  ) {
    val blurInt = blurPx.roundToInt().coerceAtLeast(1)
    val pad = ceil(blurPx).toInt().coerceAtLeast(1)
    val sigma = blurPx * 0.57735f + 0.5f
    val support = ceil(3f * sigma).toInt()
    val rInt = rPx.roundToInt()
    val cornerX = ceil(rPx).toInt() + support
    val topCorner = ceil(rPx).toInt() + support
    val bottomCorner = if (sheet) support else topCorner
    val stretchX = w >= (2 * cornerX + 2).toFloat()
    val stretchY = h >= (topCorner + bottomCorner + 2).toFloat()
    val tileW = if (stretchX) 2 * cornerX + 2 else ceil(w).toInt().coerceAtLeast(1)
    val tileH = if (stretchY) topCorner + bottomCorner + 2 else ceil(h).toInt().coerceAtLeast(1)
    val bmp = ShadowBitmaps.getOrCreate(ShadowKey(squircle, sheet, tileW, tileH, rInt, blurInt), pad)
    paint.color = Color(argb).toArgb()
    val bmpW = bmp.width
    val bmpH = bmp.height
    val dstL = -pad.toFloat()
    val dstT = offsetY - pad.toFloat()
    val dstR = w + pad.toFloat()
    val dstB = h + offsetY + pad.toFloat()

    if (!stretchX && !stretchY) {
      src.set(0, 0, bmpW, bmpH)
      dst.set(dstL, dstT, dstR, dstB)
      canvas.drawBitmap(bmp, src, dst, paint)
      return
    }

    val cutX = pad + cornerX
    val cutTop = pad + topCorner
    val cutBottom = pad + bottomCorner
    val cols = if (stretchX) {
      sx[0] = 0; sx[1] = cutX; sx[2] = bmpW - cutX; sx[3] = bmpW
      dx[0] = dstL; dx[1] = dstL + cutX; dx[2] = dstR - cutX; dx[3] = dstR
      3
    } else {
      sx[0] = 0; sx[1] = bmpW
      dx[0] = dstL; dx[1] = dstR
      1
    }
    val rows = if (stretchY) {
      sy[0] = 0; sy[1] = cutTop; sy[2] = bmpH - cutBottom; sy[3] = bmpH
      dy[0] = dstT; dy[1] = dstT + cutTop; dy[2] = dstB - cutBottom; dy[3] = dstB
      3
    } else {
      sy[0] = 0; sy[1] = bmpH
      dy[0] = dstT; dy[1] = dstB
      1
    }
    val skipCenter = stretchX && stretchY && (dstT + cutTop) >= 0f && (dstB - cutBottom) <= h
    for (row in 0 until rows) {
      if (dy[row + 1] <= dy[row]) continue
      for (col in 0 until cols) {
        if (dx[col + 1] <= dx[col]) continue
        if (skipCenter && row == 1 && col == 1) continue
        src.set(sx[col], sy[row], sx[col + 1], sy[row + 1])
        dst.set(dx[col], dy[row], dx[col + 1], dy[row + 1])
        canvas.drawBitmap(bmp, src, dst, paint)
      }
    }
  }
}

internal fun Modifier.glassShadow(style: GlassStyle, radius: Dp, sheet: Boolean, dark: Boolean): Modifier =
  then(GlassShadowElement(style, radius, sheet, dark))

internal fun Modifier.glassShadow(shape: Shape, style: GlassStyle, dark: Boolean): Modifier =
  glassShadow(style, if (shape is PanelShape) shape.radius else 22.dp, shape is PanelShape && shape.sheet, dark)
