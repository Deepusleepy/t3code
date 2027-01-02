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
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.ui.HostedOverlay
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.theme.Fast

internal class PickerLayer {
  var composerTop by mutableIntStateOf(0)
  val foldAttachments get() = overlay != null
  var overlay by mutableStateOf<(@Composable () -> Unit)?>(null)
}

internal val LocalPickerLayer = staticCompositionLocalOf<PickerLayer?> { null }

private val ComposerTop = HorizontalAlignmentLine(::maxOf)

internal fun Modifier.composerAnchor(): Modifier = layout { measurable, constraints ->
  val bar = measurable.measure(constraints)
  layout(bar.width, bar.height, mapOf(ComposerTop to 0)) { bar.place(0, 0) }
}

@Composable
@NonRestartableComposable
internal fun PickerOverlay(layer: PickerLayer, content: @Composable () -> Unit) {
  Layout(content = {
    Box(Modifier.fillMaxSize()) { content() }
    layer.overlay?.let { overlay -> FastSheetHost { overlay() } }
  }) { children, constraints ->
    val page = children.first().measure(constraints)
    val picker = children.getOrNull(1)?.let {
      val top = page[ComposerTop]
      layer.composerTop = if (top == AlignmentLine.Unspecified) page.height else top
      it.measure(constraints)
    }
    layout(page.width, page.height) {
      page.place(0, 0)
      picker?.place(0, 0)
    }
  }
}

@Composable
internal fun DraftPickerHost(content: @Composable () -> Unit) {
  val layer = remember { PickerLayer() }
  val source = rememberGlassBackdrop()
  CompositionLocalProvider(LocalPickerLayer provides layer, LocalGlassBackdrop provides source) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
      val picking = layer.overlay != null
      val underlay = if (picking) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier
      PickerOverlay(layer) {
        Backdrop(source, modifier = underlay) {
          FastSheetHost { content() }
        }
      }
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
    val safe = WindowInsets.statusBars.union(WindowInsets.displayCutout)
    Box(Modifier.fillMaxSize().semantics { dialog() }, contentAlignment = Alignment.BottomCenter) {
      Spacer(Modifier.fillMaxSize().clickable(null, null, enabled = !closing, onClick = close)
        .graphicsLayer { alpha = progress.value }
        .pickerShade(0.dp))
      Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).height(44.dp)
        .semantics { contentDescription = PickerWords.CLOSE }
        .clickable(null, null, enabled = !closing, onClick = close))
      val anchor = if (layer == null) Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 12.dp)
      else Modifier.fillMaxHeight().layout { measurable, constraints ->
        val end = (layer.composerTop - 8.dp.roundToPx()).coerceIn(0, constraints.maxHeight)
        val start = safe.getTop(this)
        val card = measurable.measure(constraints.copy(minHeight = 0, maxHeight = (end - start).coerceAtLeast(0)))
        layout(card.width, constraints.maxHeight) { card.placeRelative(0, end - card.height) }
      }
      Box(anchor.padding(horizontal = G.pickerInset).padding(top = 12.dp)
        .widthIn(max = 500.dp).fillMaxWidth().graphicsLayer { alpha = progress.value }) { content() }
    }
  }
  if (layer != null) {
    DisposableEffect(layer) {
      layer.overlay = { draw() }
      onDispose {
        layer.overlay = null
      }
    }
  } else {
    HostedOverlay(!closing, close) { FastSheetHost { draw() } }
  }
}
