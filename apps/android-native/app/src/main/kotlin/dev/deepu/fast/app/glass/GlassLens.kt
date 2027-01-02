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
import kotlin.math.pow

enum class GlassStyle(internal val sigmaDp: Float, internal val panel: Boolean = false) {
  Control(6f),
  Thumb(1.6f),
  Composer(14f),
  Panel(12f, true),
  TitlePanel(10f, true),
  QuietFrost(5f);

  internal val sampleScale get() = if (sigmaDp >= 10f) 0.25f else 0.5f

  internal fun saturation(dark: Boolean) = when (this) {
    Panel, TitlePanel -> if (dark) 1.9f else 1.8f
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

  internal fun filteredColorMatrix(dark: Boolean, refractive: Boolean): ColorMatrix {
    val matrix = colorMatrix(dark)
    val c = contrast(dark)
    if (c != 1f || !refractive) {
      val gain = if (!refractive && !dark) 1.32f else 1f
      val slope = if (refractive) c else 0.6f * c * gain
      val bias = if (refractive) 0.5f * (1f - c) else (0.3f * (1f - c) + 0.126f) * gain
      matrix.postConcat(ColorMatrix().apply {
        setScale(slope, slope, slope, 1f)
        for (row in 0..2) array[5 * row + 4] = 255f * bias
      })
    }
    return matrix
  }

  internal fun filteredSolidColor(color: Color, dark: Boolean, refractive: Boolean): Color {
    val m = filteredColorMatrix(dark, refractive).array
    val r = color.red * 255f
    val g = color.green * 255f
    val b = color.blue * 255f
    val a = color.alpha * 255f
    return Color(
      red = ((m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4]) / 255f).coerceIn(0f, 1f),
      green = ((m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9]) / 255f).coerceIn(0f, 1f),
      blue = ((m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14]) / 255f).coerceIn(0f, 1f),
      alpha = ((m[15] * r + m[16] * g + m[17] * b + m[18] * a + m[19]) / 255f).coerceIn(0f, 1f),
    )
  }
}

internal fun radiusForSigma(sigmaPx: Float) = ((sigmaPx - 0.5f) / 0.57735f).coerceAtLeast(0f)

private data class FilterKey(val style: GlassStyle, val density: Float, val dark: Boolean, val refractive: Boolean)

private data class LensKey(
  val width: Float,
  val height: Float,
  val radius: Float,
  val density: Float,
  val style: GlassStyle,
  val dark: Boolean,
  val sheet: Boolean,
  val stretch: Boolean,
)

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
  return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(filteredColorMatrix(dark, refractive)), blur)
}

private class UniformScratch {
  val f1 = FloatArray(1)
  val f2 = FloatArray(2)
  val f3 = FloatArray(3)
}

@RequiresApi(33)
internal object GlassLens {
  private val shaders by lazy {
    glassOperation(GlassTier.Tier3Refractive) {
      RuntimeShader(PillShader) to RuntimeShader(PanelShader)
    }
  }
  private val effects = LruCache<LensKey, RenderEffect>(48)
  private val scratch = ThreadLocal.withInitial(::UniformScratch)

  private fun RuntimeShader.set1(name: String, a: Float, s: UniformScratch) {
    s.f1[0] = a
    setFloatUniform(name, s.f1)
  }

  private fun RuntimeShader.set2(name: String, a: Float, b: Float, s: UniformScratch) {
    s.f2[0] = a
    s.f2[1] = b
    setFloatUniform(name, s.f2)
  }

  private fun RuntimeShader.set3(name: String, a: Float, b: Float, c: Float, s: UniformScratch) {
    s.f3[0] = a
    s.f3[1] = b
    s.f3[2] = c
    setFloatUniform(name, s.f3)
  }

  fun prewarm() = shaders != null

