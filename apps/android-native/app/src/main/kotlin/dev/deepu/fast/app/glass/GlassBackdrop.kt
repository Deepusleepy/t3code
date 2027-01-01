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
import androidx.compose.runtime.RememberObserver
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.platform.LocalGraphicsContext
import dev.deepu.fast.app.picker.LocalPickerLayer
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toOffset
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.app.ui.anySheetOpen
import androidx.compose.ui.unit.toIntSize
import kotlin.math.ceil

private class GlassLayer(private val context: GraphicsContext) : RememberObserver {
  val layer = glassOperation(GlassTier.Tier2Blurred) { context.createGraphicsLayer() }
  override fun onRemembered() = Unit
  override fun onAbandoned() = onForgotten()
  override fun onForgotten() {
    layer?.let { glassOperation(GlassTier.Tier2Blurred) { context.releaseGraphicsLayer(it) } }
  }
}

@Composable
private fun rememberGlassLayer(): GraphicsLayer? {
  val context = LocalGraphicsContext.current
  return remember(context) { GlassLayer(context) }.layer
}

@Stable
class GlassBackdrop internal constructor(internal val view: View) {
  internal var recording = false
  internal var backdropVersion = 0L
  internal var owner: Any? = null
  internal var layer by mutableStateOf<GraphicsLayer?>(null)
  internal var origin by mutableStateOf(Offset.Zero)
}

val LocalGlassBackdrop = compositionLocalOf<GlassBackdrop?> { null }
private val LocalWindowBackdrop = compositionLocalOf<GlassBackdrop?> { null }
private val LocalRecording = compositionLocalOf { false }
internal val LocalCaptureActive = compositionLocalOf { true }

@Composable
internal fun WindowGlassHost(enabled: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
  val environment = rememberGlassEnvironment(enabled)
  val source = rememberGlassBackdrop(environment)
  CompositionLocalProvider(LocalGlass provides environment, LocalWindowBackdrop provides source, LocalGlassBackdrop provides source) {
    FastSheetHost(modifier) { content() }
  }
}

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
    FastSheetHost(modifier) {
      Backdrop(source, modifier = backdropModifier(), content = backdrop)
      if (chrome != null) Box(Modifier.fillMaxSize(), content = chrome)
    }
  }
}

@Composable
internal fun rememberGlassBackdrop(environment: GlassEnvironment = LocalGlass.current, isolated: Boolean = false): GlassBackdrop? {
  if (environment === GlassEnvironment.Default) return null
  val view = LocalView.current
  if (!isolated && !LocalRecording.current) LocalWindowBackdrop.current?.takeIf { it.view === view }?.let { return it }
  val source = remember(view) { GlassBackdrop(view) }
  val layer = if (environment.tier.capturesBackdrop) rememberGlassLayer() else null
  SideEffect { source.layer = layer }
  return source
}

@Composable
internal fun Backdrop(
  source: GlassBackdrop?,
  modifier: Modifier = Modifier,
  background: Color = Color.Transparent,
  content: @Composable BoxScope.() -> Unit,
) {
  val window = source != null && source === LocalWindowBackdrop.current
  val layer = if (!window || LocalCaptureActive.current && !LocalRecording.current) source?.layer else null
  val owner = remember { Any() }
  val frozen = anySheetOpen()
  val picker = LocalPickerLayer.current
  val bounds = modifier.fillMaxSize()
  Box(
    if (layer == null || source == null) bounds else bounds
      .onLayoutRectChanged(0, 0) { source.origin = it.positionInRoot.toOffset() }
      .drawWithContent {
        if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || layer.isReleased || size.minDimension < 2f) {
          drawContent()
        } else {
          val reuse = (picker?.overlay != null || window && frozen()) && source.owner === owner && layer.size == size.toIntSize()
          val rendered = glassOperation(GlassTier.Tier2Blurred) {
            if (!reuse) {
              source.recording = true
              try {
                layer.record {
                  if (background.alpha > 0f) drawRect(background)
                  this@drawWithContent.drawContent()
                }
              } finally {
                source.recording = false
              }
              source.owner = owner
              source.backdropVersion++
            }
            drawLayer(layer)
          }
          if (rendered == null) drawContent()
        }
      },
  ) {
    CompositionLocalProvider(LocalGlassBackdrop provides null, LocalRecording provides (LocalRecording.current || layer != null)) { content() }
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
    val layer = rememberGlassLayer()
    val density = LocalDensity.current.density
    if (layer != null) remember(style, source, layer, density) { BlurBand(style, source, layer, density) } else null
  } else null
  val colors = Fast.colors
  val modifier = if (band == null || Build.VERSION.SDK_INT < 31) Modifier else {
    Modifier.onLayoutRectChanged(0, 0) { band.origin = it.positionInRoot.toOffset() }
      .drawWithCache {
        val layer = band.layer
        glassOperation(GlassTier.Tier2Blurred) {
          layer.clip = true
          layer.renderEffect = style.filteredBackdrop(density * style.sampleScale, colors.isDark, tier.refractive).asComposeRenderEffect()
        }
        var version = -1L
        var lastDelta = Offset.Unspecified
        onDrawWithContent {
          val backdrop = source.layer
          if (drawContext.canvas.nativeCanvas.isHardwareAccelerated && !source.recording &&
            backdrop != null && !backdrop.isReleased && backdrop.size != IntSize.Zero && !layer.isReleased
          ) {
            val delta = source.origin - band.origin
            if (version != source.backdropVersion || delta != lastDelta) {
              glassOperation(GlassTier.Tier2Blurred) { with(band.sample) { capture(layer, backdrop, delta, colors.screen) } }
              version = source.backdropVersion
              lastDelta = delta
            }
          }
          drawContent()
        }
      }
  }
  CompositionLocalProvider(LocalBlurBand provides band) { content(modifier) }
}
