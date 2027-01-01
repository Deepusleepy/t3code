package dev.deepu.fast.app.settings

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.DrawScope
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.Txt

@Composable
internal fun AppearanceScreen(appearance: AppearanceState, onChange: ((AppearanceState) -> AppearanceState) -> Unit, onBack: () -> Unit) {
  val inset = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)
  val palettes = remember {
    ThemePalette.entries.filter { it != ThemePalette.MaterialYou || Build.VERSION.SDK_INT >= 31 }.chunked(2)
  }
  SettingsPage("Appearance", null, onBack) {
    item("scheme", "scheme") {
      SettingsCard(inset, "Color scheme") {
        Row(Modifier.selectableGroup().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          for (mode in ThemeMode.entries) {
            ChoiceTile(mode.label, appearance.mode == mode, { onChange { it.copy(mode = mode) } }) {
              SchemeSample(mode)
            }
          }
        }
      }
    }
    item("glass", "glass") {
      SettingsGroupCard(inset) {
        SwitchRow("Liquid Glass", appearance.liquidGlass) { enabled -> onChange { it.copy(liquidGlass = enabled) } }
      }
    }
    item("themes", "themes") {
      SettingsCard(inset, "Themes") {
        Column(Modifier.selectableGroup().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          for (pair in palettes) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (palette in pair) {
              val active = palette == appearance.palette
              ChoiceTile(if (palette == ThemePalette.Default) "T3 Code" else palette.label, active,
                { onChange { it.copy(palette = palette) } }) {
                Row(Modifier.height(64.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                  val context = LocalContext.current
                  for (theme in listOf(LightTheme, DarkTheme)) {
                    val colors = remember(theme, palette, context) { theme.colors.withPalette(palette, context) }
                    val ring = if (active) Modifier.border(1.dp, Fast.colors.separator, CircleShape) else Modifier
                    Spacer(ring.size(44.dp).padding(5.dp)
                      .background(Brush.linearGradient(listOf(colors.primaryText, colors.screen)), CircleShape))
                  }
                }
              }
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
          }
        }
      }
    }
    item("font", "choice") {
      SettingsCard(inset, "Font") {
        ChoiceRows(FontChoice.entries, appearance.font, label = { if (it == FontChoice.DMSans) "DM Sans" else "System Sans" }) { value ->
          onChange { it.copy(font = value) }
        }
      }
    }
    item("size", "choice") {
      SettingsCard(inset, "Text size") {
        ChoiceRows(TextSize.entries, appearance.textSize, label = { it.label }) { value -> onChange { it.copy(textSize = value) } }
        SettingDivider()
        SettingRow("Ready for review", subtitle = "All checks passed.", leading = { Icon(Glyphs.CheckCircle, Fast.colors.primaryText, 20.dp) })
      }
    }
  }
}

@Composable
private fun RowScope.ChoiceTile(label: String, checked: Boolean, choose: () -> Unit, sample: @Composable () -> Unit) {
  val colors = Fast.colors
  val shape = RoundedCornerShape(12.dp)
  Column(Modifier.weight(1f).clip(shape).background(if (checked) colors.surfaceTertiary else colors.cardAlt)
    .then(if (checked) Modifier.border(1.dp, colors.separator, shape) else Modifier)
    .selectable(checked, interactionSource = null, indication = FastPressFeedback.Row, role = Role.RadioButton, onClick = choose)
    .padding(horizontal = 6.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(5.dp)) {
    sample()
    Txt(label, if (checked) Fast.type.footnoteMedium else Fast.type.footnote, colors.foreground, maxLines = 1)
  }
}

@Composable
private fun SchemeSample(mode: ThemeMode) {
  Spacer(Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(12.dp)).drawWithCache {
    val diagonal = Path().apply {
      moveTo(size.width, 0f)
      lineTo(size.width, size.height)
      lineTo(0f, size.height)
      close()
    }
    fun DrawScope.paint(dark: Boolean) {
      val ink = if (dark) Color(0xFFA5A5AB) else Color(0xFF66666B)
      drawRect(if (dark) Color(0xFF0A0A0A) else Color(0xFFF2F2F6))
      fun line(x: Float, y: Int, w: Float, h: Int, tint: Color = ink) {
        drawRoundRect(tint, Offset(x * size.width, y.dp.toPx()), Size(size.width * w, h.dp.toPx()), CornerRadius(h.dp.toPx() / 2))
      }
      line(.1f, 10, .44f, 8)
      line(.38f, 23, .52f, 18, if (dark) Color(0xFF5684F2) else Color(0xFF396BF7))
      line(.1f, 46, .8f, 5)
      line(.1f, 56, .47f, 5)
      line(.1f, 66, .8f, 12, ink.copy(alpha = .16f))
    }
    onDrawBehind {
      paint(mode == ThemeMode.Dark)
      if (mode == ThemeMode.System) clipPath(diagonal) { paint(true) }
    }
  })
}

internal val ThemeMode.label get() = name
internal val TextSize.label get() = name
