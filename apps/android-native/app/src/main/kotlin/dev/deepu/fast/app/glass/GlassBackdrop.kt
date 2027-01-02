package dev.deepu.fast.app.glass

import android.graphics.RenderNode
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toIntSize
import androidx.compose.ui.unit.toOffset
import dev.deepu.fast.app.picker.LocalPickerLayer
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.app.ui.anySheetOpen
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
  internal var liveConsumers by mutableIntStateOf(0)
  internal var readyGeneration by mutableIntStateOf(0)

  internal fun notifyResume() {
    owner = null
    backdropVersion++
    readyGeneration++
  }
}

val LocalGlassBackdrop = compositionLocalOf<GlassBackdrop?> { null }
private val LocalWindowBackdrop = compositionLocalOf<GlassBackdrop?> { null }
private val LocalRecording = compositionLocalOf { false }
internal val LocalCaptureActive = compositionLocalOf { true }
internal val LocalBackdropFrozen = compositionLocalOf { false }
internal val LocalSolidGlassBackdrop = compositionLocalOf<Color?> { null }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WindowGlassHost(enabled: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
  val environment = rememberGlassEnvironment(enabled)
  val source = rememberGlassBackdrop(environment)
  val ime = WindowInsets.ime
  val target = WindowInsets.imeAnimationTarget
  val density = LocalDensity.current
  val keyboardMoving by remember(ime, target, density) {
    derivedStateOf { ime.getBottom(density) != target.getBottom(density) }
  }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  DisposableEffect(source, lifecycle) {
    if (source == null) return@DisposableEffect onDispose {}
    var backgrounded = false
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_STOP -> backgrounded = true
        Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> if (backgrounded) {
          backgrounded = false
          source.notifyResume()
        }
        else -> Unit
      }
    }
    lifecycle.addObserver(observer)
    onDispose { lifecycle.removeObserver(observer) }
  }
  CompositionLocalProvider(LocalGlass provides environment, LocalWindowBackdrop provides source,
    LocalGlassBackdrop provides source, LocalBackdropFrozen provides (keyboardMoving || LocalBackdropFrozen.current)) {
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
  val transitionFrozen = LocalBackdropFrozen.current
  val picker = LocalPickerLayer.current
  val bounds = modifier.fillMaxSize()
  Box(
    if (layer == null || source == null) bounds else bounds
      .onLayoutRectChanged(0, 0) { source.origin = it.positionInRoot.toOffset() }
      .drawWithContent {
        val reuse = (transitionFrozen || picker?.overlay != null || frozen()) && source.owner === owner && layer.size == size.toIntSize()
        val active = source.liveConsumers > 0 || reuse
        if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || layer.isReleased || size.minDimension < 2f || !active) {
          if (source.owner === owner) source.owner = null
          drawContent()
        } else {
          val rendered = glassOperation(GlassTier.Tier2Blurred) {
            if (!reuse) {
              val wasReady = source.owner === owner && layer.size == size.toIntSize()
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
              if (!wasReady) Snapshot.withoutReadObservation { source.readyGeneration++ }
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
  internal fun crop(size: Size) = IntSize(ceil(size.width * scale + 2 * padding).toInt(), ceil(size.height * scale + 2 * padding).toInt())

  fun DrawScope.drawCropped(backdrop: GraphicsLayer, delta: Offset, background: Color) {
    drawRect(background)
    translate(padding + delta.x * scale, padding + delta.y * scale) {
      scale(scale, pivot = Offset.Zero) { drawLayer(backdrop) }
    }
  }

  @RequiresApi(31)
  fun DrawScope.captureBaked(
    rawNode: RenderNode,
    bakedLayer: GraphicsLayer,
    drawScope: CanvasDrawScope,
    backdrop: GraphicsLayer,
    delta: Offset,
    background: Color,
  ) {
    val cropSize = crop(size)
    if (cropSize.width <= 0 || cropSize.height <= 0) return
    rawNode.setPosition(0, 0, cropSize.width, cropSize.height)
    val recording = rawNode.beginRecording(cropSize.width, cropSize.height)
    try {
      drawScope.draw(this, layoutDirection, ComposeCanvas(recording), Size(cropSize.width.toFloat(), cropSize.height.toFloat())) {
        drawCropped(backdrop, delta, background)
      }
    } finally {
      rawNode.endRecording()
    }
    bakedLayer.record(cropSize) {
      drawContext.canvas.nativeCanvas.drawRenderNode(rawNode)
    }
  }

  fun DrawScope.drawSample(layer: GraphicsLayer, offset: Offset) {
    translate(offset.x - padding / scale, offset.y - padding / scale) {
      scale(1f / scale, pivot = Offset.Zero) { drawLayer(layer) }
    }
  }
}

internal class BlurBand(val style: GlassStyle, val source: GlassBackdrop, val layer: GraphicsLayer, density: Float) : RememberObserver {
  var origin by mutableStateOf(Offset.Zero)
  val sample = GlassSample(style, density)
  internal val rawNode: RenderNode? = if (Build.VERSION.SDK_INT >= 31) {
    RenderNode("glass-band").apply {
      setClipToBounds(true)
      setUseCompositingLayer(false, null)
    }
  } else null
  internal val drawScope = CanvasDrawScope()

  override fun onRemembered() = Unit
  override fun onAbandoned() = onForgotten()
  override fun onForgotten() {
    rawNode?.discardDisplayList()
  }
}

internal val LocalBlurBand = compositionLocalOf<BlurBand?> { null }

@Composable
internal fun GlassBlurBand(style: GlassStyle, content: @Composable (Modifier) -> Unit) {
  val source = LocalGlassBackdrop.current
  val solidBackdrop = LocalSolidGlassBackdrop.current
  if (source == null || solidBackdrop != null) {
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
  val transitionFrozen = LocalBackdropFrozen.current
  val modifier = if (band == null || Build.VERSION.SDK_INT < 31) Modifier else {
    Modifier.onLayoutRectChanged(0, 0) { band.origin = it.positionInRoot.toOffset() }
      .drawWithCache {
        val layer = band.layer
        val rawNode = band.rawNode
        glassOperation(GlassTier.Tier2Blurred) {
          layer.clip = true
          layer.compositingStrategy = CompositingStrategy.Offscreen
          layer.renderEffect = null
          rawNode?.setRenderEffect(style.filteredBackdrop(density * style.sampleScale, colors.isDark, tier.refractive))
        }
        var version = -1L
        var lastReady = -1
        var lastDelta = Offset.Unspecified
        onDrawWithContent {
          val ready = source.readyGeneration
          val backdrop = source.layer
          if (drawContext.canvas.nativeCanvas.isHardwareAccelerated && !source.recording &&
            backdrop != null && !backdrop.isReleased && backdrop.size != IntSize.Zero && !layer.isReleased && rawNode != null
          ) {
            val delta = source.origin - band.origin
            val stale = lastDelta == Offset.Unspecified || ready != lastReady || !rawNode.hasDisplayList() ||
              !transitionFrozen && (version != source.backdropVersion || delta != lastDelta)
            if (stale) {
              glassOperation(GlassTier.Tier2Blurred) {
                with(band.sample) { captureBaked(rawNode, layer, band.drawScope, backdrop, delta, colors.screen) }
              }
              version = source.backdropVersion
              lastReady = ready
              lastDelta = delta
            }
          }
          drawContent()
        }
      }
  }
  CompositionLocalProvider(LocalBlurBand provides band) { content(modifier) }
}
