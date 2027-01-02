package dev.deepu.fast.app.review

import dev.deepu.fast.app.ui.PageBar
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import dev.deepu.fast.app.design.selectionTrack
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.FastMenu
import dev.deepu.fast.app.ui.FastMenuItem
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.FastSheet

@Composable
@NonRestartableComposable
internal fun WorkspaceToolSheet(visible: Boolean, dismiss: () -> Unit, terminal: Boolean, content: @Composable ColumnScope.() -> Unit) {
  FastSheet(visible, dismiss) { content() }
}

@Composable
@NonRestartableComposable
internal fun ToolButton(glyph: Glyph, label: String, onClick: () -> Unit, enabled: Boolean = true) {
  val colors = Fast.colors
  Box(Modifier.size(G.toolbarCircle).glassSurface(GlassStyle.Control, G.toolbarCircle / 2, colors.control)
    .clip(CircleShape).semantics { contentDescription = label }.fastClickable(Press.Circle, enabled, onClick),
    contentAlignment = Alignment.Center) {
    Icon(glyph, if (enabled) colors.foreground else colors.foregroundMuted, if (glyph == Glyphs.ChevronLeft) 26.dp else 22.dp)
  }
}

@Composable
@NonRestartableComposable
internal fun ToolBand(modifier: Modifier, content: @Composable (Modifier) -> Unit) {
  Box(modifier) {
    GlassBlurBand(GlassStyle.Control, content)
  }
}

@Composable
@NonRestartableComposable
internal fun ToolHeader(
  title: String, subtitle: String?, onBack: (() -> Unit)?, actionCount: Int = 1,
  inset: Boolean = true, overlay: Boolean = false, groupedActions: Boolean = false, secondary: (@Composable () -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {},
) {
  val top = if (inset) WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding() else 0.dp
  val header: @Composable () -> Unit = {
    ToolBand(Modifier.fillMaxWidth().padding(top = top).height(G.threadHeader)) { band ->
      Box(Modifier.fillMaxSize().padding(horizontal = 12.dp).then(band), contentAlignment = Alignment.Center) {
        if (onBack != null) Box(Modifier.align(Alignment.CenterStart)) { ToolButton(Glyphs.ChevronLeft, "Back", onBack) }
        Column(Modifier.padding(horizontal = if (actionCount > 1) 100.dp else 52.dp), horizontalAlignment = Alignment.CenterHorizontally) {
          Txt(title, Fast.type.body.copy(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.025f).em), Fast.colors.foreground, Modifier.semantics { heading() }, maxLines = 1)
          if (secondary != null) secondary() else if (!subtitle.isNullOrBlank()) Txt(subtitle, Fast.type.footnote.copy(fontSize = 13.sp, lineHeight = 18.sp),
            Fast.colors.foregroundMuted, maxLines = 1)
        }
        val trailing = Modifier.align(Alignment.CenterEnd)
        if (groupedActions) Row(trailing.size(96.dp, 44.dp)
          .glassSurface(GlassStyle.Control, 22.dp, Fast.colors.control, stretch = true).clip(CircleShape),
          verticalAlignment = Alignment.CenterVertically, content = actions)
        else Row(trailing, Arrangement.spacedBy(G.headerGap), Alignment.CenterVertically, actions)
      }
    }
  }
  if (inset) PageBar(top + G.threadHeader, overlay, header) else header()
}

