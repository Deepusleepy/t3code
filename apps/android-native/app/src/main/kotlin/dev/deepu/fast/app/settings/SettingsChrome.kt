package dev.deepu.fast.app.settings

import dev.deepu.fast.app.ui.FastSheet

import dev.deepu.fast.app.theme.LocalFastPalette
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.app.ui.PageBar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastGeometry
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.Txt

internal val settingsCanvas @Composable get() = if (LocalFastPalette.current == ThemePalette.Neutral) Fast.colors.screen else FastSurface.Settings.canvas(Fast.colors.isDark)

@Composable
internal fun SettingsChrome(root: Boolean = false, overlay: Boolean = false, content: @Composable BoxScope.() -> Unit): Dp {
  val height = if (root) FastGeometry.rootHeader else FastGeometry.threadHeader
  val minHeight = if (root) maxOf(height, 60.dp) else height
  val density = LocalDensity.current
  val topPx = WindowInsets.statusBars.getTop(density)
  val initialPx = topPx + with(density) { minHeight.roundToPx() }
  var measuredPx by remember(minHeight, density, topPx) { mutableIntStateOf(initialPx) }
  return PageBar(with(density) { measuredPx.toDp() }, overlay) {
    Box(Modifier.onSizeChanged { if (it.height != measuredPx) measuredPx = it.height }
      .statusBarsPadding().fillMaxWidth().heightIn(min = height)
      .padding(horizontal = 14.dp), contentAlignment = Alignment.Center, content = content)
  }
}

@Composable
internal fun SettingsHeader(
  title: String, subtitle: String?, onBack: (() -> Unit)?, overlay: Boolean = false, actionWidth: Dp = 48.dp, action: (@Composable () -> Unit)? = null,
): Dp {
  return SettingsChrome(overlay = overlay) {
    if (onBack != null) Box(Modifier.align(Alignment.CenterStart)) {
      GlassAction(Glyphs.ChevronLeft, "Back", onBack)
    }
    Column(Modifier.padding(start = 52.dp, end = actionWidth + 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Txt(title, Fast.type.settingsTitle, Fast.colors.foreground,
        Modifier.semantics { heading() }, maxLines = 2)
      if (subtitle != null) Txt(subtitle, Fast.type.labelCentered, Fast.colors.foregroundMuted, maxLines = 2)
    }
    if (action != null) Box(Modifier.align(Alignment.CenterEnd)) { action() }
  }
}

@Composable
@NonRestartableComposable
internal fun GlassAction(glyph: Glyph, label: String, click: () -> Unit, enabled: Boolean = true) {
  Box(Modifier.size(48.dp).clip(CircleShape).semantics { contentDescription = label }
    .fastClickable(FastPressFeedback.Circle, enabled, click).padding(2.dp)
    .glassSurface(GlassStyle.Control, 22.dp, Fast.colors.control), contentAlignment = Alignment.Center) {
    Icon(glyph, if (enabled) Fast.colors.foreground else Fast.colors.foregroundMuted, if (glyph == Glyphs.ChevronLeft) 26.dp else 21.dp)
  }
}

@Composable
@NonRestartableComposable
internal fun SettingDivider(inset: Dp = 14.dp) {
  val color = Fast.colors.separator
  Spacer(Modifier.fillMaxWidth().padding(start = inset).drawBehind {
    drawLine(color, Offset.Zero, Offset(size.width, 0f), 1f)
  })
}

@Composable
@NonRestartableComposable
internal fun SettingRow(
  title: String,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  value: String? = null,
  leading: (@Composable () -> Unit)? = null,
  trailing: (@Composable () -> Unit)? = null,
  onClick: (() -> Unit)? = null,
  compact: Boolean = false,
) {
  Row(modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 50.dp)
    .then(if (onClick == null) Modifier else Modifier.fastClickable(FastPressFeedback.Row, onClick = onClick))
    .padding(horizontal = 14.dp, vertical = if (compact) 6.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
    if (leading != null) {
      Box(Modifier.size(22.dp).clip(RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) { leading() }
      Spacer(Modifier.width(10.dp))
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Txt(title, Fast.type.body, Fast.colors.foreground)
      if (subtitle != null) Txt(subtitle, Fast.type.footnote, Fast.colors.foregroundMuted)
    }
    if (value != null) Txt(value, Fast.type.inboxAction, Fast.colors.foregroundMuted, Modifier.widthIn(max = 132.dp).padding(start = 6.dp))
    if (trailing != null) trailing()
    else if (onClick != null) Icon(Glyphs.ChevronRight, Fast.colors.foregroundTertiary, 17.dp, Modifier.padding(start = 5.dp))
  }
}

@Composable
@NonRestartableComposable
internal fun SettingsGroupCard(
  modifier: Modifier = Modifier, header: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit,
) {
  val inset = Modifier.padding(horizontal = 14.dp)
  Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
    if (header != null) Txt(header, Fast.type.section, Fast.colors.foregroundMuted, inset.semantics { heading() })
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(FastGeometry.groupRadius)).background(Fast.colors.card), content = content)
    if (footer != null) Txt(footer, Fast.type.footnote, Fast.colors.foregroundMuted, inset)
  }
}

@Composable
@NonRestartableComposable
internal fun DetailSheet(
  title: String, close: () -> Unit, visible: Boolean = true,
  content: @Composable ColumnScope.() -> Unit,
) {
  FastSheet(visible, close) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Txt(title, Fast.type.secondaryHeader, Fast.colors.foreground, Modifier.weight(1f).semantics { heading() }, maxLines = 2)
      GlassAction(Glyphs.Close, "Close", close)
    }
    content()
  }
}
