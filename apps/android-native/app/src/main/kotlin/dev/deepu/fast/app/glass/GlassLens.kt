package dev.deepu.fast.app.glass

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color

enum class GlassStyle(
  internal val blurDp: Float,
  internal val refraction: Float,
  internal val dispersion: Float,
  internal val panel: Boolean = false,
) {
  Control(6f, 0.62f, 0.38f),
  Composer(14f, 0.55f, 0.30f),
  Panel(12f, 0.38f, 0.20f, true),
  TitlePanel(10f, 0.42f, 0.22f, true),
  QuietFrost(5f, 0f, 0f);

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

  internal fun tint(dark: Boolean) = when {
    panel && dark -> Color(0xFF232429).copy(alpha = 0.64f)
    panel -> Color(0xFFFCFDFF).copy(alpha = 0.67f)
    dark -> Color(0xFF45424B).copy(alpha = 0.38f)
    else -> Color(0xFFF8FBFF).copy(alpha = 0.35f)
  }
}

@RequiresApi(31)
internal fun frostedEffect(blur: RenderEffect, style: GlassStyle, dark: Boolean): RenderEffect {
  val tint = style.tint(dark)
  val amount = if (style.panel) 0.22f else 0.32f
  val matrix = ColorMatrix().apply {
    setSaturation(style.saturation(dark))
    for (row in 0..2) {
      val start = row * 5
      for (i in start..start + 2) array[i] *= amount
      val channel = when (row) {
        0 -> tint.red
        1 -> tint.green
        else -> tint.blue
      }
      array[start + 4] = 255f * if (dark) channel * 0.24f else channel * (1f - amount)
    }
  }
  return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), blur)
}

@RequiresApi(33)
internal object GlassLens {
  private val shader by lazy { runCatching { RuntimeShader(GlassShader) }.getOrNull() }
  val available get() = shader != null

