package dev.deepu.fast.app.glass

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.FastSheetHost

@Stable
class GlassBackdrop internal constructor(internal val view: View) {
  internal var recording = false
  internal var layer by mutableStateOf<GraphicsLayer?>(null)
  internal var origin by mutableStateOf(Offset.Zero)
}

val LocalGlassBackdrop = compositionLocalOf<GlassBackdrop?> { null }

@Composable
fun GlassBackdropHost(
  enabled: Boolean,
  modifier: Modifier = Modifier,
  backdrop: @Composable BoxScope.() -> Unit,
  chrome: (@Composable BoxScope.() -> Unit)? = null,
) {
  GlassBackdropHost(rememberGlassEnvironment(enabled), modifier, backdrop = backdrop, chrome = chrome)
}

@Composable
internal fun GlassBackdropHost(
  environment: GlassEnvironment,
  modifier: Modifier = Modifier,
  backdropModifier: @Composable () -> Modifier = { Modifier },
  backdrop: @Composable BoxScope.() -> Unit,
  chrome: (@Composable BoxScope.() -> Unit)? = null,
) {
  val source = rememberGlassBackdrop(environment)
  CompositionLocalProvider(LocalGlass provides environment, LocalGlassBackdrop provides source) {
    FastSheetHost(modifier) { sheetVisible ->
      Backdrop(source, modifier = backdropModifier(), capture = sheetVisible || chrome != null, content = backdrop)
      if (chrome != null) Box(Modifier.fillMaxSize(), content = chrome)
    }
  }
}

@Composable
internal fun rememberGlassBackdrop(environment: GlassEnvironment = LocalGlass.current): GlassBackdrop? {
  if (environment === GlassEnvironment.Default) return null
  val view = LocalView.current
  return remember(view) { GlassBackdrop(view) }
}

@Composable
internal fun Backdrop(
  source: GlassBackdrop?,
  modifier: Modifier = Modifier,
  capture: Boolean = true,
  background: Color = Fast.colors.screen,
  content: @Composable BoxScope.() -> Unit,
) {
  val layer = if (source != null && capture && LocalGlass.current.tier.capturesBackdrop) rememberGraphicsLayer() else null
  if (source != null) SideEffect { source.layer = layer }
  val bounds = modifier.fillMaxSize()
  Box(
    if (layer == null || source == null) bounds else bounds
      .onGloballyPositioned { source.origin = it.positionInRoot() }
      .drawWithContent {
        if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || layer.isReleased || size.minDimension < 2f) {
          drawContent()
        } else {
          source.recording = true
          try {
            layer.record {
              if (background.alpha > 0f) drawRect(background)
              this@drawWithContent.drawContent()
            }
          } finally {
            source.recording = false
          }
          drawLayer(layer)
        }
      },
  ) {
    CompositionLocalProvider(LocalGlassBackdrop provides null) { content() }
  }
}