@Composable
internal fun DetailMore(refreshLabel: String, enabled: Boolean, refresh: () -> Unit, extra: @Composable ColumnScope.(() -> Unit) -> Unit = {}) {
  var expanded by remember { mutableStateOf(false) }
  Box {
    ToolButton(Glyphs.Dots, "More", { expanded = true })
    FastMenu(expanded, { expanded = false }) {
      if (enabled) FastMenuItem(refreshLabel) { expanded = false; refresh() }
      extra { expanded = false }
      if (!enabled) Txt("Saving…", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
    }
  }
}

@Composable
@NonRestartableComposable
internal fun ToolSegments(labels: List<String>, index: Int, modifier: Modifier = Modifier, height: Dp = 38.dp, select: (Int) -> Unit) {
  val colors = Fast.colors
  val track = height.coerceIn(38.dp, 40.dp)
  GlassSegments(labels, index, modifier, track, Modifier.glassSurface(GlassStyle.Control, track / 2,
    if (colors.isDark) colors.control else colors.surfaceTertiary, stretch = true), select = select)
}

@Composable
@NonRestartableComposable
internal fun GlassSegments(
  labels: List<String>, index: Int, modifier: Modifier, height: Dp, surface: Modifier,
  descriptions: List<String>? = null, select: (Int) -> Unit,
) {
  val colors = Fast.colors
  Box(modifier.height(48.dp), contentAlignment = Alignment.Center) {
    Box(Modifier.fillMaxWidth().height(height).then(surface)) {
      Spacer(Modifier.selectionTrack(index, labels.size, 3.dp)
        .background(if (colors.isDark) Color.White.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.92f), CircleShape))
    }
    Row(Modifier.fillMaxSize().padding(horizontal = 3.dp).selectableGroup()) {
      labels.forEachIndexed { i, label ->
        val active = i == index
        Box(Modifier.weight(1f).fillMaxHeight()
          .selectable(active, interactionSource = null, indication = Press.Selection,
            role = if (descriptions == null) Role.Tab else Role.RadioButton) { select(i) }
          .semantics { if (descriptions != null) contentDescription = descriptions[i] }, contentAlignment = Alignment.Center) {
          Txt(label, Fast.type.footnoteMedium.copy(fontSize = if (height < 38.dp) 13.sp else 14.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium),
            if (active) colors.foreground else colors.glassMuted, maxLines = 1)
        }
      }
    }
  }
}

private val rowShapes = arrayOf<RoundedCornerShape?>(
  null,
  RoundedCornerShape(topStart = G.groupRadius, topEnd = G.groupRadius),
  RoundedCornerShape(bottomStart = G.groupRadius, bottomEnd = G.groupRadius),
  RoundedCornerShape(G.groupRadius),
)

@Composable
internal fun Modifier.groupRow(first: Boolean, last: Boolean, divider: Dp = 46.dp): Modifier {
  val shape = rowShapes[(if (first) 1 else 0) + (if (last) 2 else 0)]
  val separator = Fast.colors.separator
  return then(if (shape != null) Modifier.clip(shape) else Modifier).background(Fast.colors.groupedCard).drawBehind {
    if (!first) drawLine(separator, Offset(divider.toPx(), .5f), Offset(size.width, .5f))
  }
}

@Composable
@NonRestartableComposable
internal fun ChangeCounts(added: Int, removed: Int) {
  val style = Fast.type.labelMediumTnum.copy(fontSize = 13.sp)
  Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Txt("+$added", style, Fast.colors.statusDone)
    Txt("−$removed", style, Fast.colors.statusRose)
  }
}

@Composable
internal fun pullAge(epoch: Long, expanded: Boolean = false): String {
  val now = dev.deepu.fast.app.ui.LocalTicker.current.coarse.value
  val age = ageLabel(epoch, now)
  return when {
    !expanded -> age
    age == "now" -> "Updated just now"
    epoch > now -> "Updated $age"
    else -> "Updated $age ago"
  }
}

internal fun ageLabel(epoch: Long, now: Long = System.currentTimeMillis()): String {
  val minutes = kotlin.math.abs(now - epoch) / 60_000
  if (minutes < 1 || epoch > now && minutes < 2) return "now"
  val age = when {
    minutes < 60 -> "${minutes}m"
    minutes < 1440 -> "${minutes / 60}h"
    else -> "${minutes / 1440}d"
  }
  return if (epoch > now) "in $age" else age
}
