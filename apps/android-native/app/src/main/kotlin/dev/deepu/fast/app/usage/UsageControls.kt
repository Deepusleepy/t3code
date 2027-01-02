package dev.deepu.fast.app.usage

import dev.deepu.fast.app.review.GlassSegments
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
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

private val usageCardShape = RoundedCornerShape(24.dp)

@Composable
@NonRestartableComposable
internal fun UsageCard(content: @Composable ColumnScope.() -> Unit) {
  Column(Modifier.fillMaxWidth().clip(usageCardShape).background(Fast.colors.card), content = content)
}

private val periods = listOf(1, 7, 30, 90)
private val metrics = Metric.entries.map { it.name }
private val periodLabels = periods.map { if (it == 1) "24h" else "${it}d" }
private val periodDescriptions = periods.map { if (it == 1) "Today" else "Last $it days" }
private val sliders = Glyph("M3 6h5 M12 6h9 M3 12h11 M18 12h3 M3 18h3 M10 18h11 M8 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M14 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M6 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0")

@Composable
internal fun UsageHeader(
  computers: Map<EnvironmentId, String>, selected: EnvironmentId?, choose: (EnvironmentId?) -> Unit,
  busy: Boolean, refreshing: Boolean, refresh: (() -> Unit)?, onBack: (() -> Unit)? = null,
) {
  val colors = Fast.colors
  val canRefresh = refresh != null && !refreshing && !busy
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
      Box(Modifier.weight(1f).fillMaxHeight().fastClickable(FastPressFeedback.Split, canRefresh) { refresh?.invoke() }
        .semantics {
          role = Role.Button
          contentDescription = "Refresh"
          if (busy || refreshing) {
            liveRegion = LiveRegionMode.Polite
            stateDescription = if (busy) "Updating…" else "Refreshing…"
          }
        }, contentAlignment = Alignment.Center) {
        if (busy || refreshing) WorkingSpinner()
        else Icon(Glyphs.Refresh, if (canRefresh) colors.foreground else colors.foregroundMuted, 20.dp)
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun UsageMetrics(metric: Metric, choose: (Metric) -> Unit) {
  GlassSegments(metrics, metric.ordinal, Modifier.fillMaxWidth().padding(horizontal = 20.dp), 38.dp,
    Modifier.glassSurface(GlassStyle.Control, 19.dp, Fast.colors.control, stretch = true)) { choose(Metric.entries[it]) }
}

@Composable
@NonRestartableComposable
internal fun Periods(days: Int, choose: (Int) -> Unit) {
  GlassSegments(periodLabels, periods.indexOf(days), Modifier.fillMaxWidth().padding(horizontal = 24.dp), 34.dp,
    Modifier.glassSurface(GlassStyle.Control, 17.dp, Fast.colors.control, stretch = true), periodDescriptions) { choose(periods[it]) }
}
