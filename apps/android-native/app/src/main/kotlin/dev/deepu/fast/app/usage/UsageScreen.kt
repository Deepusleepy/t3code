package dev.deepu.fast.app.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.usage.*
import java.math.BigDecimal
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun UsageTab(core: T3Core, computers: List<EnvironmentModel>, modifier: Modifier) {
  val state = rememberUsageState(core, computers) { env, range, previous ->
    val tools = core.tools(env)
    try {
      tools.usage(range, previous)
    } finally {
      tools.close()
    }
  }
  val labels = remember(computers) { computers.associate { it.id to it.label } }
  UsageScreen(state, modifier, hostLabels = labels, bottom = 0.dp)
}

@Composable
fun UsageScreen(
  state: UsageState,
  modifier: Modifier = Modifier,
  visible: Boolean = true,
  hostLabels: Map<EnvironmentId, String> = LocalHostLabels.current,
  bottom: Dp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
) {
  if (!visible) return
  val monitor = state.monitor
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val hosts by produceState(monitor.hosts.value, lifecycle, monitor) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      try {
        monitor.setVisible(true)
        monitor.hosts.collect { value = it }
      } finally {
        withContext(NonCancellable) { monitor.setVisible(false) }
      }
    }
  }
  var days by rememberSaveable { mutableIntStateOf(7) }
  val usage = remember(hosts, days) { usageForDays(hosts, days) }
  val refreshing = hosts.any { it.refreshing }
  val notices = remember(hosts, hostLabels) {
    hosts.mapNotNull { host ->
      val id = host.environment
      host.notice(hostLabels[id] ?: id.value)?.let { id to it }
    }
  }
  val lastReset = remember(usage.accounts) {
    usage.accounts.asSequence().map { it.account.limits }.filterNot { it.restricted }
      .flatMap { it.windows }.maxOfOrNull { it.resetsAt.epochMs } ?: 0L
  }
  val clock = produceState(System.currentTimeMillis(), lifecycle, lastReset) {
    if (lastReset > 0) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      while (true) {
        value = System.currentTimeMillis()
        if (value >= lastReset) break
        delay(60_000)
      }
    }
  }
  val theme = Fast.theme
  val gutter = theme.space.gutter
  Column(modifier.fillMaxSize().background(theme.colors.screen)) {
    AppBar("Usage", null, null) {
      FastButton(
        if (refreshing) "Refreshing…" else "Refresh", ButtonTone.Secondary, state.onRefresh ?: {},
        enabled = !refreshing && state.onRefresh != null,
      )
    }
    LazyColumn(
      Modifier.fillMaxSize(),
      contentPadding = PaddingValues(gutter, gutter, gutter, bottom + gutter),
      verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
    ) {
      items(notices, key = { "notice:${it.first.value}" }, contentType = { "notice" }) { (_, notice) ->
        GroupedCard {
          Txt(notice, theme.type.footnote, theme.colors.warningForeground, Modifier.padding(theme.space.cardPad))
        }
      }
      if (usage.range != null) item(key = "summary", contentType = "summary") {
        SummaryCard(usage, days, hostLabels) { days = it }
      }
      items(usage.accounts, key = { it.cardKey() }, contentType = { "quota" }) { row ->
        val computers = row.environments.joinToString(" · ") { hostLabels[it] ?: it.value }
        QuotaCard(row.account, computers, clock)
      }
      if (usage.accounts.isEmpty() && usage.range == null) item(key = "empty", contentType = "empty") {
        when {
          hosts.isEmpty() -> EmptyState("No computers paired", "Pair a computer to see usage and quotas.", Modifier.fillMaxWidth())
          refreshing -> GroupedCard {
            Column(Modifier.padding(theme.space.cardPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
              SteppedShimmer("Checking usage…", theme.type.bodyMedium)
              Spacer(Modifier.fillMaxWidth().height(6.dp).background(theme.colors.border, CircleShape))
            }
          }
          hosts.all { it.status == UsageStatus.Online } ->
            EmptyState("No usage yet", "Usage will appear when a provider reports it.", Modifier.fillMaxWidth())
          state.onRefresh == null ->
            EmptyState("Usage unavailable", "Reconnect a computer to check usage.", Modifier.fillMaxWidth())
          else -> EmptyState("Usage unavailable", "Check your connection and permissions, then refresh.", Modifier.fillMaxWidth())
        }
      }
    }
  }
}

