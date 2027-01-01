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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.LocalFastTheme
import kotlin.math.ceil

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
  val outer = if (style == GlassStyle.QuietFrost) this else glassShadow(shape, style.panel, Fast.colors.isDark)
  val surface = outer then GlassSurfaceElement(style, radius, solid, sheet, stretch, shape)
  return if (!Fast.colors.isDark && !style.panel && style != GlassStyle.QuietFrost) {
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
  DelegatingNode(), CompositionLocalConsumerModifierNode, GlobalPositionAwareModifierNode, TraversableNode {
  override val traverseKey get() = GlassSurfaceNode::class
  var origin by mutableStateOf(Offset.Zero)
    private set
  private val cache = delegate(CacheDrawModifierNode { buildSurface() })

  fun update(element: GlassSurfaceElement) {
    params = element
    cache.invalidateDrawCache()
  }

  override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
    origin = coordinates.positionInRoot()
  }

  private fun CacheDrawScope.buildSurface(): DrawResult {
    val environment = currentValueOf(LocalGlass)
    val tier = environment.tier
    val colors = currentValueOf(LocalFastTheme).colors
    val dark = colors.isDark
    val path = Path().apply { addOutline(params.shape.createOutline(size, layoutDirection, this@buildSurface)) }
    val rim = if (dark) {
      Brush.verticalGradient(
        0f to Color(0x57FFFFFF), 0.19f to Color(0x10FFFFFF), 0.48f to Color(0x05FFFFFF),
        0.8f to Color(0x0EFFFFFF), 1f to Color(0x4AFFFFFF),
      )
    } else {
      Brush.verticalGradient(0f to Color.White, 0.49f to Color(0x207184A6), 1f to Color.White)
    }
    val stroke = Stroke(2.dp.toPx())
    val source = currentValueOf(LocalGlassBackdrop)?.takeIf { it.view === currentValueOf(LocalView) }
    val layer = source?.layer
    val style = params.style
    val opaque = !tier.capturesBackdrop || source == null
    val needsCapture = tier.capturesBackdrop && style != GlassStyle.QuietFrost
    if (!opaque && needsCapture && Build.VERSION.SDK_INT >= 31 &&
      layer != null && !layer.isReleased && size.minDimension >= 2f
    ) {
      return capture(source, layer, tier, path, dark, rim, stroke)
    }
    val frost = style.frost(dark)
    return onDrawBehind {
      clipPath(path) {
        if (opaque || needsCapture) {
          drawRect(params.solid.copy(alpha = 1f))
          drawPath(path, colors.border, style = stroke)
        } else {
          drawRect(frost)
          if (style != GlassStyle.QuietFrost) drawPath(path, rim, style = stroke)
        }
      }
    }
  }

  @RequiresApi(31)
  private fun CacheDrawScope.capture(
    source: GlassBackdrop,
    layer: GraphicsLayer,
    tier: GlassTier,
    path: Path,
    dark: Boolean,
    rim: Brush,
    stroke: Stroke,
  ): DrawResult {
    val style = params.style
    val scale = 0.5f
    val padding = ceil(style.sigmaDp * density * scale * 3f)
    val crop = IntSize(ceil(size.width * scale + 2 * padding).toInt(), ceil(size.height * scale + 2 * padding).toInt())
    val output = IntSize(ceil(size.width).toInt(), ceil(size.height).toInt())
    val refractive = tier == GlassTier.Tier3Refractive && Build.VERSION.SDK_INT >= 33 && GlassLens.available
    val sample by lazy(LazyThreadSafetyMode.NONE) {
      obtainGraphicsLayer().apply {
        clip = true
        renderEffect = style.filteredBackdrop(density * scale, dark, refractive).asComposeRenderEffect()
      }
    }
    val lens by lazy(LazyThreadSafetyMode.NONE) {
      if (refractive && Build.VERSION.SDK_INT >= 33) {
        val radius = params.radius.toPx().coerceIn(0f, size.minDimension / 2f)
        val effect = GlassLens.effect(size, radius, density, style, dark, params.sheet, params.stretch)
        obtainGraphicsLayer().apply {
          clip = true
          renderEffect = effect.asComposeRenderEffect()
        }
      } else null
    }
    fun DrawScope.upscale() {
      scale(1f / scale, pivot = Offset.Zero) {
        translate(-padding, -padding) { drawLayer(sample) }
      }
    }
    val colors = currentValueOf(LocalFastTheme).colors
    val background = if (style == GlassStyle.Thumb) colors.sheet else colors.screen
    val tint = (if (dark) Color(0xFF252527) else Color.White).copy(alpha = 0.15f)
    return onDrawBehind {
      clipPath(path) {
        if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated || source.recording ||
          layer.isReleased || layer.size == IntSize.Zero || sample.isReleased
        ) {
          drawRect(params.solid.copy(alpha = 1f))
        } else {
          val delta = source.origin - origin
          sample.record(crop) {
            drawRect(background)
            translate(padding + delta.x * scale, padding + delta.y * scale) {
              scale(scale, pivot = Offset.Zero) { drawLayer(layer) }
            }
          }
          val full = lens
          if (full != null) {
            full.record(output) { upscale() }
            drawLayer(full)
          } else {
            upscale()
            drawRect(tint)
            drawPath(path, rim, style = stroke)
          }
        }
      }
    }
  }
}
