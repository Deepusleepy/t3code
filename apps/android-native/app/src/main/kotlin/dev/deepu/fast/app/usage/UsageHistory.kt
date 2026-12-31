package dev.deepu.fast.app.usage

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.usage.*
import java.time.LocalDate

internal enum class Metric { Cost, Tokens, Limits }

private val periods = listOf(1, 7, 30, 90)
private val selectionTween = tween<Float>(160)

@Composable
internal fun UsageMetrics(metric: Metric, choose: (Metric) -> Unit) {
  val position = animateFloatAsState(metric.ordinal.toFloat(), selectionTween, label = "Usage selection")
  Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).background(Fast.colors.groupedCard, CircleShape).padding(horizontal = 4.dp, vertical = 2.dp)) {
    Spacer(Modifier.align(Alignment.CenterStart).fillMaxWidth(1f / 3).height(44.dp).graphicsLayer { translationX = size.width * position.value }
      .background(Fast.colors.foreground.copy(alpha = 0.11f), CircleShape))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
      Metric.entries.forEach { option ->
        Pressable({ choose(option) }, Modifier.weight(1f).height(48.dp).clip(CircleShape)
          .semantics { selected = metric == option; role = Role.Tab }) {
          Txt(option.name, Fast.type.bodyMedium, if (metric == option) Fast.colors.foreground else Fast.colors.foregroundMuted, maxLines = 1)
        }
      }
    }
  }
}

@Composable
internal fun Periods(days: Int, choose: (Int) -> Unit) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 4.dp).selectableGroup()) {
    for (period in periods) {
      val active = days == period
      Pressable({ choose(period) }, Modifier.weight(1f).height(48.dp).clip(CircleShape)
        .semantics {
          contentDescription = if (period == 1) "Today" else "Last $period days"
          selected = active
          role = Role.RadioButton
        }) {
        Box(Modifier.fillMaxWidth().height(40.dp)
          .then(if (active) Modifier.background(Fast.colors.groupedCard, CircleShape) else Modifier),
          contentAlignment = Alignment.Center) {
          Txt(if (period == 1) "Today" else "${period}d", Fast.type.footnoteMedium,
            if (active) Fast.colors.foreground else Fast.colors.foregroundMuted, maxLines = 1)
        }
      }
    }
  }
}

private fun UsageTotals.amount(metric: Metric) = if (metric == Metric.Cost) price() ?: "Unpriced" else tokens(tokens.totalTokens)

internal fun LazyListScope.history(usage: AggregatedUsage, metric: Metric, days: Int, labels: Map<EnvironmentId, String>) {
  item("chart", "chart") { Chart(usage, metric, days) }
  val excluded = usage.hosts.filter { it.excludedFrom(usage.range) }
  if (excluded.isNotEmpty()) item("excluded", "notice") {
    val computers = excluded.joinToString(", ") { labels[it.environment] ?: it.environment.value }
    Txt("$computers · Totals incomplete. Refresh to match date ranges.", Fast.type.footnote, Fast.colors.warningForeground, Modifier.announceUsage())
  }
  usage.hosts.forEach { host ->
    val notice = host.notice(labels[host.environment] ?: host.environment.value)
    if (notice != null) item("notice:${host.environment.value}", "notice") { Txt(notice, Fast.type.footnote, Fast.colors.warningForeground, Modifier.announceUsage()) }
  }
  if (usage.byProvider.isEmpty()) return
  item("providers", "providers") {
    GroupedCard(header = "By provider") {
      usage.byProvider.entries.forEachIndexed { index, (provider, total) ->
        if (index > 0) GroupedDivider()
        GroupedRow(providerName(provider), value = total.amount(metric), leading = { ProviderMark(provider) })
      }
    }
  }
  item("models", "heading") { Txt("By model", Fast.type.footnoteMedium, Fast.colors.foregroundMuted, Modifier.padding(start = 16.dp)) }
  items(usage.byModel.entries.toList(), key = { listOf(it.key.provider, it.key.model) }, contentType = { "model" }) { (model, totals) ->
    GroupedCard {
      GroupedRow(model.model, subtitle = providerName(model.provider), value = totals.amount(metric))
      GroupedDivider()
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val counts = totals.tokens
        Breakdown("Input", tokens(counts.inputTokens))
        Breakdown("Cached input", tokens(counts.cachedInputTokens))
        if (counts.cacheCreationTokens > 0) Breakdown("Cache writes", tokens(counts.cacheCreationTokens))
        Breakdown("Output", tokens(counts.outputTokens))
        if (counts.reasoningTokens > 0) Breakdown("Reasoning", tokens(counts.reasoningTokens))
        if (metric == Metric.Cost && totals.price() != null) Breakdown("Cache savings", totals.copy(costUsd = totals.cacheSavingsUsd).price().orEmpty())
        if (metric == Metric.Cost && totals.unpricedRecords > 0) Txt("Some usage has no price.", Fast.type.label, Fast.colors.warningForeground, Modifier.announceUsage())
      }
    }
  }
}

@Composable
private fun Breakdown(label: String, value: String) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Txt(label, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.weight(1f))
    Txt(value, Fast.type.labelTnum, Fast.colors.foreground)
  }
}

@Composable
private fun Chart(usage: AggregatedUsage, metric: Metric, days: Int) {
  val colors = Fast.colors
  val totals = usage.totals
  val values = remember(usage.byDay, usage.range, days, metric) {
    val end = usage.range?.untilDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    List(days) { index ->
      val value = usage.byDay[end?.minusDays(days - 1L - index).toString()]
      if (metric == Metric.Cost) value?.costUsd ?: 0.0 else value?.tokens?.totalTokens?.toDouble() ?: 0.0
    }
  }
  val max = remember(values) { values.maxOrNull()?.takeIf { it > 0 } ?: 1.0 }
  val incomplete = usage.range == null || usage.hosts.any { it.status != UsageStatus.Online || it.excludedFrom(usage.range) }
  val title = when {
    usage.byProvider.isEmpty() -> if (incomplete) "Usage unavailable" else "No usage in this period"
    metric == Metric.Tokens -> "${tokens(totals.tokens.totalTokens)} tokens"
    else -> totals.price()?.let { "$it estimated cost" } ?: "Cost unavailable"
  }
  GroupedCard {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(title, Fast.type.titleBold, colors.foreground, maxLines = 1)
      val counts = totals.tokens
      Txt(if (usage.byProvider.isEmpty()) "No records" else "${tokens(counts.inputTokens)} input · ${tokens(counts.outputTokens)} output",
        Fast.type.labelTnum, colors.foregroundMuted, maxLines = 1)
      Spacer(Modifier.fillMaxWidth().height(156.dp).semantics { contentDescription = "Usage chart" }.drawWithCache {
        val slot = size.width / days
        val width = (slot * 0.78f).coerceAtMost(32.dp.toPx())
        val minHeight = 1.dp.toPx()
        val radius = CornerRadius(3.dp.toPx())
        onDrawBehind {
          values.forEachIndexed { index, amount ->
            val height = (amount / max * size.height).toFloat().coerceAtLeast(minHeight)
            drawRoundRect(if (amount > 0) colors.primaryText else colors.border,
              Offset((index + 0.5f) * slot - width / 2, size.height - height), Size(width, height), radius)
          }
        }
      })
      if (metric == Metric.Cost && totals.unpricedRecords > 0) Txt("Some usage has no price.", Fast.type.label, colors.warningForeground, Modifier.announceUsage())
    }
  }
}