  @Synchronized
  fun effect(
    size: Size,
    radius: Float,
    density: Float,
    style: GlassStyle,
    dark: Boolean,
    sheet: Boolean,
    stretch: Boolean,
  ): RenderEffect? = glassOperation(GlassTier.Tier3Refractive) {
    val key = LensKey(size.width, size.height, radius, density, style, dark, sheet, stretch)
    effects.get(key)?.let { return@glassOperation it }
    val pair = checkNotNull(shaders)
    val shader = if (style.panel) pair.second else pair.first
    configure(shader, size, radius, density, style, dark, stretch, sheet)
    RenderEffect.createRuntimeShaderEffect(shader, "backdrop").also { effects.put(key, it) }
  }

  fun configure(
    shader: RuntimeShader,
    size: Size,
    radius: Float,
    density: Float,
    style: GlassStyle,
    dark: Boolean,
    stretch: Boolean,
    sheet: Boolean = false,
  ) {
    val invDp2 = 2f / density
    val width = size.width * invDp2
    val h = size.height * invDp2
    val r = maxOf(0.001f, radius * invDp2)
    val span = if (!style.panel && stretch && width > h + 2f) width - h else 0f
    val w = if (span > 0f) h + 2f else width
    val band = if (style.panel) minOf(r, 40f) else minOf(0.32f * h, 0.82f * r)
    val displacement = density * if (style.panel) minOf(2.5f * r, 132f) else minOf(0.95f * h, 2.44f * r)
    val gain = if (dark) 0.85f else 1.32f * 0.85f
    val ktR = if (dark) 37f * 0.15f / 255f else 0.15f
    val ktG = if (dark) 37f * 0.15f / 255f else 0.15f
    val ktB = if (dark) 39f * 0.15f / 255f else 0.15f
    val u = scratch.get()!!
    shader.set2("resolution", size.width, size.height, u)
    shader.set2("extent", w, h, u)
    shader.set1("invDp2", invDp2, u)
    shader.set1("r", r, u)
    shader.set1("invR", 1f / r, u)
    shader.set1("invBand", 1f / band, u)
    shader.set1("interiorBias", displacement / 510f, u)
    shader.set1("bend", displacement * (if (style.panel) 126f else 127f) / 255f, u)
    shader.set1("c0", 0.478f * gain, u)
    shader.set1("c1", 0.61f * gain, u)
    shader.set3("b0", 0.016f * gain + ktR, 0.016f * gain + ktG, 0.016f * gain + ktB, u)
    shader.set1("b1", 0.55f * gain, u)
    shader.set3("cap", 0.85f + ktR, 0.85f + ktG, 0.85f + ktB, u)
    shader.set1("interiorScale", 0.6f * gain, u)
    shader.set3("interiorAdd", 0.126f * gain + ktR, 0.126f * gain + ktG, 0.126f * gain + ktB, u)
    if (style.panel) {
      val innerCorner = maxOf(0f, (r - band) / r)
      val maxDist = 1.0 + 2.0 / r.toDouble()
      shader.set1("band", band, u)
      shader.set1("sheet", if (sheet) 1f else 0f, u)
      shader.set1("innerCorner2", innerCorner * innerCorner, u)
      shader.set1("maxS", maxDist.pow(2.639016).toFloat(), u)
      shader.set1("depthScale", if (dark) 1f else 1.35f, u)
      shader.set1("rimScale", (if (dark) 1f else 0.58f) / 255f, u)
    } else {
      val elongation = ((w - h) / h).coerceIn(0f, 1f)
      val shoulder = elongation * maxOf(0f, 10f * r / h - 4f) * r / 48f
      val flatDepth = r - shoulder - maxOf(26f, band)
      shader.set1("light", if (dark) 0f else 1f, u)
      shader.set1("elongation", elongation, u)
      shader.set1("shoulder", shoulder, u)
      shader.set1("flatDepth", flatDepth, u)
      shader.set1("flatDepth2", if (flatDepth > 0f) flatDepth * flatDepth else -1f, u)
      shader.set1("halfSpan", span / 2f, u)
      shader.set1("compression", if (span > 0f) 1f - 2f / span else 0f, u)
      shader.set1("thumb", if (style == GlassStyle.Thumb) 1f else 0f, u)
      shader.set1("depthScale", if (dark) 1f else 1.3f, u)
      shader.set1("glintScale", if (dark) 0.84f else 0.68f, u)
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
uniform half c0;
uniform half c1;
uniform half3 b0;
uniform half b1;
uniform half3 cap;
uniform half interiorScale;
uniform half3 interiorAdd;

half square(half x) { return x * x; }
half fourth(half x) { return square(square(x)); }

half3 composite(float2 samplePoint, half edge) {
    float2 safe = clamp(samplePoint, float2(0.5), resolution - 0.5);
    half3 c = backdrop.eval(safe).rgb;
    return min(c * (c0 + c1 * edge) + (b0 + b1 * edge), cap);
}

half3 interior(float2 fragCoord) {
    half3 c = backdrop.eval(fragCoord + interiorBias).rgb;
    return c * interiorScale + interiorAdd;
}
"""

internal const val PanelShader = LensCommon + """
uniform float band;
uniform float sheet;
uniform float innerCorner2;
uniform float maxS;
uniform half depthScale;
uniform half rimScale;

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
        if (dot(a, a) <= innerCorner2) return half4(interior(fragCoord), 1.0);
        const float power = 2.639016;
        float2 ap = pow(a, float2(power));
        float s = ap.x + ap.y;
        if (s > maxS) return half4(0.0);
        float dist = pow(s, 1.0 / power);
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
    half depth = half(d) * depthScale;
    half tight = depth < 4.5 ? 107.0 * illumination * exp2(-square((depth - 0.72) / 1.08) * 1.44269504) : 0.0;
    half rim = tight
        + (12.0 + 38.0 * illumination) * exp2(-10.0988653 * half(z))
        - 5.0 * exp2(-square((half(z) - 0.29) * 4.0) * 1.44269504);
    half edge = 0.2 + rim * rimScale;
    return half4(composite(samplePoint, edge), 1.0);
}
"""

internal const val PillShader = LensCommon + """
uniform half light;
uniform float halfSpan;
uniform float compression;
uniform float shoulder;
uniform float flatDepth;
uniform float flatDepth2;
uniform half elongation;
uniform half thumb;
uniform half depthScale;
uniform half glintScale;

half3 lift(half3 rgb) {
    if (light < 0.5) return rgb;
    half luma = dot(rgb, half3(0.2126, 0.7152, 0.0722));
    return mix(rgb, half3(1.0), 0.76 * (1.0 - luma * luma * luma));
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord * invDp2;
    if (halfSpan > 0.0) {
        float offset = p.x - (extent.y * 0.5 + halfSpan);
        float absOffset = abs(offset);
        if (absOffset < halfSpan) {
            float u = halfSpan - absOffset;
            p.x = extent.x * 0.5 + sign(offset) * (1.0 - u / (1.0 + u * compression));
        } else {
            p.x = extent.x * 0.5 + sign(offset) * (1.0 + absOffset - halfSpan);
        }
    }
    float2 delta = p - clamp(p, float2(r), extent - r);
    if (flatDepth2 >= 0.0 && dot(delta, delta) <= flatDepth2) {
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
        half specular = (0.67 - 0.12 * n.x - 0.07 * n.y + 0.2 * square(n.y)) * exp2(-abs(half(d) - 1.05) * 1.1253021);
        half highlight = max(0.0, -half(v.y)) * 0.18;
        rgb = light > 0.5 ? mix(rgb, half3(0.87, 0.875, 0.89), 0.83) : mix(rgb, half3(1.0), 0.125);
        return half4(mix(rgb, half3(1.0), min(1.0, specular + highlight)), 1.0);
    }
    half edge = 0.2;
    if (d < 26.0) {
        half depth = half(d) * depthScale;
        half ny4 = fourth(n.y);
        half glint = (0.4 * clamp(2.28 - depth, 0.0, 1.65) + 0.29 * exp2(depth * -0.3434988)) * ny4 * glintScale;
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
