package dev.deepu.fast.app.thread

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast

private class Backdrop(val layer: GraphicsLayer) {
  var origin by mutableStateOf(Offset.Zero)
}

private val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

@Composable
internal fun ThreadChrome(
  top: @Composable ColumnScope.() -> Unit,
  bottom: @Composable BoxScope.() -> Unit,
  content: @Composable BoxScope.(Dp, Dp) -> Unit,
  reader: @Composable () -> Unit = {},
  overlays: @Composable BoxScope.() -> Unit,
) {
  val backdrop = if (Build.VERSION.SDK_INT >= 31 && LocalView.current.isHardwareAccelerated) {
    val layer = rememberGraphicsLayer()
    remember(layer) { Backdrop(layer) }
  } else null
  val headerContent: @Composable () -> Unit = remember(top) { { Column(content = top) } }
  val dockContent: @Composable () -> Unit = remember(bottom) { { Box(content = bottom) } }
  CompositionLocalProvider(LocalBackdrop provides backdrop) {
    Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
      SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val loose = constraints.copy(minHeight = 0)
        val header = subcompose("header", headerContent).single().measure(loose)
        val dockSpace = if (constraints.maxHeight > constraints.maxWidth) loose.copy(maxHeight = constraints.maxHeight - header.height) else loose
        val dock = subcompose("dock", dockContent).single().measure(dockSpace)
        val feed = subcompose("feed") {
          val capture = if (backdrop == null) Modifier else Modifier
            .onGloballyPositioned { backdrop.origin = it.positionInRoot() }
            .drawWithContent {
              backdrop.layer.record { this@drawWithContent.drawContent() }
              drawLayer(backdrop.layer)
            }
          Box(capture) { content(header.height.toDp(), dock.height.toDp()) }
        }.single().measure(constraints)
        val reading = subcompose("reader", reader).singleOrNull()?.measure(loose.copy(maxHeight = constraints.maxHeight - dock.height))
        layout(constraints.maxWidth, constraints.maxHeight) {
          feed.place(0, 0)
          (reading ?: header).place(0, 0, 1f)
          dock.place(0, constraints.maxHeight - dock.height, 1f)
        }
      }
      overlays()
    }
  }
}

internal fun Modifier.chrome(shape: Shape, blur: Dp = 6.dp): Modifier = composed {
  val colors = Fast.colors
  val backdrop = LocalBackdrop.current
  val tint = colors.composerSurface
  val rim = remember(colors) {
    Brush.verticalGradient(listOf(Color.White.copy(alpha = if (colors.isDark) .32f else .9f), colors.borderSubtle, colors.border))
  }
  val surface = clip(shape).border(1.dp, rim, shape)
  if (backdrop == null) return@composed surface.background(tint)
  val sample = rememberGraphicsLayer()
  var origin by remember { mutableStateOf(Offset.Zero) }
  surface.onGloballyPositioned { origin = it.positionInRoot() }.drawWithContent {
    if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
      drawRect(tint)
      drawContent()
      return@drawWithContent
    }
    drawRect(colors.screen)
    val pad = blur.roundToPx() * 2
    val shift = backdrop.origin - origin
    sample.record(size = IntSize(size.width.toInt() + 2 * pad, size.height.toInt() + 2 * pad)) {
      translate(shift.x + pad, shift.y + pad) { drawLayer(backdrop.layer) }
    }
    if (sample.renderEffect == null) sample.renderEffect = BlurEffect(blur.toPx(), blur.toPx(), TileMode.Clamp)
    translate(-pad.toFloat(), -pad.toFloat()) { drawLayer(sample) }
    drawRect(tint.copy(alpha = if (blur >= 10.dp) .74f else .58f))
    drawContent()
  }
}
