package dev.deepu.fast.app.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.Canvas
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.usage.*
import java.math.BigDecimal
import kotlin.math.roundToInt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal fun Modifier.announceUsage() = semantics { liveRegion = LiveRegionMode.Polite }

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
  var metric by rememberSaveable { mutableStateOf(Metric.Limits) }
  var days by rememberSaveable { mutableIntStateOf(30) }
  val limitsList = rememberLazyListState()
  val historyList = rememberLazyListState()
  var more by remember { mutableStateOf(false) }
  var busy by remember { mutableStateOf(false) }
  var result by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()
  fun submit(env: EnvironmentId, action: UsageAction) {
    val send = state.actions[env] ?: return
    if (busy) return
    busy = true
    result = null
    scope.launch {
      try {
        result = send(action)
        monitor.refresh()
      } finally {
        busy = false
      }
    }
  }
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
      if (refreshing || busy) Txt(if (busy) "Updating…" else "Refreshing…", theme.type.label, theme.colors.foregroundMuted)
      Box {
        IconButton(Glyphs.Dots, "More", { more = true })
        FastMenu(more, { more = false }) {
          FastMenuItem("Refresh", enabled = !refreshing && !busy && state.onRefresh != null) {
            more = false
            state.onRefresh?.invoke()
          }
        }
      }
    }
    UsageMetrics(metric) { metric = it }
    if (metric != Metric.Limits) Periods(days) {
      days = it
      historyList.requestScrollToItem(0)
    }
    LazyColumn(
      Modifier.fillMaxSize(), state = if (metric == Metric.Limits) limitsList else historyList,
      contentPadding = PaddingValues(gutter, gutter, gutter, bottom + gutter),
      verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
    ) {
      if (metric != Metric.Limits) {
        history(usage, metric, days, hostLabels)
        return@LazyColumn
      }
      result?.let { item("action", "action") { Txt(it, theme.type.footnoteMedium, theme.colors.foreground, Modifier.announceUsage()) } }
      items(notices, key = { "notice:${it.first.value}" }, contentType = { "notice" }) { (_, notice) ->
        GroupedCard {
          Txt(notice, theme.type.footnote, theme.colors.warningForeground, Modifier.padding(theme.space.cardPad).announceUsage())
        }
      }
      for (host in hosts) {
        val env = host.environment
        val requests = host.snapshot?.let { snapshot ->
          (snapshot.summary?.accessRequests.orEmpty() + snapshot.accounts.filter {
            it.sourceId == null && !it.fromReport && it.limits.needsUsageAccess && !it.limits.usageAccessDenied
          }.map { UsageAccessRequest(it.id, it.driver, it.driver) }).distinctBy { it.instanceId }
        }.orEmpty()
        items(requests, key = { listOf("access", env.value, it.instanceId) }, contentType = { "access" }) { request ->
          AccessCard(request, hostLabels[env] ?: env.value, !busy && !refreshing && env in state.actions &&
            host.status == UsageStatus.AccessDenied) { submit(env, it) }
        }
      }
      usage.accounts.groupBy { it.account.driver }.forEach { (driver, accounts) ->
        if (accounts.size > 1) item("provider:$driver", "heading") {
          Txt("${providerName(driver)} · ${accounts.size} accounts", theme.type.footnoteMedium, theme.colors.foregroundMuted)
        }
        items(accounts, key = { it.cardKey() }, contentType = { "quota" }) { row ->
          val computers = row.environments.joinToString(" · ") { hostLabels[it] ?: it.value }
          val source = row.creditSource?.takeIf { it.environment in state.actions && !busy && !refreshing }
          QuotaCard(row.account, computers, clock, source, ::submit)
        }
      }
      if (usage.accounts.isEmpty() && hosts.none { !it.snapshot?.summary?.accessRequests.isNullOrEmpty() }) item(key = "empty", contentType = "empty") {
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
private fun QuotaCard(
  account: UsageAccount, computers: String, clock: State<Long>, source: CreditSource?,
  submit: (EnvironmentId, UsageAction) -> Unit,
) {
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
      Txt(reason, type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).announceUsage())
      return@GroupedCard
    }
    if (limits.probeFailed && limits.windows.isNotEmpty()) {
      Txt(
        "Quota may be out of date · Last checked ${limits.checkedAt.localTime()}",
        type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).announceUsage(),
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
      Txt("Spending limit set to $0", type.footnoteMedium, colors.dangerForeground, Modifier.padding(16.dp).announceUsage())
    }
    limits.resetCredits?.let {
      GroupedDivider()
      CreditOptions(it, source, submit)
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
  var expanded by remember(window.id) { mutableStateOf(false) }
  val remaining = window.remainingPercent.coerceIn(0.0, 100.0)
  val percent = remember(remaining) {
    BigDecimal.valueOf(remaining).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
  }
  val fraction = (remaining / 100).toFloat()
  val target = window.evenRemaining(clock.value)
  val targetLabel = target?.let { "Even pace · ${it.roundToInt()}% left" }
  val tick = with(LocalDensity.current) { 2.dp.toPx() }
  val pace = when (window.pace(clock.value)) {
    Pace.Under -> "Under pace"
    Pace.On -> "On pace"
    Pace.Ahead -> "Ahead of pace"
    null -> null
  }
  Column(Modifier.fillMaxWidth().semantics {
    role = Role.Button
    val state = if (expanded) "Expanded" else "Collapsed"
    stateDescription = if (targetLabel != null && !expanded) "$state. $targetLabel" else state
  }.tap { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(window.label, type.bodyMedium, colors.foreground, Modifier.weight(1f))
      Txt("$percent% left", type.footnoteMedium, color)
    }
    Canvas(Modifier.fillMaxWidth().height(7.dp).semantics { contentDescription = window.label }.progressSemantics(fraction)) {
      val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
      drawRoundRect(colors.border, cornerRadius = radius)
      drawRoundRect(color, size = size.copy(width = size.width * fraction), cornerRadius = radius)
      if (target != null) {
        val x = size.width * target.toFloat() / 100
        drawLine(colors.foreground, androidx.compose.ui.geometry.Offset(x, -tick),
          androidx.compose.ui.geometry.Offset(x, size.height + tick), tick)
      }
    }
    if (window.blocked) Txt("Limit reached", type.label, colors.dangerForeground, Modifier.announceUsage())
    val reset = window.resetCountdown(clock.value)
    if (reset != null) Row {
      Txt(if (reset == "now") "Resets now" else "Resets in $reset", type.labelTnum, colors.foregroundMuted, Modifier.weight(1f))
      if (pace != null) Txt(pace, type.labelMedium, colors.foregroundMuted)
    }
    if (window.overageAllowed) Txt("Overage allowed", type.label, colors.foregroundMuted)
    if (expanded) {
      val used = remember(window.usedPercent) { BigDecimal.valueOf(window.usedPercent).stripTrailingZeros().toPlainString() }
      Txt("$used% used", type.footnote, colors.foreground)
      if (targetLabel != null) Txt(targetLabel, type.label, colors.foregroundMuted)
      if (window.resetsAt.isPresent) Txt("Resets ${window.resetsAt.localTime()}", type.label, colors.foregroundMuted)
      if (window.modelIds.isNotEmpty()) Txt(window.modelIds.joinToString(), type.label, colors.foregroundMuted)
    }
  }
}
