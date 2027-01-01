package dev.deepu.fast.app.thread

import dev.deepu.fast.app.picker.PickerOverlay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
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
  reader: @Composable () -> Unit = {},
  overlays: @Composable BoxScope.(Dp) -> Unit = {},
  dialogs: @Composable BoxScope.() -> Unit = {},
) {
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
          Box(Modifier.fillMaxSize()) {
            content(header.height.toDp(), dock.height.toDp())
            overlays(dock.height.toDp())
          }
        }.single().measure(constraints)
        val reading = subcompose("reader", reader).singleOrNull()?.measure(loose.copy(maxHeight = constraints.maxHeight - dock.height))
        layout(constraints.maxWidth, constraints.maxHeight) {
          feed.place(0, 0)
          (reading ?: header).place(0, 0, 1f)
          dock.place(0, constraints.maxHeight - dock.height, 1f)
        }
      }
      dialogs()
      PickerOverlay(picker)
    }
  }
}
