package dev.deepu.fast.app.thread

import dev.deepu.fast.app.picker.PickerOverlay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.glass.LocalGlass
import androidx.compose.ui.unit.Dp
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.rememberGlassBackdrop
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.picker.PickerLayer
import dev.deepu.fast.app.picker.LocalPickerLayer

@Composable
internal fun ThreadChrome(
  top: @Composable ColumnScope.() -> Unit,
  bottom: @Composable BoxScope.() -> Unit,
  content: @Composable BoxScope.(Dp, Dp) -> Unit,
  detailsProgress: () -> Float = { 0f },
  reader: @Composable () -> Unit = {},
  overlays: @Composable BoxScope.(Dp) -> Unit = {},
  dialogs: @Composable BoxScope.() -> Unit = {},
) {
  dev.deepu.fast.app.ui.countComposition("ThreadChrome")
  val backdrop = rememberGlassBackdrop()
  val headerContent: @Composable () -> Unit = remember(top) { { Column(content = top) } }
  val dockContent: @Composable () -> Unit = remember(bottom) { { Box(content = bottom) } }
  val picker = remember { PickerLayer() }
  CompositionLocalProvider(LocalGlassBackdrop provides backdrop, LocalPickerLayer provides picker) {
    Box(Modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
      SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val loose = constraints.copy(minHeight = 0)
        val header = subcompose("header", headerContent).single().measure(loose)
        val dockSpace = if (constraints.maxHeight > constraints.maxWidth) loose.copy(maxHeight = constraints.maxHeight - header.height) else loose
        val dock = subcompose("dock", dockContent).single().measure(dockSpace)
        val feed = subcompose("feed") {
          val blur = LocalGlass.current.tier.capturesBackdrop
          Box(Modifier.fillMaxSize().graphicsLayer {
            val radius = 5.dp.toPx() * detailsProgress()
            renderEffect = if (blur && radius > 0f) BlurEffect(radius, radius, TileMode.Clamp) else null
          }) {
            content(header.height.toDp(), dock.height.toDp())
            overlays(dock.height.toDp())
          }
        }.single().measure(constraints)
        val shade = subcompose("detailsShade") {
          val colors = Fast.colors
          Spacer(Modifier.fillMaxSize().graphicsLayer { alpha = detailsProgress() }
            .background(colors.scrim.copy(alpha = if (colors.isDark) .38f else .20f)))
        }.single().measure(constraints)
        val reading = subcompose("reader", reader).singleOrNull()?.measure(loose.copy(maxHeight = constraints.maxHeight - dock.height))
        layout(constraints.maxWidth, constraints.maxHeight) {
          feed.place(0, 0)
          dock.place(0, constraints.maxHeight - dock.height, 1f)
          shade.place(0, 0, 2f)
          (reading ?: header).place(0, 0, 3f)
        }
      }
      dialogs()
      PickerOverlay(picker)
    }
  }
}

@Composable
internal fun Modifier.threadScrollFade(top: Dp, bottom: Dp): Modifier {
  val canvas = Fast.colors.screen
  return drawWithCache {
    val clear = canvas.copy(alpha = 0f)
    val upper = Brush.verticalGradient(listOf(canvas, clear), (top - 12.dp).toPx(), (top + 6.dp).toPx())
    val end = size.height - bottom.toPx()
    val lower = Brush.verticalGradient(listOf(clear, canvas), end - 8.dp.toPx(), end)
    onDrawWithContent {
      drawContent()
      drawRect(upper)
      drawRect(lower)
    }
  }
}
