package dev.deepu.fast.app.glass

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

enum class GlassStyle(internal val sigmaDp: Float, internal val panel: Boolean = false) {
  Control(6f),
  Composer(14f),
  Panel(12f, true),
  TitlePanel(10f, true),
  QuietFrost(5f);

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

@RequiresApi(31)
internal fun GlassStyle.filteredBackdrop(density: Float, dark: Boolean): RenderEffect {
  val radius = radiusForSigma(sigmaDp * density)
  val blur = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
  val filtered = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(colorMatrix(dark)), blur)
  val c = contrast(dark)
  if (c == 1f) return filtered
  val matrix = ColorMatrix().apply {
    setScale(c, c, c, 1f)
    for (row in 0..2) array[5 * row + 4] = 127.5f * (1f - c)
  }
  return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), filtered)
}

@RequiresApi(33)
internal object GlassLens {
  private val runtime by lazy {
    try {
      RuntimeShader(GlassShader)
    } catch (_: IllegalArgumentException) {
      null
    }
  }

  val available get() = runtime != null

  @Synchronized
  fun effect(
    filtered: RenderEffect,
    size: Size,
    radius: Float,
    padding: Float,
    density: Float,
    style: GlassStyle,
    dark: Boolean,
    sheet: Boolean,
    stretch: Boolean,
  ): RenderEffect {
    val shader = checkNotNull(runtime)
    shader.setFloatUniform("resolution", size.width, size.height)
    shader.setFloatUniform("cornerRadius", radius)
    shader.setFloatUniform("padding", padding)
    shader.setFloatUniform("dp", density)
    shader.setFloatUniform("sheet", if (sheet) 1f else 0f)
    shader.setFloatUniform("panel", if (style.panel) 1f else 0f)
    shader.setFloatUniform("dark", if (dark) 1f else 0f)
    shader.setFloatUniform("stretch", if (stretch) 1f else 0f)
    return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "backdrop"), filtered)
  }
}

internal const val GlassShader = """
uniform shader backdrop;
uniform float2 resolution;
uniform float cornerRadius;
uniform float padding;
uniform float dp;
uniform float sheet;
uniform float panel;
uniform float dark;
uniform float stretch;

float square(float x) { return x * x; }
float fourth(float x) { return square(square(x)); }

half4 main(float2 fragCoord) {
    float2 p = (fragCoord - padding) * (2.0 / dp);
    float2 extent = resolution * (2.0 / dp);
    if (any(lessThan(p, float2(-2.0))) || any(greaterThan(p, extent + 2.0))) return half4(0.0);
    float r = max(0.001, cornerRadius * (2.0 / dp));
    float h = extent.y;
    if (stretch > 0.5 && extent.x > h + 2.0) {
        float cap = h * 0.5;
        float span = extent.x - h;
        p.x -= clamp((p.x - cap) / span, 0.0, 1.0) * (span - 2.0);
        extent.x = h + 2.0;
    }
    float2 end = extent - r;
    if (sheet > 0.5) end.y = extent.y;
    float2 delta = p - clamp(p, float2(r), end);
    float2 rg = float2(128.0);
    float edge = 0.2;
    float displacement;
    if (panel > 0.5) {
        displacement = min(2.5 * r, 132.0);
        float band = min(r, 40.0);
        float2 n = sign(delta);
        float d = r - max(abs(delta.x), abs(delta.y));
        if (delta.x != 0.0 && delta.y != 0.0) {
            float2 a = abs(delta) / r;
            float power = 2.639016;
            float dist = pow(pow(a.x, power) + pow(a.y, power), 1.0 / power);
            if (dist > 1.0 + 2.0 / r) return half4(0.0);
            float2 grad = pow(a / dist, float2(power - 1.0));
            float slope = length(grad);
            n *= grad / slope;
            d = r * (1.0 - dist) / slope;
        }
        if (d < band) {
            float z = clamp(d / band, 0.0, 1.0);
            float t = 1.0 - z;
            rg -= 126.0 * n * t * t * t;
            float light = 0.07 + 0.93 * fourth(dot(n, float2(0.16, 0.987)));
            edge = (51.0 + 107.0 * light * exp(-square((d - 0.72) / 1.08))
                + (12.0 + 38.0 * light) * exp(-7.0 * z)
                - 5.0 * exp(-square((z - 0.29) / 0.25))) / 255.0;
        }
    } else {
        displacement = min(0.95 * h, 2.44 * r);
        float elongation = clamp((extent.x - h) / h, 0.0, 1.0);
        float shoulder = elongation * max(0.0, 10.0 * r / h - 4.0) * r / 48.0;
        float join = abs(min(p.x, extent.x - p.x) - r) / r;
        float roll = shoulder * square(max(0.0, 1.0 - join * 1.8));
        float dist = length(delta);
        float d = max(0.0, r - dist - roll);
        float2 n = delta / max(1.0, dist);
        float t = clamp(1.0 - d / min(0.32 * h, 0.82 * r), 0.0, 1.0);
        rg -= 127.0 * n * fourth(t);
        float glint = (0.4 * clamp(2.28 - d, 0.0, 1.65) + 0.29 * exp(-d / 4.2)) * fourth(n.y);
        float graze = 0.04 * max(0.0, 1.0 - abs(d - 1.5)) * (1.0 - square(n.y));
        float shade = elongation * max(0.0, 1.45 - d) * (1.0 - fourth(n.y));
        edge = clamp(0.2 * (1.0 - shade) + 0.8 * (glint + graze) * min(1.0, d + 0.5), 0.0, 1.0);
    }
    float2 safe = clamp(fragCoord + dp * displacement * (rg / 255.0 - 0.5),
                        float2(0.5), resolution + 2.0 * padding - 0.5);
    float3 c = float3(backdrop.eval(safe).rgb);
    float3 rgb = clamp(0.61 * c * edge + 0.478 * c + 0.55 * edge + 0.016, 0.0, 1.0);
    if (dark < 0.5) rgb = min(rgb * 1.32, float3(1.0));
    float3 tint = dark > 0.5 ? float3(37.0, 37.0, 39.0) / 255.0 : float3(1.0);
    return half4(half3(mix(rgb, tint, 0.15)), 1.0);
}
"""
