package dev.deepu.fast.app.settings

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.DrawScope
import android.os.Build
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.Txt

private class PaletteTile(val palette: ThemePalette, val label: String, light: Long, accent: Long, dark: Long, nightAccent: Long) {
  val samples = listOf(listOf(Color(accent), Color(light)), listOf(Color(nightAccent), Color(dark)))
}

private val paletteTiles = listOf(
  PaletteTile(ThemePalette.Default, "T3 Code", 0xFFF2F2F4, 0xFF2F66F0, 0xFF0B0B0C, 0xFF5B8CFF),
  PaletteTile(ThemePalette.MaterialYou, "Material You", 0xFFFCF8FF, 0xFF65558F, 0xFF141218, 0xFFCFBCFF),
  PaletteTile(ThemePalette.Neutral, "T3 Chat", 0xFFFBF3FA, 0xFFB7377A, 0xFF211522, 0xFFFF90C9),
  PaletteTile(ThemePalette.Grove, "Grove", 0xFFF3F7F5, 0xFF167548, 0xFF10221C, 0xFF66D39E),
  PaletteTile(ThemePalette.Ocean, "Ocean", 0xFFF3F8FD, 0xFF146F9E, 0xFF101E2A, 0xFF75C5EC),
  PaletteTile(ThemePalette.Ember, "Ember", 0xFFFFF7F2, 0xFFB34A1A, 0xFF281911, 0xFFFFA269),
  PaletteTile(ThemePalette.Iris, "Iris", 0xFFFAF7FF, 0xFF7551AA, 0xFF20182C, 0xFFC0A0FA),
)

@Composable
internal fun AppearanceScreen(appearance: AppearanceState, onChange: ((AppearanceState) -> AppearanceState) -> Unit, onBack: () -> Unit) {
  val inset = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)
  val palettes = remember {
    paletteTiles.filter { it.palette != ThemePalette.MaterialYou || Build.VERSION.SDK_INT >= 31 }.chunked(2)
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
            for (tile in pair) {
              val active = tile.palette == appearance.palette
              ChoiceTile(tile.label, active, { onChange { it.copy(palette = tile.palette) } }) {
                Row(Modifier.height(68.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                  for (sample in tile.samples) {
                    Spacer(Modifier.size(48.dp).clip(CircleShape).drawWithCache {
                      val brush = Brush.linearGradient(sample, Offset(size.width * .16f, 0f), Offset(size.width * .84f, size.height))
                      onDrawBehind { drawRect(brush) }
                    })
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
@NonRestartableComposable
private fun RowScope.ChoiceTile(label: String, checked: Boolean, choose: () -> Unit, sample: @Composable () -> Unit) {
  val colors = Fast.colors
  val shape = RoundedCornerShape(16.dp)
  Column(Modifier.weight(1f).clip(shape).background(if (checked) colors.surfaceTertiary else colors.cardAlt)
    .then(if (checked) Modifier.border(1.5.dp, colors.foreground, shape) else Modifier)
    .selectable(checked, interactionSource = null, indication = FastPressFeedback.Selection, role = Role.RadioButton, onClick = choose)
    .padding(horizontal = 6.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(5.dp)) {
    sample()
    Txt(label, if (checked) Fast.type.footnoteMedium else Fast.type.footnote, colors.foreground, maxLines = 1)
  }
}

@Composable
@NonRestartableComposable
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
