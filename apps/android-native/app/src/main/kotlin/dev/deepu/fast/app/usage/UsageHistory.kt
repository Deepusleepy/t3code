package dev.deepu.fast.app.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.usage.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun UsageTotals.amount(metric: Metric) = if (metric == Metric.Cost) price() ?: "Unpriced" else tokens(tokens.totalTokens)

internal fun LazyListScope.history(
  usage: AggregatedUsage,
  byModelEntries: List<Map.Entry<UsageModel, UsageTotals>>,
  metric: Metric,
  days: Int,
  labels: Map<EnvironmentId, String>,
  connecting: Set<EnvironmentId>,
) {
  item("chart", "chart") { Chart(usage, metric, days) }
  val excluded = usage.hosts.filter { it.excludedFrom(usage.range) }
  if (excluded.isNotEmpty()) item("excluded", "notice") {
    val computers = excluded.joinToString(", ") { labels.computer(it.environment) }
    Txt("$computers · Totals incomplete. Refresh to match date ranges.", Fast.type.footnote, Fast.colors.warningForeground, Modifier.announceUsage())
  }
  usage.hosts.forEach { host ->
    val notice = host.notice(labels.computer(host.environment), host.environment in connecting)
    if (notice != null) item("notice:${host.environment.value}", "notice") { Txt(notice, Fast.type.footnote, Fast.colors.warningForeground, Modifier.announceUsage()) }
  }
  if (usage.byProvider.isEmpty()) return
  item("summary", "summary") {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      val counts = usage.totals.tokens
      val input = "${tokens(counts.inputTokens)} input"
      Txt(if (counts.outputTokens > 0) "$input · ${tokens(counts.outputTokens)} output" else input,
        Fast.type.labelTnum, Fast.colors.foregroundMuted, Modifier.padding(horizontal = 16.dp), maxLines = 1)
      if (usage.totals.unpricedRecords > 0) Txt("Some usage has no price.", Fast.type.label, Fast.colors.warningForeground,
        Modifier.padding(horizontal = 16.dp).announceUsage())
    }
  }
  item("models", "heading") { Txt("By model", Fast.type.footnoteMedium, Fast.colors.foregroundMuted, Modifier.padding(start = 16.dp)) }
  items(byModelEntries, key = { "model:${it.key.provider.length}:${it.key.provider}:${it.key.model}" }, contentType = { "model" }) { (model, totals) ->
    UsageCard {
      Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Txt(model.model.displayLabel() ?: "Model", Fast.type.bodyMedium, Fast.colors.foreground, maxLines = 1)
          Txt(usageProvider(model.provider), Fast.type.label, Fast.colors.foregroundMuted, maxLines = 1)
        }
        Txt(totals.amount(metric), Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.widthIn(max = 110.dp), maxLines = 1)
      }
      SettingDivider()
      Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val counts = totals.tokens
        Breakdown("Input", tokens(counts.inputTokens))
        Breakdown("Cached input", tokens(counts.cachedInputTokens))
        if (counts.cacheCreationTokens > 0) Breakdown("Cache writes", tokens(counts.cacheCreationTokens))
        if (counts.outputTokens > 0) Breakdown("Output", tokens(counts.outputTokens))
        if (counts.reasoningTokens > 0) Breakdown("Reasoning", tokens(counts.reasoningTokens))
        if (totals.price() != null) {
          if (metric == Metric.Cost) Breakdown("Cache savings", totals.copy(costUsd = totals.cacheSavingsUsd).price().orEmpty())
          else Breakdown("Total tokens", tokens(counts.totalTokens))
        }
        if (totals.unpricedRecords > 0) Txt("Some usage has no price.", Fast.type.label, Fast.colors.warningForeground, Modifier.announceUsage())
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun Breakdown(label: String, value: String) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Txt(label, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    Txt(value, Fast.type.labelTnum, Fast.colors.foreground, maxLines = 1)
  }
}

internal fun providerColor(driver: String, dark: Boolean) = when (driver) {
  "codex", "openai" -> if (dark) Color(0xFFE6E6E6) else Color(0xFF3C3C43)
  "claude", "claudeAgent" -> Color(0xFFD97757)
  "opencode" -> Color(0xFF5B9BBD)
  "antigravity", "agy" -> Color(0xFF8C7BD1)
  "cursor" -> Color(0xFFA1A1AA)
  else -> Color(0xFF8B8B8B)
}

private fun Long.compactTokens() = when {
  this >= 1_000_000 -> String.format(Locale.US, "%.2fM", this / 1e6)
  this >= 1_000 -> String.format(Locale.US, "%.2fK", this / 1e3)
  else -> toString()
}

private fun UsageTotals.number(metric: Metric) = if (metric == Metric.Cost) costUsd else tokens.totalTokens.toDouble()

private val dateFormat = DateTimeFormatter.ofPattern("MMM d", Locale.US)

private class Series(val provider: String, val sessions: Long, val values: List<UsageTotals>)

private val providerOrder = listOf("codex", "openai", "claude", "claudeAgent", "cursor", "grok", "opencode",
  "antigravity", "agy", "pi", "githubCopilot", "muse")

