package dev.deepu.fast.app.usage

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.settings.GlassAction
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId

internal enum class Metric { Cost, Tokens, Limits }

@Composable
internal fun UsageCard(content: @Composable ColumnScope.() -> Unit) {
  Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Fast.colors.card), content = content)
}

private val periods = listOf(1, 7, 30, 90)
private val selectionTween = FastMotion.spec<Float>(FastMotion.CONTROL)
private val sliders = Glyph("M3 6h5 M12 6h9 M3 12h11 M18 12h3 M3 18h3 M10 18h11 M8 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M14 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M6 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0")

@Composable
internal fun UsageHeader(
  computers: Map<EnvironmentId, String>, selected: EnvironmentId?, choose: (EnvironmentId?) -> Unit,
  busy: Boolean, refreshing: Boolean, refresh: (() -> Unit)?, onBack: (() -> Unit)? = null,
) {
  val colors = Fast.colors
  var more by remember { mutableStateOf(false) }
  var filter by remember { mutableStateOf(false) }
  Box(Modifier.fillMaxWidth().height(FastGeometry.rootHeader).semantics { isTraversalGroup = true }.padding(horizontal = if (onBack == null) 20.dp else 14.dp),
    contentAlignment = Alignment.Center) {
    if (onBack != null) Box(Modifier.align(Alignment.CenterStart)) {
      GlassAction(Glyphs.ChevronLeft, "Back", onBack)
    }
    val title = if (onBack == null) Modifier.align(Alignment.CenterStart).padding(end = 104.dp)
      else Modifier.padding(horizontal = 100.dp)
    Txt("Usage", if (onBack == null) FastDesign.rootTitle else Fast.type.secondaryHeader, colors.foreground,
      title.semantics { heading() }, maxLines = 1)
    Row(Modifier.align(Alignment.CenterEnd).size(96.dp, 44.dp)
      .glassSurface(GlassStyle.Control, 22.dp, colors.control, stretch = true).clip(CircleShape)) {
      Box(Modifier.weight(1f).fillMaxHeight().fastClickable(FastPressFeedback.Split) { filter = true }
        .semantics { contentDescription = "Filter computers" }, contentAlignment = Alignment.Center) {
        Icon(sliders, if (selected == null) colors.foreground else colors.primaryText, 20.dp, strokeWidth = 1.6f)
        FastMenu(filter, { filter = false }) {
          FastMenuItem("All computers", selected == null) { choose(null); filter = false }
          computers.forEach { (id, label) ->
            FastMenuItem(label, selected == id) { choose(id); filter = false }
          }
        }
      }
      Box(Modifier.weight(1f).fillMaxHeight().fastClickable(FastPressFeedback.Split) { more = true }
        .semantics { contentDescription = "More" }, contentAlignment = Alignment.Center) {
        Icon(Glyphs.Dots, colors.foreground, 19.dp, Modifier.rotate(90f))
        FastMenu(more, { more = false }) {
          FastMenuItem("Refresh", enabled = !refreshing && !busy && refresh != null) { more = false; refresh?.invoke() }
        }
      }
    }
  }
}

@Composable
internal fun UsageMetrics(metric: Metric, choose: (Metric) -> Unit) {
  val position = animateFloatAsState(metric.ordinal.toFloat(), selectionTween, label = "Usage selection")
  val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
  val colors = Fast.colors
  Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 6.dp)
    .height(52.dp).glassSurface(GlassStyle.Control, 26.dp, if (colors.isDark) colors.control else colors.surfaceTertiary, stretch = true)
    .padding(4.dp), contentAlignment = Alignment.CenterStart) {
    Spacer(Modifier.fillMaxWidth(1f / 3).height(44.dp)
      .graphicsLayer { translationX = size.width * position.value * direction }
      .background(Color.White.copy(alpha = if (colors.isDark) .23f else 1f), CircleShape)
      .border(1.dp, colors.foreground.copy(alpha = .10f), CircleShape))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
      Metric.entries.forEach { option ->
        val active = option == metric
        Box(Modifier.weight(1f).height(44.dp).clip(CircleShape)
          .selectable(active, interactionSource = null, indication = FastPressFeedback.Circle, role = Role.Tab) { choose(option) },
          contentAlignment = Alignment.Center) {
          Txt(option.name, if (active) Fast.type.bodyBold else Fast.type.body,
            if (active) colors.foreground else colors.glassMuted, maxLines = 1)
        }
      }
    }
  }
}

@Composable
internal fun Periods(days: Int, choose: (Int) -> Unit) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 8.dp).selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    for (period in periods) {
      val active = days == period
      Box(Modifier.weight(1f).height(48.dp).clip(CircleShape)
        .selectable(active, interactionSource = null, indication = FastPressFeedback.Circle, role = Role.RadioButton) { choose(period) }
        .semantics { contentDescription = if (period == 1) "Today" else "Last $period days" },
        contentAlignment = Alignment.Center) {
        val surface = if (active) Modifier.dockSelection(Fast.colors.control) else Modifier
        Box(Modifier.fillMaxWidth().height(44.dp).then(surface), contentAlignment = Alignment.Center) {
          Txt(if (period == 1) "24h" else "${period}d", if (active) Fast.type.bodyMedium else Fast.type.body,
            if (active) Fast.colors.foreground else Fast.colors.foregroundMuted, maxLines = 1)
        }
      }
    }
  }
}
