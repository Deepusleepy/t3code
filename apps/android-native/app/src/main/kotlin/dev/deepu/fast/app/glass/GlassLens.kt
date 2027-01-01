package dev.deepu.fast.app.glass

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

enum class GlassStyle(internal val sigmaDp: Float, internal val panel: Boolean = false) {
  Control(6f),
  Thumb(1.6f),
  Composer(14f),
  Panel(12f, true),
  TitlePanel(10f, true),
  QuietFrost(5f);

  internal val sampleScale get() = if (sigmaDp >= 10f) 0.25f else 0.5f

  internal fun saturation(dark: Boolean) = when (this) {
    Panel -> 1.9f
    TitlePanel -> 1.8f
    QuietFrost -> 1.05f
    else -> if (dark) 1.35f else 1.25f
  }

  internal fun brightness(dark: Boolean) = when (this) {
    Panel -> if (dark) 0.34f else 0.19f
    TitlePanel -> if (dark) 0.54f else 0.28f
    else -> 1f
  }

  internal fun contrast(dark: Boolean) = when {
    this != Panel -> 1f
    dark -> 0.967f
    else -> 0.96f
  }

  internal fun frost(dark: Boolean): Color {
    val base = if (dark) Color.Black else Color.White
    val fill = when {
      panel && dark -> Color(0xA3232429)
      panel -> Color(0xABFCFDFF)
      dark -> Color(0x6145424B)
      else -> Color(0x59F8FBFF)
    }
    return fill.compositeOver(base.copy(alpha = if (panel) 0.73f else 0.86f))
  }

  internal fun colorMatrix(dark: Boolean): ColorMatrix {
    val gain = brightness(dark)
    val bias = if (dark) 0f else 255f * (1f - gain)
    return ColorMatrix().apply {
      setSaturation(saturation(dark))
      for (row in 0..2) {
        for (column in 0..2) array[5 * row + column] *= gain
        array[5 * row + 4] = bias
      }
    }
  }
}

internal fun radiusForSigma(sigmaPx: Float) = ((sigmaPx - 0.5f) / 0.57735f).coerceAtLeast(0f)

private data class FilterKey(val style: GlassStyle, val density: Float, val dark: Boolean, val refractive: Boolean)

@RequiresApi(31)
private object BackdropFilters {
  val cache = LruCache<FilterKey, RenderEffect>(16)
}

@RequiresApi(31)
internal fun GlassStyle.filteredBackdrop(density: Float, dark: Boolean, refractive: Boolean): RenderEffect {
  val key = FilterKey(this, density, dark, refractive)
  val cache = BackdropFilters.cache
  return synchronized(cache) {
    cache.get(key) ?: createFilter(density, dark, refractive).also { cache.put(key, it) }
  }
}

@RequiresApi(31)
private fun GlassStyle.createFilter(density: Float, dark: Boolean, refractive: Boolean): RenderEffect {
  val radius = radiusForSigma(sigmaDp * density)
  val blur = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
  val matrix = colorMatrix(dark)
  val c = contrast(dark)
  val lightFallback = !dark && !refractive
  if (c != 1f || lightFallback) {
    val gain = if (lightFallback) 1.32f else 1f
    val veil = if (lightFallback && (this == GlassStyle.Control || this == GlassStyle.Composer)) 0.84f else 0f
    val slope = c * gain * (1f - veil)
    val bias = 0.5f * (1f - c) * gain * (1f - veil) + veil
    matrix.postConcat(ColorMatrix().apply {
      setScale(slope, slope, slope, 1f)
      for (row in 0..2) array[5 * row + 4] = 255f * bias
    })
  }
  return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), blur)
}

@RequiresApi(33)
internal object GlassLens {
  private val shaders by lazy {
    try {
      RuntimeShader(PillShader) to RuntimeShader(PanelShader)
    } catch (_: IllegalArgumentException) {
      null
    }
  }

  val available get() = shaders != null

  @Synchronized
  fun effect(
    size: Size,
    radius: Float,
    density: Float,
    style: GlassStyle,
    dark: Boolean,
    sheet: Boolean,
    stretch: Boolean,
  ): RenderEffect {
    val pair = checkNotNull(shaders)
    val shader = if (style.panel) pair.second else pair.first
    configure(shader, size, radius, density, style, dark, sheet, stretch)
    return RenderEffect.createRuntimeShaderEffect(shader, "backdrop")
  }

