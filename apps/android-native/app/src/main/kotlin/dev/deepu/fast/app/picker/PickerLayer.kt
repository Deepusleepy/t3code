package dev.deepu.fast.app.picker

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.theme.Fast

internal class PickerLayer {
  var composerHeight by mutableIntStateOf(0)
  var overlay by mutableStateOf<(@Composable () -> Unit)?>(null)
}

internal val LocalPickerLayer = staticCompositionLocalOf<PickerLayer?> { null }

@Composable
internal fun PickerWindow(closing: Boolean, close: () -> Unit, finish: () -> Unit, content: @Composable () -> Unit) {
  val layer = LocalPickerLayer.current
  var closed by remember { mutableStateOf(false) }
  if (closed) return
  val progress = remember { Animatable(0f) }
  val done by rememberUpdatedState(finish)
  LaunchedEffect(closing) {
    progress.animateTo(if (closing) 0f else 1f,
      FastMotion.spec(if (closing) FastMotion.CONTROL else FastMotion.LIST, exiting = closing))
    if (closing) {
      closed = true
      done()
    }
  }
  val draw by rememberUpdatedState<@Composable () -> Unit> {
    BackHandler { if (!closing) close() }
    val bottom = with(LocalDensity.current) { layer?.composerHeight?.toDp() ?: 12.dp }
    Box(Modifier.fillMaxSize().semantics { dialog() }, contentAlignment = Alignment.BottomCenter) {
      Spacer(Modifier.fillMaxSize().clickable(null, null, enabled = !closing, onClick = close)
        .padding(bottom = if (layer == null) 0.dp else bottom + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
        .graphicsLayer { alpha = progress.value }
        .background(Fast.colors.scrim.copy(alpha = if (Fast.colors.isDark) .28f else .15f)))
      Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).height(44.dp)
        .semantics { contentDescription = PickerWords.CLOSE }
        .clickable(null, null, enabled = !closing, onClick = close))
      Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))
        .padding(horizontal = G.pickerInset).padding(top = 8.dp, bottom = bottom)
        .widthIn(max = 500.dp).fillMaxWidth().graphicsLayer {
          alpha = progress.value
          translationY = (1f - progress.value) * 18.dp.toPx()
        }) { content() }
    }
  }
  if (layer != null) {
    DisposableEffect(layer) {
      layer.overlay = { draw() }
      onDispose { layer.overlay = null }
    }
  } else {
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
      val window = (LocalView.current.parent as DialogWindowProvider).window
      SideEffect { window.setDimAmount(0f) }
      CompositionLocalProvider(LocalGlassBackdrop provides null) { draw() }
    }
  }
}
