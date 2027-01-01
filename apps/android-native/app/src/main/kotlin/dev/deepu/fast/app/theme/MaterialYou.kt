package dev.deepu.fast.app.theme

import android.R.color
import android.content.Context
import android.content.res.Resources
import android.os.Build
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

enum class ThemeMode { System, Light, Dark }
enum class ThemePalette(val label: String) {
  Default("T3 Code"),
  MaterialYou("Material You"),
  Neutral("T3 Chat"),
  Ocean("Ocean Blue"),
  Grove("Emerald"),
  Ember("Amber"),
  Iris("Violet"),
}
enum class FontChoice { DMSans, System }

internal fun FastColors.withPalette(palette: ThemePalette, context: Context): FastColors {
  val accent = when (palette) {
    ThemePalette.Default -> return this
    ThemePalette.MaterialYou -> return materialYou(context::getColor)
    ThemePalette.Neutral -> {
      val canvas = if (isDark) Color(0xFF211522) else Color(0xFFFBF3FA)
      val panel = if (isDark) Color(0xFF302030) else Color(0xFFFFFBFE)
      val rose = if (isDark) Color(0xFFFF90C9) else Color(0xFFB7377A)
      return copy(
        screen = canvas, groupedBackground = canvas, composerPanel = canvas,
        card = panel, groupedCard = panel, composerSurface = panel, control = panel,
        foregroundTertiary = foregroundMuted,
      ).accented(rose, if (isDark) canvas else Color.White)
    }
    ThemePalette.Grove -> if (isDark) Color(0xFF68DCAB) else Color(0xFF006B49)
    ThemePalette.Ocean -> if (isDark) Color(0xFF72D4EF) else Color(0xFF00647E)
    ThemePalette.Ember -> if (isDark) Color(0xFFFFC45B) else Color(0xFF8F5000)
    ThemePalette.Iris -> if (isDark) Color(0xFFC3ACFF) else Color(0xFF6237BD)
  }
  return accented(accent, if (isDark) screen else Color.White)
}

private fun FastColors.accented(accent: Color, onAccent: Color) = copy(
  primary = accent,
  primaryText = accent,
  primaryForeground = onAccent,
  mdLink = accent,
  focus = accent,
  userBubble = accent.copy(alpha = 0.12f).compositeOver(screen),
)

internal fun FastColors.materialYou(getColor: (Int) -> Int): FastColors {
  if (Build.VERSION.SDK_INT < 31) return this
  fun tone(dark: Int, light: Int) = Color(getColor(if (isDark) dark else light))
  return try {
    val accent = tone(color.system_accent1_200, color.system_accent1_700)
    val onAccent = tone(color.system_accent1_800, color.system_accent1_0)
    val surface = tone(color.system_neutral1_900, color.system_neutral1_10)
    val text = tone(color.system_neutral1_50, color.system_neutral1_900)
    val muted = tone(color.system_neutral2_200, color.system_neutral2_700)
    val outline = tone(color.system_neutral2_400, color.system_neutral2_500)
    if (!text.readableOn(surface) || !muted.readableOn(surface) || !accent.readableOn(surface) ||
      !onAccent.readableOn(accent) || outline == surface) return this
    fun layer(alpha: Float) = text.copy(alpha = alpha).compositeOver(surface)
    val panel = layer(0.045f)
    val group = layer(0.075f)
    if (!text.readableOn(group) || !accent.readableOn(group) || !muted.readableOn(group)) return this
    val border = outline.copy(alpha = 0.46f).compositeOver(surface)
    copy(
      screen = surface, headerForeground = text, card = panel, groupedCard = group, cardAlt = layer(0.13f),
      groupedBackground = surface, surfaceTertiary = layer(0.18f), control = group, glassMuted = layer(0.77f),
      foreground = text, foregroundMuted = muted, foregroundTertiary = muted, icon = text, iconMuted = muted,
      border = border, borderSubtle = layer(0.11f), separator = layer(0.09f), subtle = panel,
      composerPanel = surface, composerSurface = group, composerBorder = border, placeholder = muted,
      secondary = group, secondaryForeground = text, secondaryBorder = border, floatingFill = group.copy(alpha = 0.95f),
      userBubbleForeground = text, userBubbleForegroundMuted = muted,
      mdBody = text, mdStrong = text, mdRule = border, mdCodeBg = panel, mdCodeText = text,
    ).accented(accent, onAccent)
  } catch (_: Resources.NotFoundException) {
    this
  }
}

private fun Color.readableOn(background: Color): Boolean {
  val foreground = luminance() + 0.05f
  val surface = background.luminance() + 0.05f
  return maxOf(foreground, surface) >= 4.5f * minOf(foreground, surface)
}
