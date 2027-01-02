package dev.deepu.fast.app.glass

import android.graphics.RenderNode
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawModifierNode
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.registerOnLayoutRectChanged
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntSize
import androidx.compose.ui.unit.toOffset
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.LocalFastTheme

private val tier2LightInnerShadow = Shadow(radius = 6.dp, color = Color(0x1429395E))

@Composable
fun Modifier.glassSurface(
  style: GlassStyle,
  radius: Dp,
  solid: Color = if (style.panel) Fast.colors.sheet else Fast.colors.floatingFill.copy(alpha = 1f),
  sheet: Boolean = false,
  stretch: Boolean = false,
): Modifier {
  val shape = remember(style.panel, radius, sheet) {
    if (style.panel) PanelShape(radius, sheet) else RoundedCornerShape(radius)
  }
  if (LocalGlass.current === GlassEnvironment.Default) {
    return background(solid.copy(alpha = 1f), shape).border(0.7.dp, Fast.colors.border, shape)
  }
  val outer = if (style == GlassStyle.QuietFrost) this else glassShadow(style, radius, sheet, Fast.colors.isDark)
  val surface = outer then GlassSurfaceElement(style, radius, solid, sheet, stretch, shape)
  return if (!Fast.colors.isDark && !style.panel && style != GlassStyle.QuietFrost && LocalGlass.current.tier == GlassTier.Tier2Blurred) {
    surface.innerShadow(shape, tier2LightInnerShadow)
  } else surface
}

internal data class GlassSurfaceElement(
  val style: GlassStyle,
  val radius: Dp,
  val solid: Color,
  val sheet: Boolean,
  val stretch: Boolean,
  val shape: Shape,
) : ModifierNodeElement<GlassSurfaceNode>() {
  override fun create() = GlassSurfaceNode(this)
  override fun update(node: GlassSurfaceNode) = node.update(this)
}

