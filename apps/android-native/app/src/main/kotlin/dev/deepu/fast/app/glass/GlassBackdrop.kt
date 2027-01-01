package dev.deepu.fast.app.glass

import android.os.Build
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toOffset
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.FastSheetHost
import kotlin.math.ceil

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
  background: Color = Color.Transparent,
  content: @Composable BoxScope.() -> Unit,
) {
  val layer = if (source != null && capture && LocalGlass.current.tier.capturesBackdrop) rememberGraphicsLayer() else null
  if (source != null) SideEffect { source.layer = layer }
  val bounds = modifier.fillMaxSize()
  Box(
    if (layer == null || source == null) bounds else bounds
      .onLayoutRectChanged(0, 0) { source.origin = it.positionInRoot.toOffset() }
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

internal class GlassSample(style: GlassStyle, density: Float) {
  private val scale = style.sampleScale
  private val padding = ceil(style.sigmaDp * density * scale * 3f)
  private fun crop(size: Size) = IntSize(ceil(size.width * scale + 2 * padding).toInt(), ceil(size.height * scale + 2 * padding).toInt())

  fun DrawScope.capture(layer: GraphicsLayer, backdrop: GraphicsLayer, delta: Offset, background: Color) {
    layer.record(crop(size)) {
      drawRect(background)
      translate(padding + delta.x * scale, padding + delta.y * scale) {
        scale(scale, pivot = Offset.Zero) { drawLayer(backdrop) }
      }
    }
  }

  fun DrawScope.drawSample(layer: GraphicsLayer, offset: Offset) {
    translate(offset.x - padding / scale, offset.y - padding / scale) {
      scale(1f / scale, pivot = Offset.Zero) { drawLayer(layer) }
    }
  }
}

internal class BlurBand(val style: GlassStyle, val source: GlassBackdrop, val layer: GraphicsLayer, density: Float) {
  var origin by mutableStateOf(Offset.Zero)
  val sample = GlassSample(style, density)
}

internal val LocalBlurBand = compositionLocalOf<BlurBand?> { null }

@Composable
internal fun GlassBlurBand(style: GlassStyle, content: @Composable (Modifier) -> Unit) {
  val source = LocalGlassBackdrop.current
  if (source == null) {
    content(Modifier)
    return
  }
  val tier = LocalGlass.current.tier
  val band = if (Build.VERSION.SDK_INT >= 31 && tier.capturesBackdrop && source.view === LocalView.current) {
    val layer = rememberGraphicsLayer()
    val density = LocalDensity.current.density
    remember(style, source, layer, density) { BlurBand(style, source, layer, density) }
  } else null
  val colors = Fast.colors
  val modifier = if (band == null || Build.VERSION.SDK_INT < 31) Modifier else {
    Modifier.onLayoutRectChanged(0, 0) { band.origin = it.positionInRoot.toOffset() }
      .drawWithCache {
        val layer = band.layer
        layer.clip = true
        layer.renderEffect = style.filteredBackdrop(density * style.sampleScale, colors.isDark, tier.refractive).asComposeRenderEffect()
        onDrawWithContent {
          val backdrop = source.layer
          if (drawContext.canvas.nativeCanvas.isHardwareAccelerated && !source.recording &&
            backdrop != null && !backdrop.isReleased && backdrop.size != IntSize.Zero && !layer.isReleased
          ) {
            with(band.sample) { capture(layer, backdrop, source.origin - band.origin, colors.screen) }
          }
          drawContent()
        }
      }
  }
  CompositionLocalProvider(LocalBlurBand provides band) { content(modifier) }
}
