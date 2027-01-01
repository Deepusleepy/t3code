package dev.deepu.fast.app.glass

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawModifierNode
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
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

@Composable
fun Modifier.glassSurface(
  style: GlassStyle,
  radius: Dp,
  solid: Color = if (style.panel) Fast.colors.sheet else Fast.colors.floatingFill.copy(alpha = 1f),
  sheet: Boolean = false,
  stretch: Boolean = false,
): Modifier {
  val shape = if (style.panel) PanelShape(radius, sheet) else RoundedCornerShape(radius)
  if (LocalGlass.current === GlassEnvironment.Default) {
    return background(solid.copy(alpha = 1f), shape).border(0.7.dp, Fast.colors.border, shape)
  }
  val outer = if (style == GlassStyle.QuietFrost) this else glassShadow(shape, style, Fast.colors.isDark)
  val surface = outer then GlassSurfaceElement(style, radius, solid, sheet, stretch, shape)
  return if (!Fast.colors.isDark && !style.panel && style != GlassStyle.QuietFrost && LocalGlass.current.tier == GlassTier.Tier2Blurred) {
    surface.innerShadow(shape, Shadow(radius = 6.dp, color = Color(0x1429395E)))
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

  fun update(element: GlassSurfaceElement) {
    params = element
    cache.invalidateDrawCache()
  }

  override fun onAttach() {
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
    releaseLayers()
  }

  private fun releaseLayers() {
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
    val source = currentValueOf(LocalGlassBackdrop)?.takeIf { it.view === currentValueOf(LocalView) }
    val layer = source?.layer
    val style = params.style
    if (tier.capturesBackdrop && style != GlassStyle.QuietFrost && Build.VERSION.SDK_INT >= 31 &&
      layer != null && !layer.isReleased && size.minDimension >= 2f
    ) {
      glassOperation(tier) { capture(source, layer, tier, outline) }?.let { return it }
    }
    releaseLayers()
    val quiet = tier.capturesBackdrop && source != null && style == GlassStyle.QuietFrost
    val fill = if (quiet) style.frost(colors.isDark) else params.solid.copy(alpha = 1f)
    val stroke = Stroke(2.dp.toPx())
    val path = if (quiet) null else Path().apply { addOutline(outline) }
    return onDrawBehind {
      drawOutline(outline, fill)
      if (path != null) clipPath(path) { drawOutline(outline, colors.border, style = stroke) }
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
    if (band != null) {
      sampleLayer?.let(context::releaseGraphicsLayer)
      sampleLayer = null
    }
    val sample by lazy(LazyThreadSafetyMode.NONE) {
      band?.layer ?: (sampleLayer ?: context.createGraphicsLayer().also { sampleLayer = it }).apply {
        clip = true
        renderEffect = style.filteredBackdrop(density * style.sampleScale, dark, refractive).asComposeRenderEffect()
      }
    }
    val region = band?.sample ?: GlassSample(style, density)
    val output = size.toIntSize()
    val lens by lazy(LazyThreadSafetyMode.NONE) {
      val radius = params.radius.toPx().coerceIn(0f, size.minDimension / 2f)
      val effect = if (refractive && Build.VERSION.SDK_INT >= 33) {
        GlassLens.effect(size, radius, density, style, dark, params.sheet, params.stretch) ?: return@lazy null
      } else null
      (outputLayer ?: context.createGraphicsLayer().also { outputLayer = it }).apply {
        clip = true
        when (outline) {
          is Outline.Rounded -> setRoundRectOutline(Offset.Zero, this@capture.size, radius)
          is Outline.Generic -> setPathOutline(outline.path)
          is Outline.Rectangle -> setRectOutline(size = this@capture.size)
        }
        renderEffect = effect?.asComposeRenderEffect()
      }
    }
    val background = if (style == GlassStyle.Thumb) colors.sheet else colors.screen
    val tint = (if (dark) Color(0xFF252527) else Color.White).copy(alpha = 0.15f)
    val stroke = Stroke(2.dp.toPx())
    val rim = if (refractive) null else if (dark) {
      Brush.verticalGradient(
        0f to Color(0x57FFFFFF), 0.19f to Color(0x10FFFFFF), 0.48f to Color(0x05FFFFFF),
        0.8f to Color(0x0EFFFFFF), 1f to Color(0x4AFFFFFF),
      )
    } else {
      Brush.verticalGradient(0f to Color.White, 0.49f to Color(0x207184A6), 1f to Color.White)
    }
    var version = -1L
    var lastDelta = Offset.Unspecified
    return onDrawBehind {
      if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || source.recording ||
        backdrop.isReleased || backdrop.size == IntSize.Zero
      ) {
        drawOutline(outline, params.solid.copy(alpha = 1f))
        return@onDrawBehind
      }
      graphics = context
      val drawn = glassOperation(tier) {
        val full = lens ?: return@glassOperation false
        val blurred = sample
        if (full.isReleased || blurred.isReleased) return@glassOperation false
        val delta = (band?.origin ?: source.origin) - origin
        if (version != source.backdropVersion || lastDelta != delta) {
          if (band == null) with(region) { capture(blurred, backdrop, delta, background) }
          full.record(output) {
            with(region) { drawSample(blurred, if (band == null) Offset.Zero else delta) }
            if (rim != null) {
              drawRect(tint)
              drawOutline(outline, rim, style = stroke)
            }
          }
          version = source.backdropVersion
          lastDelta = delta
        }
        drawLayer(full)
        true
      }
      if (drawn != true) drawOutline(outline, params.solid.copy(alpha = 1f))
    }
  }
}