private fun AggregatedUsage.series(dates: List<LocalDate>): List<Series> = byProvider.keys.sortedBy {
  providerOrder.indexOf(it).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
}.map { provider ->
  val scoped = if (byProvider.size == 1) this else UsageAggregator.aggregate(hosts.map { host ->
    val snapshot = host.snapshot ?: return@map host
    val summary = snapshot.summary ?: return@map host
    host.copy(snapshot = UsageSnapshot(emptyList(), summary.copy(
      sources = summary.sources.filter { it.provider == provider },
      buckets = summary.buckets.filter { it.model.provider == provider },
    )))
  }, range)
  Series(provider, scoped.distinctSessions, dates.map { scoped.byDay[it.toString()] ?: UsageTotals() })
}

@Composable
private fun Chart(usage: AggregatedUsage, metric: Metric, days: Int) {
  val colors = Fast.colors
  val totals = usage.totals
  val dates = remember(usage.range, days) {
    val end = usage.range?.untilDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    if (end == null) emptyList() else List(days) { end.minusDays(days - 1L - it) }
  }
  val inlineSeries = remember(usage, dates) {
    val buckets = usage.hosts.sumOf { it.snapshot?.summary?.buckets?.size ?: 0 }
    if (usage.byProvider.size <= 1 || buckets <= 32) usage.series(dates) else null
  }
  val asyncSeries by produceState(inlineSeries.orEmpty(), usage, dates) {
    if (inlineSeries != null) value = inlineSeries
    else value = withContext(Dispatchers.Default) { usage.series(dates) }
  }
  val series = inlineSeries ?: asyncSeries
  val incomplete = usage.range == null || usage.hosts.any { it.status != UsageStatus.Online || it.excludedFrom(usage.range) }
  val empty = series.isEmpty()
  val cost = metric == Metric.Cost
  val amount = when {
    empty -> if (incomplete) "Usage unavailable" else "No usage in this period"
    cost -> totals.price() ?: "Unpriced"
    else -> totals.tokens.totalTokens.compactTokens()
  }
  val sessions = "${usage.distinctSessions} sessions"
  val detail = when {
    empty -> "No records"
    cost -> "$sessions · API estimate"
    else -> "Processed tokens · $sessions"
  }
  UsageCard {
    Column(Modifier.fillMaxWidth().padding(18.dp)) {
      Txt(amount, if (empty) Fast.type.usageHeroEmpty else Fast.type.usageHero,
        colors.foreground, Modifier.clearAndSetSemantics {
          text = AnnotatedString(when {
            empty -> amount
            cost -> totals.price()?.let { "$it estimated cost" } ?: "Cost unavailable"
            else -> "${tokens(totals.tokens.totalTokens)} tokens"
          })
        }, maxLines = 1)
      Txt(detail, Fast.type.label, colors.foregroundMuted, Modifier.padding(top = 2.dp), maxLines = 1)
      Spacer(Modifier.height(15.dp))
      Spacer(Modifier.fillMaxWidth().height(156.dp).semantics { contentDescription = "Usage chart" }.drawWithCache {
        val slot = size.width / days
        val width = (slot * .75f).coerceAtMost(32.dp.toPx())
        val max = usage.byDay.values.maxOfOrNull { it.number(metric) }?.takeIf { it > 0 } ?: 1.0
        val bars = series.map { data ->
          providerColor(data.provider, colors.isDark) to data.values.map { (it.number(metric) / max * size.height).toFloat() }
        }
        val radius = CornerRadius(minOf(3.dp.toPx(), width / 2))
        val outline = Path()
        for (index in dates.indices) {
          val height = bars.sumOf { it.second[index].toDouble() }.toFloat()
          if (height <= 0f) continue
          val left = (index + .5f) * slot - width / 2
          outline.addRoundRect(RoundRect(left, size.height - height, left + width, size.height,
            topLeftCornerRadius = radius, topRightCornerRadius = radius))
        }
        onDrawBehind {
          clipPath(outline) {
            for (index in dates.indices) {
              var bottom = size.height
              val left = (index + .5f) * slot - width / 2
              for ((color, heights) in bars) {
                val height = heights[index]
                if (height <= 0f) continue
                val top = bottom - height
                drawRect(color, Offset(left, top), Size(width, height))
                bottom = top
              }
            }
          }
        }
      })
      Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Txt(dates.firstOrNull()?.format(dateFormat).orEmpty(), Fast.type.label, colors.foregroundMuted)
        Txt(dates.lastOrNull()?.format(dateFormat).orEmpty(), Fast.type.label, colors.foregroundMuted)
      }
      for (data in series) {
        val total = usage.byProvider.getValue(data.provider)
        val fraction = if (totals.number(metric) > 0) total.number(metric) / totals.number(metric) else 0.0
        val share = if (cost && total.price() == null) "" else String.format(Locale.US, "%.0f%% · ", fraction * 100)
        val price = total.price() ?: "Unpriced"
        val tokens = total.tokens.totalTokens.compactTokens()
        Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          ProviderMark(data.provider, size = 20.dp)
          Column(Modifier.weight(1f)) {
            Txt(usageProvider(data.provider), Fast.type.bodyBold, colors.foreground, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
              Spacer(Modifier.size(8.dp).background(providerColor(data.provider, colors.isDark), CircleShape))
              Txt("$share${data.sessions} sessions", Fast.type.label, colors.foregroundMuted, maxLines = 1)
            }
          }
          Column(horizontalAlignment = Alignment.End) {
            Txt(if (cost) price else tokens, Fast.type.bodyBold, colors.foreground, maxLines = 1)
            Txt(if (cost) "$tokens tokens" else price, Fast.type.label, colors.foregroundMuted, maxLines = 1)
          }
        }
      }
    }
  }
}
