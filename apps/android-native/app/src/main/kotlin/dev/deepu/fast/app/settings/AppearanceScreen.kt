package dev.deepu.fast.app.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.app.theme.withPalette
import dev.deepu.fast.app.ui.Dot
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedRow

@Composable
internal fun AppearanceScreen(appearance: AppearanceState, onChange: ((AppearanceState) -> AppearanceState) -> Unit, onBack: () -> Unit) {
  val colors = Fast.colors
  val gutter = Fast.space.gutter
  val inset = Modifier.padding(horizontal = gutter)
  val pinPreview = LocalConfiguration.current.screenHeightDp >= 480
  SettingsPage("Appearance", null, onBack) {
    if (pinPreview) stickyHeader(key = "preview", contentType = "preview") { AppearancePreview() }
    else item(key = "preview", contentType = "preview") { AppearancePreview() }
    item(key = "theme", contentType = "theme") {
      SettingsCard(inset, header = "Color scheme") {
        ChoiceRows(ThemeMode.entries, appearance.mode, label = { it.label }) { value -> onChange { it.copy(mode = value) } }
      }
    }
    item(key = "glass", contentType = "glass") {
      GroupedCard(Modifier.padding(gutter)) {
        SwitchRow("Liquid Glass", appearance.liquidGlass, subtitle = "Use translucent controls.") { value -> onChange { it.copy(liquidGlass = value) } }
      }
    }
    item(key = "accent", contentType = "accent") {
      val base = if (colors.isDark) DarkTheme.colors else LightTheme.colors
      val context = LocalContext.current
      val config = LocalConfiguration.current
      val palettes = remember { ThemePalette.entries.filter { it != ThemePalette.MaterialYou || Build.VERSION.SDK_INT >= 31 } }
      SettingsCard(inset, header = "Themes") {
        ChoiceRows(
          palettes, appearance.palette, label = { it.label },
          leading = { palette ->
            val color = remember(base, palette, context, config) { base.withPalette(palette, context).primaryText }
            Dot(color, Fast.size.iconSmall)
          },
        ) { value -> onChange { it.copy(palette = value) } }
      }
    }
    item(key = "font", contentType = "font") {
      SettingsCard(Modifier.padding(gutter), header = "Font") {
        ChoiceRows(FontChoice.entries, appearance.font, label = { if (it == FontChoice.DMSans) "DM Sans" else "System Sans" }) { value -> onChange { it.copy(font = value) } }
      }
    }
    item(key = "size", contentType = "size") {
      SettingsCard(inset, header = "Text size") {
        ChoiceRows(TextSize.entries, appearance.textSize, label = { it.label }) { value -> onChange { it.copy(textSize = value) } }
      }
    }
  }
}

@Composable
private fun AppearancePreview() {
  val colors = Fast.colors
  SettingsCard(Modifier.background(colors.screen).padding(Fast.space.gutter), header = "Preview") {
    GroupedRow(
      "Ready for review",
      subtitle = "All checks passed.",
      leading = { Icon(Glyphs.CheckCircle, colors.primaryText, Fast.size.icon) },
    )
  }
}

internal val ThemeMode.label get() = when (this) {
  ThemeMode.System -> "System"
  ThemeMode.Light -> "Light"
  ThemeMode.Dark -> "Dark"
}

internal val TextSize.label get() = when (this) {
  TextSize.Compact -> "Compact"
  TextSize.Default -> "Default"
  TextSize.Large -> "Large"
}