internal class GlassSurfaceNode(private var params: GlassSurfaceElement) :
  DelegatingNode(), CompositionLocalConsumerModifierNode, LayoutAwareModifierNode, TraversableNode {
  override val traverseKey get() = GlassSurfaceNode::class
  var origin by mutableStateOf(Offset.Zero)
    private set
  private val cache = delegate(CacheDrawModifierNode { buildSurface() })

  private lateinit var registration: DelegatableNode.RegistrationHandle
  private var graphics: GraphicsContext? = null
  private var sampleLayer: GraphicsLayer? = null
  private var outputLayer: GraphicsLayer? = null
  private var rawSampleNode: RenderNode? = null
  private var rawLensNode: RenderNode? = null
  private val drawScope = CanvasDrawScope()
  private var consumedBackdrop: GlassBackdrop? = null

  fun update(element: GlassSurfaceElement) {
    params = element
    cache.invalidateDrawCache()
  }

  private fun setConsumedBackdrop(next: GlassBackdrop?) {
    if (consumedBackdrop === next) return
    consumedBackdrop?.let { it.liveConsumers = (it.liveConsumers - 1).coerceAtLeast(0) }
    consumedBackdrop = next
    next?.let { it.liveConsumers++ }
  }

  override fun onAttach() {
    val solidBackdrop = currentValueOf(LocalSolidGlassBackdrop)
    val source = currentValueOf(LocalGlassBackdrop)?.takeIf { it.view === currentValueOf(LocalView) }
    setConsumedBackdrop(if (solidBackdrop == null && params.style != GlassStyle.QuietFrost) source else null)
    registration = registerOnLayoutRectChanged(0, 0) { bounds ->
      if (params.sheet) {
        val sheet = requireLayoutCoordinates()
        val parent = sheet.parentLayoutCoordinates ?: return@registerOnLayoutRectChanged
        val left = (parent.size.width - sheet.size.width) / 2f
        val top = (parent.size.height - sheet.size.height).toFloat()
        origin = parent.localToRoot(Offset(left, top))
      } else if (params.style.panel) {
        origin = requireLayoutCoordinates().panelOrigin()
      } else origin = bounds.positionInRoot.toOffset()
    }
  }

  private fun LayoutCoordinates.panelOrigin(): Offset {
    val placement = parentCoordinates?.takeIf { it !== parentLayoutCoordinates && it.size == size }
    return (placement ?: this).positionInRoot()
  }

  override fun onPlaced(coordinates: LayoutCoordinates) {
    if (params.style == GlassStyle.Thumb) origin = coordinates.positionInRoot()
    else if (params.style.panel && !params.sheet) origin = coordinates.panelOrigin()
  }

  override fun onDetach() {
    registration.unregister()
    setConsumedBackdrop(null)
    releaseLayers()
  }

  private fun releaseLayers() {
    rawSampleNode?.discardDisplayList()
    rawSampleNode = null
    rawLensNode?.discardDisplayList()
    rawLensNode = null
    val context = graphics ?: return
    sampleLayer?.let { glassOperation(GlassTier.Tier2Blurred) { context.releaseGraphicsLayer(it) } }
    outputLayer?.let { glassOperation(GlassTier.Tier2Blurred) { context.releaseGraphicsLayer(it) } }
    sampleLayer = null
    outputLayer = null
    graphics = null
  }

  private fun CacheDrawScope.buildSurface(): DrawResult {
    val tier = currentValueOf(LocalGlass).tier
    val colors = currentValueOf(LocalFastTheme).colors
    val outline = params.shape.createOutline(size, layoutDirection, this)
    val solidBackdrop = currentValueOf(LocalSolidGlassBackdrop)
    val source = currentValueOf(LocalGlassBackdrop)?.takeIf { it.view === currentValueOf(LocalView) }
    val layer = source?.layer
    val style = params.style
    setConsumedBackdrop(if (solidBackdrop == null && style != GlassStyle.QuietFrost) source else null)
    if (tier.capturesBackdrop && style != GlassStyle.QuietFrost && Build.VERSION.SDK_INT >= 31 && size.minDimension >= 2f) {
      if (solidBackdrop != null) {
        glassOperation(tier) { captureSolid(solidBackdrop, tier, outline) }?.let { return it }
      } else if (layer != null && !layer.isReleased) {
        glassOperation(tier) { capture(source, layer, tier, outline) }?.let { return it }
      }
    }
    releaseLayers()
    val quiet = tier.capturesBackdrop && source != null && style == GlassStyle.QuietFrost
    val fill = if (quiet) style.frost(colors.isDark) else params.solid.copy(alpha = 1f)
    val stroke = if (quiet) null else Stroke(2.dp.toPx())
    val path = if (quiet) null else (outline as? Outline.Generic)?.path ?: Path().apply { addOutline(outline) }
    return onDrawBehind {
      drawOutline(outline, fill)
      if (path != null && stroke != null) clipPath(path) { drawOutline(outline, colors.border, style = stroke) }
    }
  }

  @RequiresApi(31)
  private fun CacheDrawScope.captureSolid(
    solidColor: Color,
    tier: GlassTier,
    outline: Outline,
  ): DrawResult {
    val context = currentValueOf(LocalGraphicsContext)
    if (graphics !== context) releaseLayers()
    sampleLayer?.let { glassOperation(GlassTier.Tier2Blurred) { context.releaseGraphicsLayer(it) } }
    sampleLayer = null
    rawSampleNode?.discardDisplayList()
    rawSampleNode = null
    val colors = currentValueOf(LocalFastTheme).colors
    val dark = colors.isDark
    val style = params.style
    val isRefractive = tier.refractive && Build.VERSION.SDK_INT >= 33
    val filteredColor = style.filteredSolidColor(solidColor, dark, isRefractive)
    val output = size.toIntSize()
    val lens by lazy(LazyThreadSafetyMode.NONE) {
      val radius = params.radius.toPx().coerceIn(0f, size.minDimension / 2f)
      val effect = if (isRefractive && Build.VERSION.SDK_INT >= 33) {
        GlassLens.effect(size, radius, density, style, dark, params.sheet, params.stretch) ?: return@lazy null
      } else null
      val baked = (outputLayer ?: context.createGraphicsLayer().also { outputLayer = it }).apply {
        clip = true
        compositingStrategy = CompositingStrategy.Offscreen
        when (outline) {
          is Outline.Rounded -> setRoundRectOutline(Offset.Zero, this@captureSolid.size, radius)
          is Outline.Generic -> setPathOutline(outline.path)
          is Outline.Rectangle -> setRectOutline(size = this@captureSolid.size)
        }
        renderEffect = null
      }
      if (effect != null && Build.VERSION.SDK_INT >= 33) {
        val raw = (rawLensNode ?: RenderNode("glass-lens-solid").apply {
          setClipToBounds(true)
          setUseCompositingLayer(false, null)
        }.also { rawLensNode = it })
        raw.setRenderEffect(effect)
        baked to raw
      } else {
        rawLensNode?.discardDisplayList()
        rawLensNode = null
        baked to null
      }
    }
    val tint = if (isRefractive) Color.Transparent else (if (dark) Color(0xFF252527) else Color.White).copy(alpha = 0.15f)
    val stroke = if (isRefractive) null else Stroke(2.dp.toPx())
    val rim = if (isRefractive) null else if (dark) {
      Brush.verticalGradient(
        0f to Color(0x57FFFFFF), 0.19f to Color(0x10FFFFFF), 0.48f to Color(0x05FFFFFF),
        0.8f to Color(0x0EFFFFFF), 1f to Color(0x4AFFFFFF),
      )
    } else {
      Brush.verticalGradient(0f to Color.White, 0.49f to Color(0x207184A6), 1f to Color.White)
    }
    val source = currentValueOf(LocalGlassBackdrop)?.takeIf { it.view === currentValueOf(LocalView) }
    var bakedReady = false
    var lastReady = -1
    return onDrawBehind {
      val ready = source?.readyGeneration ?: 0
      if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || output.width <= 0 || output.height <= 0) {
        drawOutline(outline, params.solid.copy(alpha = 1f))
        return@onDrawBehind
      }
      graphics = context
      val drawn = glassOperation(tier) {
        val (full, raw) = lens ?: return@glassOperation false
        if (full.isReleased) return@glassOperation false
        val needsBake = !bakedReady || ready != lastReady || (raw != null && !raw.hasDisplayList())
        if (needsBake) {
          if (raw != null) {
            raw.setPosition(0, 0, output.width, output.height)
            val rec = raw.beginRecording(output.width, output.height)
            try {
              drawScope.draw(this, layoutDirection, ComposeCanvas(rec), Size(output.width.toFloat(), output.height.toFloat())) {
                drawRect(filteredColor)
              }
            } finally {
              raw.endRecording()
            }
            full.record(output) { drawContext.canvas.nativeCanvas.drawRenderNode(raw) }
          } else {
            full.record(output) {
              drawRect(filteredColor)
              if (rim != null && stroke != null) {
                drawRect(tint)
                drawOutline(outline, rim, style = stroke)
              }
            }
          }
          bakedReady = true
          lastReady = ready
        }
        drawLayer(full)
        true
      }
      if (drawn != true) drawOutline(outline, params.solid.copy(alpha = 1f))
    }
  }

  @RequiresApi(31)
  private fun CacheDrawScope.capture(
    source: GlassBackdrop,
    backdrop: GraphicsLayer,
    tier: GlassTier,
    outline: Outline,
  ): DrawResult {
    val context = currentValueOf(LocalGraphicsContext)
    if (graphics !== context) releaseLayers()
    val colors = currentValueOf(LocalFastTheme).colors
    val dark = colors.isDark
    val style = params.style
    val refractive = tier.refractive && Build.VERSION.SDK_INT >= 33
    val band = currentValueOf(LocalBlurBand)?.takeIf { it.source === source && it.style == style }
    val transitionFrozen = currentValueOf(LocalBackdropFrozen)
    if (band != null) {
      sampleLayer?.let(context::releaseGraphicsLayer)
      sampleLayer = null
      rawSampleNode?.discardDisplayList()
      rawSampleNode = null
    }
    val sample by lazy(LazyThreadSafetyMode.NONE) {
      if (band != null) {
        band.layer to null
      } else {
        val bakedSample = (sampleLayer ?: context.createGraphicsLayer().also { sampleLayer = it }).apply {
          clip = true
          compositingStrategy = CompositingStrategy.Offscreen
          renderEffect = null
        }
        val rawSample = (rawSampleNode ?: RenderNode("glass-sample").apply {
          setClipToBounds(true)
          setUseCompositingLayer(false, null)
        }.also { rawSampleNode = it }).apply {
          setRenderEffect(style.filteredBackdrop(density * style.sampleScale, dark, refractive))
        }
        bakedSample to rawSample
      }
    }
    val region = band?.sample ?: GlassSample(style, density)
    val output = size.toIntSize()
    val lens by lazy(LazyThreadSafetyMode.NONE) {
      val radius = params.radius.toPx().coerceIn(0f, size.minDimension / 2f)
      val effect = if (refractive && Build.VERSION.SDK_INT >= 33) {
        GlassLens.effect(size, radius, density, style, dark, params.sheet, params.stretch) ?: return@lazy null
      } else null
      val baked = (outputLayer ?: context.createGraphicsLayer().also { outputLayer = it }).apply {
        clip = true
        compositingStrategy = CompositingStrategy.Offscreen
        when (outline) {
          is Outline.Rounded -> setRoundRectOutline(Offset.Zero, this@capture.size, radius)
          is Outline.Generic -> setPathOutline(outline.path)
          is Outline.Rectangle -> setRectOutline(size = this@capture.size)
        }
        renderEffect = null
      }
      if (effect != null && Build.VERSION.SDK_INT >= 33) {
        val raw = (rawLensNode ?: RenderNode("glass-lens").apply {
          setClipToBounds(true)
          setUseCompositingLayer(false, null)
        }.also { rawLensNode = it })
        raw.setRenderEffect(effect)
        baked to raw
      } else {
        rawLensNode?.discardDisplayList()
        rawLensNode = null
        baked to null
      }
    }
    val background = if (style == GlassStyle.Thumb) colors.sheet else colors.screen
    val tint = if (refractive) Color.Transparent else (if (dark) Color(0xFF252527) else Color.White).copy(alpha = 0.15f)
    val stroke = if (refractive) null else Stroke(2.dp.toPx())
    val rim = if (refractive) null else if (dark) {
      Brush.verticalGradient(
        0f to Color(0x57FFFFFF), 0.19f to Color(0x10FFFFFF), 0.48f to Color(0x05FFFFFF),
        0.8f to Color(0x0EFFFFFF), 1f to Color(0x4AFFFFFF),
      )
    } else {
      Brush.verticalGradient(0f to Color.White, 0.49f to Color(0x207184A6), 1f to Color.White)
    }
    var version = -1L
    var lastReady = -1
    var lastDelta = Offset.Unspecified
    return onDrawBehind {
      val ready = source.readyGeneration
      if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || source.recording ||
        backdrop.isReleased || backdrop.size == IntSize.Zero || output.width <= 0 || output.height <= 0
      ) {
        drawOutline(outline, params.solid.copy(alpha = 1f))
        return@onDrawBehind
      }
      graphics = context
      val drawn = glassOperation(tier) {
        val (full, rawLens) = lens ?: return@glassOperation false
        val (blurred, rawSample) = sample
        if (full.isReleased || blurred.isReleased) return@glassOperation false
        val delta = (band?.origin ?: source.origin) - origin
        val evicted = (rawLens != null && !rawLens.hasDisplayList()) || (band == null && rawSample != null && !rawSample.hasDisplayList())
        if (lastDelta == Offset.Unspecified || ready != lastReady || evicted || !transitionFrozen && (version != source.backdropVersion || delta != lastDelta)) {
          if (band == null && rawSample != null) {
            with(region) { captureBaked(rawSample, blurred, drawScope, backdrop, delta, background) }
          }
          val sampleOffset = if (band == null) Offset.Zero else delta
          if (rawLens != null) {
            rawLens.setPosition(0, 0, output.width, output.height)
            val rec = rawLens.beginRecording(output.width, output.height)
            try {
              drawScope.draw(this, layoutDirection, ComposeCanvas(rec), Size(output.width.toFloat(), output.height.toFloat())) {
                with(region) { drawSample(blurred, sampleOffset) }
              }
            } finally {
              rawLens.endRecording()
            }
            full.record(output) { drawContext.canvas.nativeCanvas.drawRenderNode(rawLens) }
          } else {
            full.record(output) {
              with(region) { drawSample(blurred, sampleOffset) }
              if (rim != null && stroke != null) {
                drawRect(tint)
                drawOutline(outline, rim, style = stroke)
              }
            }
          }
          version = source.backdropVersion
          lastReady = ready
          lastDelta = delta
        }
        drawLayer(full)
        true
      }
      if (drawn != true) drawOutline(outline, params.solid.copy(alpha = 1f))
    }
  }
}
