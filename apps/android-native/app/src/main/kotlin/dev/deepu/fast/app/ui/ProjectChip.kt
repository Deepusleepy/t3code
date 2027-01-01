package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.theme.Fast
import java.text.Normalizer

private val chipShape = RoundedCornerShape(25)

private val hues = intArrayOf(
  0x6B7280, 0xEF4444, 0xF97316, 0xF59E0B, 0xEAB308, 0x84CC16,
  0x22C55E, 0x10B981, 0x14B8A6, 0x06B6D4, 0x0EA5E9, 0x3B82F6,
  0x6366F1, 0x8B5CF6, 0xA855F7, 0xD946EF, 0xEC4899, 0xF43F5E,
)

internal fun projectMonogramColor(title: String): Color {
  val seed = Normalizer.normalize(title, Normalizer.Form.NFKC).trim().lowercase().ifEmpty { "project" }
  var index = 0
  var offset = 0
  while (offset < seed.length) {
    val point = seed.codePointAt(offset)
    index = (31 * index + point) % hues.size
    offset += Character.charCount(point)
  }
  return Color(hues[index] or 0xFF000000.toInt())
}

internal fun projectMonogramInk(color: Color, dark: Boolean): Color = when {
  !dark -> lerp(color, Color.Black, if (color.luminance() > 0.35f) 0.4f else 0.35f)
  color.luminance() < 0.3f -> lerp(color, Color.White, 0.27f)
  else -> color
}

@Composable
fun ProjectChip(title: String, modifier: Modifier = Modifier, size: Dp = 20.dp) {
  val color = remember(title) { projectMonogramColor(title) }
  val dark = Fast.colors.isDark
  val ink = remember(color, dark) { projectMonogramInk(color, dark) }
  val initial = remember(title) {
    title.trim().split('-', '_', ' ', '.', '/').asSequence().filter { it.isNotBlank() }.take(2)
      .joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)) }.uppercase().ifEmpty { "?" }
  }
  val base = Fast.type.microBadge
  val style = remember(base, size, initial.length) {
    base.copy(fontSize = (size.value * if (initial.length > 1) 0.45f else 0.58f).sp, lineHeight = (size.value * 0.7f).sp)
  }
  Box(
    modifier.size(size).background(color.copy(alpha = 0.15f), chipShape),
    contentAlignment = Alignment.Center,
  ) {
    Txt(initial, style, ink, maxLines = 1)
  }
}
