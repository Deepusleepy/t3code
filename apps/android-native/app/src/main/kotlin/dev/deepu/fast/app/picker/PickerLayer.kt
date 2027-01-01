package dev.deepu.fast.app.picker

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import dev.deepu.fast.app.glass.Backdrop
import dev.deepu.fast.app.glass.rememberGlassBackdrop
import dev.deepu.fast.app.ui.FastSheetHost
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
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
internal fun PickerOverlay(layer: PickerLayer) {
  layer.overlay?.invoke()
}

@Composable
internal fun DraftPickerHost(quick: Boolean, content: @Composable () -> Unit) {
  val layer = remember { PickerLayer() }
  val source = rememberGlassBackdrop()
  CompositionLocalProvider(LocalPickerLayer provides layer, LocalGlassBackdrop provides source) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
      val picking = layer.overlay != null
      val underlay = if (picking) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier
      Backdrop(source, modifier = underlay, capture = picking) {
        val sheetLayer = if (quick && !Fast.colors.isDark) Modifier.graphicsLayer {
          compositingStrategy = CompositingStrategy.Offscreen
        } else Modifier
        FastSheetHost(sheetLayer) { content() }
      }
      PickerOverlay(layer)
    }
  }
}

@Composable
internal fun Modifier.pickerShade(bottom: Dp): Modifier {
  val colors = Fast.colors
  val tint = colors.scrim.copy(alpha = if (colors.isDark) .28f else .15f)
  return drawWithCache {
    val edge = size.height - bottom.toPx()
    val fade = Brush.verticalGradient(listOf(tint, tint.copy(alpha = 0f)), edge - 44.dp.toPx(), edge + 12.dp.toPx())
    onDrawBehind { drawRect(fade) }
  }
}

@Composable
internal fun PickerWindow(closing: Boolean, close: () -> Unit, finish: () -> Unit, content: @Composable () -> Unit) {
  val layer = LocalPickerLayer.current
  var closed by remember { mutableStateOf(false) }
  if (closed) return
  val progress = remember { Animatable(0f) }
  val done by rememberUpdatedState(finish)
  LaunchedEffect(closing) {
    progress.animateTo(if (closing) 0f else 1f,
      FastMotion.spec(FastMotion.menu(!closing, if (closing) progress.value else 1f - progress.value), exiting = closing))
    if (closing) {
      closed = true
      done()
    }
  }
  val draw by rememberUpdatedState<@Composable () -> Unit> {
    BackHandler(enabled = !closing, onBack = close)
    val bottom = with(LocalDensity.current) { layer?.composerHeight?.takeIf { it > 0 }?.toDp() ?: if (layer != null) 64.dp else 12.dp }
    Box(Modifier.fillMaxSize().semantics { dialog() }, contentAlignment = Alignment.BottomCenter) {
      Spacer(Modifier.fillMaxSize().clickable(null, null, enabled = !closing, onClick = close)
        .graphicsLayer { alpha = progress.value }
        .pickerShade(if (layer == null) 0.dp else bottom + WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues().calculateBottomPadding()))
      Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).height(44.dp)
        .semantics { contentDescription = PickerWords.CLOSE }
        .clickable(null, null, enabled = !closing, onClick = close))
      val safe = if (layer == null) WindowInsets.safeDrawing else WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical)
      Box(Modifier.windowInsetsPadding(safe.union(WindowInsets.ime))
        .padding(horizontal = G.pickerInset).padding(top = 44.dp, bottom = bottom)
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
    Dialog({ if (!closing) close() }, DialogProperties(dismissOnBackPress = !closing, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
      val window = (LocalView.current.parent as DialogWindowProvider).window
      SideEffect { window.setDimAmount(0f) }
      CompositionLocalProvider(LocalGlassBackdrop provides null) { draw() }
    }
  }
}