@Composable
private fun QuotaCard(account: UsageAccount, computers: String, clock: State<Long>) {
  val colors = Fast.colors
  val type = Fast.type
  val limits = account.limits
  val provider = providerName(account.driver)
  val name = account.displayName?.takeIf { it.isNotBlank() && !it.equals(provider, ignoreCase = true) }
  GroupedCard {
    Row(
      Modifier.fillMaxWidth().padding(16.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      ProviderMark(account.driver)
      Column(Modifier.weight(1f)) {
        Txt(listOfNotNull(provider, name, account.plan).joinToString(" · "), type.bodyMedium, colors.foreground)
        val identity = listOfNotNull(account.email, account.workspaceId).joinToString(" · ")
        if (identity.isNotEmpty()) Txt(identity, type.label, colors.foregroundMuted)
        Txt(computers, type.caption, colors.foregroundMuted)
      }
    }
    if (limits.restricted) {
      val reason = if (limits.usageAccessDenied) "Usage access denied" else "Allow usage access on this computer."
      Txt(reason, type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp))
      return@GroupedCard
    }
    if (limits.probeFailed && limits.windows.isNotEmpty()) {
      Txt(
        "Quota may be out of date · Last checked ${limits.checkedAt.localTime()}",
        type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
      )
    }
    for (window in limits.windows) {
      GroupedDivider()
      QuotaRow(window, clock)
    }
    if (limits.windows.isEmpty() && limits.resetCredits == null && !limits.zeroSpendCap) {
      val reason = if (limits.unavailable == "unsupported") "This provider doesn’t report quotas." else "Quota unavailable"
      Txt(reason, type.footnote, colors.foregroundMuted, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp))
    }
    if (limits.zeroSpendCap) {
      GroupedDivider()
      Txt("Spending limit set to $0", type.footnoteMedium, colors.dangerForeground, Modifier.padding(16.dp))
    }
    limits.resetCredits?.let {
      GroupedDivider()
      GroupedRow("Reset credits", value = "${it.availableCount} available")
    }
  }
}

@Composable
private fun QuotaRow(window: QuotaWindow, clock: State<Long>) {
  val colors = Fast.colors
  val type = Fast.type
  val color = when {
    window.usedPercent >= 95 -> colors.dangerForeground
    window.usedPercent >= 80 -> colors.warningForeground
    else -> colors.primaryText
  }
  val percent = BigDecimal.valueOf(window.usedPercent).stripTrailingZeros().toPlainString()
  val fraction = (window.usedPercent / 100).toFloat().coerceIn(0f, 1f)
  Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(window.label, type.footnoteMedium, colors.foreground, Modifier.weight(1f))
      Txt("$percent% used", type.footnoteMedium, color)
    }
    Box(
      Modifier.fillMaxWidth().height(6.dp).semantics { contentDescription = window.label }
        .progressSemantics(fraction).background(colors.border, CircleShape),
    ) {
      Spacer(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(color, CircleShape))
    }
    if (window.blocked) Txt("Limit reached", type.label, colors.dangerForeground)
    if (window.resetsAt.isPresent) Countdown(window, clock)
    if (window.overageAllowed) Txt("Overage allowed", type.label, colors.foregroundMuted)
  }
}

@Composable
private fun Countdown(window: QuotaWindow, clock: State<Long>) {
  val remaining = window.resetCountdown(clock.value) ?: return
  Txt(if (remaining == "now") "Resets now" else "Resets in $remaining", Fast.type.labelTnum, Fast.colors.foregroundMuted)
}

@Composable
private fun SummaryCard(
  usage: AggregatedUsage,
  days: Int,
  hostLabels: Map<EnvironmentId, String>,
  select: (Int) -> Unit,
) {
  val colors = Fast.colors
  val type = Fast.type
  val totals = usage.totals
  val counts = totals.tokens
  GroupedCard {
    Column(Modifier.padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt("Tokens & cost", type.bodyMedium, colors.foreground, Modifier.weight(1f))
        Row(Modifier.selectableGroup()) {
          for (option in listOf(7, 30)) {
            val selected = days == option
            Box(
              Modifier.size(Fast.size.touch).clip(CircleShape)
                .semantics { contentDescription = "Last $option days" }
                .selectable(selected, interactionSource = null, indication = FastPress, role = Role.RadioButton) { select(option) },
              contentAlignment = Alignment.Center,
            ) {
              Txt(
                "${option}d", type.footnoteMedium, if (selected) colors.primaryForeground else colors.foregroundMuted,
                Modifier.background(if (selected) colors.primary else colors.groupedCard, CircleShape).padding(8.dp, 4.dp),
              )
            }
          }
        }
      }
      val excluded = usage.hosts.filter { it.excludedFrom(usage.range) }
      if (excluded.isNotEmpty()) {
        val computers = excluded.joinToString(", ") { hostLabels[it.environment] ?: it.environment.value }
        Txt(
          "$computers · Totals incomplete. Refresh to match date ranges.",
          type.footnote, colors.warningForeground, Modifier.padding(bottom = 8.dp),
        )
      }
      if (usage.byProvider.isEmpty()) {
        val incomplete = excluded.isNotEmpty() || usage.hosts.any { it.status != UsageStatus.Online }
        val message = if (incomplete) "Usage unavailable" else "No usage in this period"
        Txt(message, type.footnote, colors.foregroundMuted)
        return@Column
      }
      Txt("${tokens(counts.totalTokens)} tokens", type.titleBold, colors.foreground)
      Txt("${tokens(counts.inputTokens)} input · ${tokens(counts.outputTokens)} output", type.labelTnum, colors.foregroundMuted)
      val cost = totals.price()?.let { "$it estimated cost" } ?: "Cost unavailable"
      Txt(cost, type.footnoteMedium, colors.primaryText, Modifier.padding(top = 8.dp))
      if (totals.unpricedRecords > 0) Txt("Some usage has no price.", type.label, colors.warningForeground)
    }
    for ((provider, total) in usage.byProvider) {
      GroupedDivider()
      GroupedRow(
        providerName(provider), subtitle = "${tokens(total.tokens.totalTokens)} tokens",
        value = total.price() ?: "Unpriced",
        leading = { ProviderMark(provider) },
      )
    }
  }
}
