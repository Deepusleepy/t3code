package dev.deepu.fast.app.thread

import dev.deepu.fast.app.picker.PickerOverlay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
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
  val picker = remember { PickerLayer() }
  val dock = remember { mutableIntStateOf(0) }
  var headerHeight by remember { mutableIntStateOf(0) }
  val topInset = with(LocalDensity.current) { headerHeight.toDp() + 16.dp }
  val colors = Fast.colors
  CompositionLocalProvider(LocalGlassBackdrop provides backdrop, LocalPickerLayer provides picker) {
    Box(Modifier.fillMaxSize().background(colors.screen).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
      Layout(modifier = Modifier.fillMaxSize(), content = {
        Column(Modifier.onSizeChanged { headerHeight = it.height }, content = top)
        Box(Modifier.onSizeChanged { dock.intValue = it.height }, content = bottom)
        CompositionLocalProvider(LocalDockHeight provides dock) {
          Box(Modifier.fillMaxSize()) { content(topInset, 8.dp) }
        }
        Box(Modifier.fillMaxSize()) { overlays(12.dp) }
        Spacer(Modifier.fillMaxSize().graphicsLayer { alpha = detailsProgress() }
          .background(colors.scrim.copy(alpha = if (colors.isDark) .38f else .20f)))
        reader()
      }) { children, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val header = children[0].measure(loose)
        val dockSpace = if (constraints.maxHeight > constraints.maxWidth) loose.copy(maxHeight = constraints.maxHeight - header.height) else loose
        val controls = children[1].measure(dockSpace)
        val available = constraints.maxHeight - controls.height
        val feed = children[2].measure(constraints)
        val floating = children[3].measure(loose.copy(maxHeight = available))
        val shade = children[4].measure(constraints)
        val reading = children.getOrNull(5)?.measure(loose.copy(maxHeight = available))
        layout(constraints.maxWidth, constraints.maxHeight) {
          feed.place(0, 0)
          floating.place(0, 0)
          controls.place(0, available)
          shade.place(0, 0)
          (reading ?: header).place(0, 0)
        }
      }
      dialogs()
      PickerOverlay(picker)
    }
  }
}

private val noDock = mutableIntStateOf(0)
internal val LocalDockHeight = staticCompositionLocalOf<IntState> { noDock }

@Composable
internal fun Modifier.threadScrollFade(top: Dp, bottom: Dp): Modifier {
  val canvas = Fast.colors.screen
  val dock = LocalDockHeight.current
  return drawWithCache {
    val clear = canvas.copy(alpha = 0f)
    val upper = Brush.verticalGradient(listOf(canvas, clear), top.toPx(), (top + 12.dp).toPx())
    val end = (size.height - dock.intValue - bottom.toPx()).coerceAtLeast(0f)
    val lower = Brush.verticalGradient(listOf(clear, canvas), end - 16.dp.toPx(), end)
    onDrawWithContent {
      clipRect(bottom = end) {
        this@onDrawWithContent.drawContent()
        drawRect(upper)
        drawRect(lower)
      }
    }
  }
}
