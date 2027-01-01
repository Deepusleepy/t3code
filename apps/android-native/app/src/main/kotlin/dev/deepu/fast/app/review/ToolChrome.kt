package dev.deepu.fast.app.review

import dev.deepu.fast.app.ui.PageBar
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.FastMenu
import dev.deepu.fast.app.ui.FastMenuItem
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.FastSheet

@Composable
internal fun WorkspaceToolSheet(visible: Boolean, dismiss: () -> Unit, terminal: Boolean, content: @Composable ColumnScope.() -> Unit) {
  val light = !Fast.colors.isDark
  val dim = animateFloatAsState(if (visible && light) .18f else 0f, FastMotion.spec(FastMotion.CONTROL), label = "Workspace dim")
  if (light && (visible || dim.value > 0f)) Spacer(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = dim.value) })
  FastSheet(visible, dismiss, Modifier.fillMaxHeight(if (terminal) .80f else .57f)) {
    content()
  }
}

@Composable
internal fun ToolButton(glyph: Glyph, label: String, onClick: () -> Unit, enabled: Boolean = true) {
  val colors = Fast.colors
  Box(Modifier.size(G.toolbarCircle).glassSurface(GlassStyle.Control, G.toolbarCircle / 2, colors.control)
    .clip(CircleShape).semantics { contentDescription = label }.fastClickable(Press.Circle, enabled, onClick),
    contentAlignment = Alignment.Center) {
    Icon(glyph, if (enabled) colors.foreground else colors.foregroundMuted, if (glyph == Glyphs.ChevronLeft) 26.dp else 22.dp)
  }
}

@Composable
internal fun ToolBand(modifier: Modifier, content: @Composable (Modifier) -> Unit) {
  Box(modifier) {
    GlassBlurBand(GlassStyle.Control, content)
  }
}

@Composable
internal fun ToolHeader(
  title: String, subtitle: String?, onBack: (() -> Unit)?, actionCount: Int = 1,
  inset: Boolean = true, secondary: (@Composable () -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {},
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
        Row(Modifier.align(Alignment.CenterEnd), Arrangement.spacedBy(G.headerGap), Alignment.CenterVertically, actions)
      }
    }
  }
  if (inset) PageBar(top + G.threadHeader, header) else header()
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
internal fun ToolSegments(labels: List<String>, index: Int, modifier: Modifier = Modifier, height: Dp = 44.dp, select: (Int) -> Unit) {
  val colors = Fast.colors
  val offset = animateFloatAsState(index.toFloat(), FastMotion.spec(FastMotion.CONTROL), label = "Selection")
  ToolBand(modifier.height(height)) { band ->
    Box(Modifier.fillMaxSize().then(band).glassSurface(GlassStyle.Control, height / 2, if (colors.isDark) colors.control else colors.surfaceTertiary, stretch = true).padding(3.dp)) {
      Spacer(Modifier.fillMaxHeight().fillMaxWidth(1f / labels.size).graphicsLayer { translationX = size.width * offset.value }
        .background(if (colors.isDark) Color.White.copy(alpha = .15f) else Color.White, CircleShape)
        .border(1.dp, colors.separator, CircleShape))
      Row(Modifier.fillMaxSize()) {
        labels.forEachIndexed { i, label ->
          Box(Modifier.weight(1f).fillMaxHeight().clip(CircleShape).semantics { selected = i == index }
            .fastClickable(Press.Circle) { select(i) }, contentAlignment = Alignment.Center) {
            Txt(label, Fast.type.footnoteMedium.copy(fontSize = 14.sp), if (i == index) colors.foreground else colors.foregroundMuted, maxLines = 1)
          }
        }
      }
    }
  }
}

private val rowShapes = arrayOf(
  RoundedCornerShape(0.dp),
  RoundedCornerShape(topStart = G.groupRadius, topEnd = G.groupRadius),
  RoundedCornerShape(bottomStart = G.groupRadius, bottomEnd = G.groupRadius),
  RoundedCornerShape(G.groupRadius),
)

@Composable
internal fun Modifier.groupRow(first: Boolean, last: Boolean, divider: Dp = 46.dp): Modifier {
  val shape = rowShapes[(if (first) 1 else 0) + (if (last) 2 else 0)]
  val separator = Fast.colors.separator
  return clip(shape).background(Fast.colors.groupedCard).drawBehind {
    if (!first) drawLine(separator, Offset(divider.toPx(), .5f), Offset(size.width, .5f))
  }
}

@Composable
internal fun ChangeCounts(added: Int, removed: Int) {
  val style = Fast.type.labelMediumTnum.copy(fontSize = 13.sp)
  Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Txt("+$added", style, Fast.colors.statusDone)
    Txt("−$removed", style, Fast.colors.statusRose)
  }
}

internal fun ageLabel(epoch: Long, now: Long = System.currentTimeMillis()): String {
  val minutes = ((now - epoch) / 60000).coerceAtLeast(0)
  return when {
    minutes < 1 -> "now"
    minutes < 60 -> "${minutes}m"
    minutes < 1440 -> "${minutes / 60}h"
    else -> "${minutes / 1440}d"
  }
}