  fun configure(
    shader: RuntimeShader,
    size: Size,
    radius: Float,
    density: Float,
    style: GlassStyle,
    dark: Boolean,
    sheet: Boolean,
    stretch: Boolean,
  ) {
    val invDp2 = 2f / density
    val width = size.width * invDp2
    val h = size.height * invDp2
    val r = maxOf(0.001f, radius * invDp2)
    val span = if (stretch && width > h + 2f) width - h else 0f
    val w = if (span > 0f) h + 2f else width
    val band = if (style.panel) minOf(r, 40f) else minOf(0.32f * h, 0.82f * r)
    val displacement = density * if (style.panel) minOf(2.5f * r, 132f) else minOf(0.95f * h, 2.44f * r)
    shader.setFloatUniform("resolution", floatArrayOf(size.width, size.height))
    shader.setFloatUniform("extent", floatArrayOf(w, h))
    shader.setFloatUniform("invDp2", floatArrayOf(invDp2))
    shader.setFloatUniform("r", floatArrayOf(r))
    shader.setFloatUniform("invR", floatArrayOf(1f / r))
    shader.setFloatUniform("invBand", floatArrayOf(1f / band))
    shader.setFloatUniform("interiorBias", floatArrayOf(displacement / 510f))
    shader.setFloatUniform("bend", floatArrayOf(displacement * (if (style.panel) 126f else 127f) / 255f))
    shader.setFloatUniform("light", floatArrayOf(if (dark) 0f else 1f))
    shader.setFloatUniform("gain", floatArrayOf(if (dark) 0.85f else 1.32f * 0.85f))
    if (dark) shader.setFloatUniform("kTint", floatArrayOf(37f * 0.15f / 255f, 37f * 0.15f / 255f, 39f * 0.15f / 255f))
    else shader.setFloatUniform("kTint", floatArrayOf(0.15f, 0.15f, 0.15f))
    if (style.panel) {
      shader.setFloatUniform("band", floatArrayOf(band))
      shader.setFloatUniform("sheet", floatArrayOf(if (sheet) 1f else 0f))
    } else {
      val elongation = ((w - h) / h).coerceIn(0f, 1f)
      shader.setFloatUniform("elongation", floatArrayOf(elongation))
      val shoulder = elongation * maxOf(0f, 10f * r / h - 4f) * r / 48f
      shader.setFloatUniform("shoulder", floatArrayOf(shoulder))
      shader.setFloatUniform("flatDepth", floatArrayOf(r - shoulder - maxOf(26f, band)))
      shader.setFloatUniform("halfSpan", floatArrayOf(span / 2f))
      shader.setFloatUniform("compression", floatArrayOf(if (span > 0f) 1f - 2f / span else 0f))
      shader.setFloatUniform("thumb", floatArrayOf(if (style == GlassStyle.Thumb) 1f else 0f))
    }
  }
}

private const val LensCommon = """
uniform shader backdrop;
uniform float2 resolution;
uniform float2 extent;
uniform float invDp2;
uniform float r;
uniform float invR;
uniform float invBand;
uniform float interiorBias;
uniform float bend;
uniform half light;
uniform half gain;
uniform half3 kTint;

half square(half x) { return x * x; }
half fourth(half x) { return square(square(x)); }

half3 composite(float2 samplePoint, half edge) {
    float2 safe = clamp(samplePoint, float2(0.5), resolution - 0.5);
    half3 c = backdrop.eval(safe).rgb;
    return min(c * ((0.478 + 0.61 * edge) * gain) + ((0.016 + 0.55 * edge) * gain + kTint), half3(0.85) + kTint);
}

half3 interior(float2 fragCoord) {
    half3 c = backdrop.eval(fragCoord + interiorBias).rgb;
    return c * (0.6 * gain) + (0.126 * gain + kTint);
}
"""