  @Synchronized
  fun effect(
    blur: RenderEffect,
    size: Size,
    radius: Float,
    padding: Float,
    dp: Float,
    style: GlassStyle,
    dark: Boolean,
    sheet: Boolean,
  ): RenderEffect? {
    val lens = shader ?: return null
    lens.setFloatUniform("resolution", size.width, size.height)
    lens.setFloatUniform("cornerRadius", radius)
    lens.setFloatUniform("padding", padding)
    lens.setFloatUniform("dp", dp)
    lens.setFloatUniform("sheet", if (sheet) 1f else 0f)
    lens.setFloatUniform("panel", if (style.panel) 1f else 0f)
    lens.setFloatUniform("dark", if (dark) 1f else 0f)
    lens.setFloatUniform("strength", style.refraction)
    lens.setFloatUniform("dispersion", style.dispersion)
    lens.setFloatUniform("saturation", style.saturation(dark))
    lens.setFloatUniform("brightness", style.brightness(dark))
    lens.setFloatUniform("contrast", style.contrast(dark))
    return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(lens, "backdrop"), blur)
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
uniform float strength;
uniform float dispersion;
uniform float saturation;
uniform float brightness;
uniform float contrast;

float3 sampleRgb(float2 coord) {
    float2 safe = clamp(coord, float2(0.5), resolution + 2.0 * padding - 0.5);
    half4 raw = backdrop.eval(safe);
    return clamp(float3(raw.rgb) / max(float(raw.a), 0.0001), 0.0, 1.0);
}

float square(float x) { return x * x; }

half4 main(float2 fragCoord) {
    float2 halfSize = resolution * 0.5;
    float2 p = fragCoord - padding - halfSize;
    float r = cornerRadius;
    if (sheet > 0.5 && p.y > 0.0) r = 0.0;
    float2 q = abs(p) - halfSize + r;
    float2 outside = max(q, float2(0.0));
    float distanceToCorner = length(outside);
    float sdf = distanceToCorner + min(max(q.x, q.y), 0.0) - r;
    if (sdf > 1.0) return half4(0.0);

    float depth = max(-sdf, 0.0);
    float band = panel > 0.5 ? min(cornerRadius, 20.0 * dp)
                             : min(resolution.y * 0.32, cornerRadius * 0.82);
    float3 rgb;
    float edge = 0.2;
    float shadow = 0.0;
    if (depth < band && (sheet < 0.5 || p.y <= 0.0 || q.x > q.y)) {
        float diag = clamp(0.5 * (q.x - q.y) + 0.5, 0.0, 1.0);
        float2 grad = sign(p) * (distanceToCorner > 0.0
            ? outside / max(distanceToCorner, 0.0001)
            : normalize(float2(diag, 1.0 - diag)));
        float z = depth / band;
        float t = 1.0 - z;
        float t2 = t * t;
        float slope = t2 / sqrt(max(1.0 - 0.84 * t2, 0.16));
        float3 normal = normalize(float3(grad * slope, 1.0));
        float eta = 0.675;
        float nz = normal.z;
        float cosT = sqrt(max(1.0 - eta * eta * (1.0 - nz * nz), 0.001));
        float k = eta * nz - cosT;
        float2 ray = k * normal.xy / max(abs(-eta + k * nz), 0.25);
        float2 bend = ray * band * strength * (panel > 0.5 ? t : t2);
        float split = dispersion * 0.28 * t2;
        rgb = sampleRgb(fragCoord + bend);
        if (split > 0.002) {
            rgb.r = sampleRgb(fragCoord + bend * (1.0 - split)).r;
            rgb.b = sampleRgb(fragCoord + bend * (1.0 + split)).b;
        }

        float fresnel = square(1.0 - nz);
        float d = depth * 2.0 / dp;
        if (panel > 0.5) {
            float light = 0.07 + 0.93 * square(square(dot(grad, float2(0.16, 0.987))));
            float specular = exp(-square((d - 0.72) / 1.08));
            float bloom = exp(-7.0 * z);
            float occlusion = exp(-square((z - 0.29) / 0.25));
            edge += (107.0 * light * specular + (12.0 + 38.0 * light) * bloom - 5.0 * occlusion) / 255.0;
        } else {
            float highlight = 0.4 * clamp(2.28 - d, 0.0, 1.65) + 0.29 * exp(-d / 4.2);
            float glint = highlight * square(square(grad.y));
            float grazing = max(0.0, 1.0 - abs(d - 1.5)) * (1.0 - square(grad.y)) * 0.04;
            edge += 0.8 * (glint + grazing) * min(1.0, d + 0.5);
        }
        edge += 0.12 * fresnel;
        shadow = (1.0 - dark) * 0.14 * (1.0 - abs(grad.y)) * exp(-d);
    } else {
        rgb = sampleRgb(fragCoord);
    }

    float3 weights = float3(0.2126, 0.7152, 0.0722);
    float luma = dot(rgb, weights);
    rgb = clamp(float3(luma) + (rgb - luma) * saturation, 0.0, 1.0);
    rgb = mix(1.0 - (1.0 - rgb) * brightness, rgb * brightness, dark);
    rgb = (rgb - 0.5) * contrast + 0.5;
    luma = dot(rgb, weights);
    float overKnee = max(luma - 0.16, 0.0);
    float compressed = min(luma, 0.16) + 0.18 * overKnee / (overKnee + 0.36);
    float target = mix(0.56 + 0.44 * luma, compressed, dark);
    float headroom = min(1.0, 2.0 * min(target, 1.0 - target) + 0.35);
    rgb = clamp(float3(target) + (rgb - luma) * headroom, 0.0, 1.0);
    rgb = (0.61 * edge + 0.55) * rgb + (0.478 * edge + 0.016);
    rgb *= mix(1.32, 1.0, dark);
    rgb = mix(rgb, mix(float3(1.0), float3(0.145, 0.145, 0.153), dark), 0.15);
    rgb = mix(rgb, float3(0.38, 0.44, 0.54), shadow);
    float maxChannel = max(max(rgb.r, rgb.g), rgb.b);
    float minChannel = min(min(rgb.r, rgb.g), rgb.b);
    float rim = smoothstep(0.21, 0.48, edge);
    if (dark > 0.5) {
        rgb *= min(1.0, mix(0.39, 1.0, rim) / max(maxChannel, 0.0001));
    } else {
        rgb += max(0.68 - minChannel, 0.0);
    }
    return half4(half3(clamp(rgb, 0.0, 1.0)), 1.0);
}
"""