internal const val PanelShader = LensCommon + """
uniform float band;
uniform float sheet;

half4 main(float2 fragCoord) {
    float2 p = fragCoord * invDp2;
    if (p.x >= band && p.x <= extent.x - band && p.y >= band && (sheet > 0.5 || p.y <= extent.y - band)) {
        return half4(interior(fragCoord), 1.0);
    }
    float2 end = extent - r;
    if (sheet > 0.5) end.y = extent.y;
    float2 delta = p - clamp(p, float2(r), end);
    half2 n = half2(sign(delta));
    float d = r - max(abs(delta.x), abs(delta.y));
    float2 a = abs(delta) * invR;
    if (a.x > 0.0 && a.y > 0.0) {
        const float power = 2.639016;
        float2 ap = pow(a, float2(power));
        float s = ap.x + ap.y;
        float dist = pow(s, 1.0 / power);
        if (dist > 1.0 + 2.0 * invR) return half4(0.0);
        float2 grad = (ap / a) * (dist / s);
        float invSlope = inversesqrt(dot(grad, grad));
        n *= half2(grad * invSlope);
        d = r * (1.0 - dist) * invSlope;
    }
    if (d >= band) return half4(interior(fragCoord), 1.0);
    float z = clamp(d * invBand, 0.0, 1.0);
    float t = 1.0 - z;
    float2 samplePoint = fragCoord + interiorBias - float2(n) * (bend * t * t * t);
    half illumination = 0.07 + 0.93 * fourth(dot(n, half2(0.16, 0.987)));
    half depth = half(d) * (1.0 + 0.35 * light);
    half rim = 107.0 * illumination * exp(-square((depth - 0.72) / 1.08))
        + (12.0 + 38.0 * illumination) * exp(-7.0 * half(z))
        - 5.0 * exp(-square((half(z) - 0.29) * 4.0));
    half edge = 0.2 + (1.0 - 0.42 * light) * rim / 255.0;
    return half4(composite(samplePoint, edge), 1.0);
}
"""

internal const val PillShader = LensCommon + """
uniform float halfSpan;
uniform float compression;
uniform float shoulder;
uniform float flatDepth;
uniform half elongation;
uniform half thumb;

half3 lift(half3 rgb) {
    if (light < 0.5) return rgb;
    half luma = dot(rgb, half3(0.2126, 0.7152, 0.0722));
    return mix(rgb, half3(1.0), 0.76 * (1.0 - luma * luma * luma));
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord * invDp2;
    if (halfSpan > 0.0) {
        float offset = p.x - (extent.y * 0.5 + halfSpan);
        float u = max(0.0, halfSpan - abs(offset));
        float compressed = u / (1.0 + u * compression);
        p.x = extent.x * 0.5 + sign(offset) * (1.0 - compressed + max(0.0, abs(offset) - halfSpan));
    }
    float2 delta = p - clamp(p, float2(r), extent - r);
    if (delta.x == 0.0 && abs(delta.y) <= flatDepth) {
        return half4(lift(interior(fragCoord)), 1.0);
    }
    float join = abs(min(p.x, extent.x - p.x) - r) * invR;
    float roll = shoulder * (1.0 - smoothstep(0.0, 0.56, join));
    float dist = length(delta);
    float d = max(0.0, r - dist - roll);
    half2 n = half2(delta / max(1.0, dist));
    float t = max(0.0, 1.0 - d * invBand);
    float2 samplePoint = fragCoord + interiorBias - float2(n) * (bend * t * t * t * t);
    if (thumb > 0.5) {
        float2 center = resolution * 0.5;
        float2 v = (fragCoord - center) / center;
        samplePoint = center + (fragCoord - center) * (0.58 + 0.24 * dot(v, v));
        half3 rgb = composite(samplePoint, 0.2);
        half specular = (0.67 - 0.12 * n.x - 0.07 * n.y + 0.2 * square(n.y)) * exp(-abs(half(d) - 1.05) * 0.78);
        half highlight = max(0.0, -half(v.y)) * 0.18;
        rgb = light > 0.5 ? mix(rgb, half3(0.87, 0.875, 0.89), 0.83) : mix(rgb, half3(1.0), 0.125);
        return half4(mix(rgb, half3(1.0), min(1.0, specular + highlight)), 1.0);
    }
    half edge = 0.2;
    if (d < 26.0) {
        half depth = half(d) * (1.0 + 0.3 * light);
        half ny4 = fourth(n.y);
        half glint = (0.4 * clamp(2.28 - depth, 0.0, 1.65) + 0.29 * exp(-depth / 4.2)) * ny4;
        glint *= 0.84 - 0.16 * light;
        half graze = 0.04 * max(0.0, 1.0 - abs(depth - 1.5)) * (1.0 - square(n.y));
        half shade = elongation * max(0.0, 1.45 - depth) * (1.0 - ny4);
        edge = clamp(0.2 * (1.0 - shade) + 0.8 * (glint + graze) * min(1.0, depth + 0.5), 0.0, 1.0);
    }
    half3 rgb = lift(composite(samplePoint, edge));
    if (light > 0.5 && d < 12.0) {
        half inset = 1.0 - half(d) / 12.0;
        rgb = mix(rgb, half3(0.161, 0.224, 0.369), 0.052 * square(inset));
        rgb = mix(rgb, half3(1.0), max(0.0, edge - 0.2) * 1.45);
    }
    return half4(rgb, 1.0);
}
"""
