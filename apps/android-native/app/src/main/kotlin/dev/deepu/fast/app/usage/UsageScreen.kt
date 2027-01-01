package dev.deepu.fast.app.usage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.usage.*
import java.math.BigDecimal
import kotlin.math.roundToInt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
        result = send(action).usageLabel() ?: "Check usage for the latest status."
        monitor.refresh()
      } finally {
        busy = false
      }
    }
  }
  UsageContent(hosts, hostLabels, modifier, bottom, busy = busy, result = result,
    actions = state.actions.keys, refresh = state.onRefresh, submit = ::submit)
}

@Composable
internal fun UsageContent(
  allHosts: List<HostUsage>,
  labels: Map<EnvironmentId, String>,
  modifier: Modifier = Modifier,
  bottom: Dp = 0.dp,
  initial: Metric = Metric.Limits,
  busy: Boolean = false,
  result: String? = null,
  actions: Set<EnvironmentId> = emptySet(),
  refresh: (() -> Unit)? = null,
  submit: (EnvironmentId, UsageAction) -> Unit = { _, _ -> },
) {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  var metric by rememberSaveable(initial) { mutableStateOf(initial) }
  var days by rememberSaveable { mutableIntStateOf(30) }
  var selected by rememberSaveable { mutableStateOf<String?>(null) }
  val limitsList = rememberLazyListState()
  val historyList = rememberLazyListState()
  val workspaces = remember(allHosts) {
    allHosts.flatMap { it.snapshot?.accounts.orEmpty() }.mapNotNull { it.workspaceId?.takeIf(String::isNotBlank) }.toSet()
  }
  val hostLabels = remember(allHosts, labels) {
    allHosts.mapIndexed { index, host ->
      val label = labels[host.environment]?.usageLabel()?.takeUnless { text -> workspaces.any { text.contains(it, ignoreCase = true) } }
      host.environment to (label ?: "Computer ${index + 1}")
    }.toMap()
  }
  val filter = hostLabels.keys.find { it.value == selected }
  val hosts = remember(allHosts, filter) { allHosts.filter { filter == null || it.environment == filter } }
  val usage = remember(hosts, days) { usageForDays(hosts, days) }
  val refreshing = hosts.any { it.refreshing }
  val notices = remember(hosts, hostLabels) {
    hosts.mapNotNull { host ->
      val id = host.environment
      host.notice(hostLabels.computer(id))?.let { id to it }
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
  val canvas = FastSurface.Usage.canvas(theme.colors.isDark)
  val source = LocalGlassBackdrop.current ?: rememberGlassBackdrop()
  val boundary = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 60.dp
  val limits = metric == Metric.Limits
  val controls = boundary + if (limits) 58.dp else 114.dp
  Box(modifier.fillMaxSize().background(canvas)) {
    CompositionLocalProvider(LocalWorkspaces provides workspaces) {
      Backdrop(source, background = canvas) {
        LazyColumn(
          Modifier.fillMaxSize().padding(top = controls).clipToBounds(),
          state = if (limits) limitsList else historyList,
          contentPadding = PaddingValues(gutter, if (limits) 16.dp else 9.dp, gutter, bottom + gutter),
          verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          if (metric != Metric.Limits) {
            history(usage, metric, days, hostLabels)
            return@LazyColumn
          }
          result?.let { item("action", "action") { Txt(it.displayLabel() ?: "Check usage for the latest status.", theme.type.footnoteMedium, theme.colors.foreground, Modifier.announceUsage()) } }
          items(notices, key = { "notice:${it.first.value}" }, contentType = { "notice" }) { (_, notice) ->
            UsageCard {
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
            items(requests, key = { "access:${env.value.length}:${env.value}:${it.instanceId}" }, contentType = { "access" }) { request ->
              AccessCard(request, hostLabels.computer(env), !busy && !refreshing && env in actions &&
                host.status == UsageStatus.AccessDenied) { submit(env, it) }
            }
          }
          usage.accounts.groupBy { it.account.driver }.forEach { (driver, accounts) ->
            if (accounts.canPool()) {
              item("pool:$driver", "pool") { QuotaPool(accounts, hostLabels, clock) }
              return@forEach
            }
            if (accounts.size > 1) item("provider:$driver", "heading") {
              Txt("${usageProvider(driver)} · ${accounts.size} accounts", theme.type.footnoteMedium, theme.colors.foregroundMuted)
            }
            itemsIndexed(accounts, key = { _, row -> row.cardKey() }, contentType = { _, _ -> "quota" }) { index, row ->
              val computers = row.environments.joinToString(" · ") { hostLabels.computer(it) }
              val source = row.creditSource?.takeIf { it.environment in actions && !busy && !refreshing }
              val title = row.account.usageTitle(if (accounts.size > 1) index + 1 else null)
              QuotaCard(row.account, title, computers, clock, source, submit)
            }
          }
          if (usage.accounts.isEmpty() && hosts.none { !it.snapshot?.summary?.accessRequests.isNullOrEmpty() }) item(key = "empty", contentType = "empty") {
            when {
              hosts.isEmpty() -> EmptyState("No computers paired", "Pair a computer to see usage and quotas.", Modifier.fillMaxWidth())
              refreshing -> UsageCard {
                Column(Modifier.padding(theme.space.cardPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                  Txt("Checking usage…", theme.type.bodyMedium, theme.colors.foregroundMuted)
                  Spacer(Modifier.fillMaxWidth().height(6.dp).background(theme.colors.border, CircleShape))
                }
              }
              hosts.all { it.status == UsageStatus.Online } ->
                EmptyState("No usage yet", "Usage will appear when a provider reports it.", Modifier.fillMaxWidth())
              refresh == null ->
                EmptyState("Usage unavailable", "Reconnect a computer to check usage.", Modifier.fillMaxWidth())
              else -> EmptyState("Usage unavailable", "Check your connection and permissions, then refresh.", Modifier.fillMaxWidth())
            }
          }
        }
      }
    }
    CompositionLocalProvider(LocalGlassBackdrop provides source) {
      HeaderGuard(canvas, boundary, thread = false, usage = true)
      Column(Modifier.statusBarsPadding()) {
        UsageHeader(hostLabels, filter, { selected = it?.value }, busy, refreshing, refresh)
        UsageMetrics(metric) { metric = it }
        if (!limits) Periods(days) {
          days = it
          historyList.requestScrollToItem(0)
        }
      }
    }
  }
}

private fun List<AccountUsage>.canPool(): Boolean {
  if (size < 2) return false
  val first = first().account.limits.windows
  return first.isNotEmpty() && all { row ->
    val limits = row.account.limits
    !limits.restricted && !limits.probeFailed && !limits.zeroSpendCap && limits.resetCredits == null &&
      limits.windows.map { it.kind to it.label }.toSet().size == first.size && limits.windows.size == first.size && limits.windows.all { window ->
        !window.blocked && !window.overageAllowed && first.any { it.kind == window.kind && it.label == window.label }
      }
  } && first.distinctBy { it.kind to it.label }.size == first.size
}

@Composable
private fun QuotaPool(accounts: List<AccountUsage>, labels: Map<EnvironmentId, String>, clock: State<Long>) {
  val driver = accounts.first().account.driver
  UsageCard {
    QuotaHeading(driver, usageProvider(driver), "${accounts.size} accounts")
    accounts.first().account.limits.windows.forEachIndexed { index, window ->
      if (index > 0) SettingDivider(18.dp)
      val members = accounts.map { row -> row.account.limits.windows.first { it.kind == window.kind && it.label == window.label } }
      val upcoming = members.filter { it.resetsAt.epochMs > clock.value && it.usedPercent > 0 }
      val next = upcoming.minByOrNull { it.resetsAt.epochMs } ?: window
      val mean = next.copy(usedPercent = members.map { it.usedPercent }.average())
      val targets = members.mapNotNull { it.evenRemaining(clock.value) }
      QuotaRow(driver, mean, clock, targets.takeIf { it.size == members.size }?.average()) {
        accounts.forEachIndexed { i, row ->
          Txt(row.account.usageTitle(i + 1), Fast.type.bodyMedium, Fast.colors.foreground)
          Txt(row.environments.joinToString(" · ") { labels.computer(it) }, Fast.type.label, Fast.colors.foregroundMuted)
          QuotaRow(driver, members[i], clock)
        }
      }
    }
  }
}

@Composable
private fun QuotaHeading(driver: String, title: String, detail: String) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 18.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    ProviderMark(driver, size = 20.dp)
    Txt(title, Fast.type.secondaryHeader, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
    Txt(detail, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.widthIn(max = 124.dp), maxLines = 2)
  }
}

@Composable
private fun QuotaCard(
  account: UsageAccount, title: String, computers: String, clock: State<Long>, source: CreditSource?,
  submit: (EnvironmentId, UsageAction) -> Unit,
) {
  val colors = Fast.colors
  val type = Fast.type
  val limits = account.limits
  UsageCard {
    val personal = account.displayName?.lowercase() in listOf("personal", "work")
    QuotaHeading(account.driver, if (personal) usageProvider(account.driver) else title,
      if (personal) title.substringAfter(" · ") else computers)
    if (limits.restricted || limits.probeFailed || limits.windows.isEmpty()) Spacer(Modifier.height(12.dp))
    if (limits.restricted) {
      val reason = if (limits.usageAccessDenied) "Usage access denied" else "Allow usage access on this computer."
      Txt(reason, type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).announceUsage())
      return@UsageCard
    }
    if (limits.probeFailed && limits.windows.isNotEmpty()) {
      Txt(
        "Quota may be out of date · Last checked ${limits.checkedAt.localTime()}",
        type.footnote, colors.warningForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).announceUsage(),
      )
    }
    val windows = remember(limits.windows) {
      limits.windows.sortedWith(compareByDescending<QuotaWindow> { it.blocked }.thenBy { it.windowDurationMins ?: Long.MAX_VALUE }
        .thenBy { it.label.length })
    }
    windows.forEachIndexed { index, window ->
      if (index > 0) SettingDivider(18.dp)
      QuotaRow(account.driver, window, clock)
    }
    if (limits.windows.isEmpty() && limits.resetCredits == null && !limits.zeroSpendCap) {
      val reason = if (limits.unavailable == "unsupported") "This provider doesn’t report quotas." else "Quota unavailable"
      Txt(reason, type.footnote, colors.foregroundMuted, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp))
    }
    if (limits.zeroSpendCap) {
      SettingDivider()
      Txt("Spending limit set to $0", type.footnoteMedium, colors.dangerForeground, Modifier.padding(18.dp).announceUsage())
    }
    limits.resetCredits?.let {
      SettingDivider()
      CreditOptions(it, source, title, submit)
    }
  }
}

@Composable
private fun QuotaRow(
  driver: String, window: QuotaWindow, clock: State<Long>, target: Double? = window.evenRemaining(clock.value),
  members: (@Composable () -> Unit)? = null,
) {
  val colors = Fast.colors
  val type = Fast.type
  val color = when {
    window.usedPercent >= 95 -> colors.dangerForeground
    window.usedPercent >= 80 -> colors.warningForeground
    else -> providerColor(driver, colors.isDark).copy(alpha = .88f)
  }
  var expanded by remember(window.id) { mutableStateOf(false) }
  val label = window.label.displayLabel() ?: "Quota"
  val remaining = window.remainingPercent.coerceIn(0.0, 100.0)
  val percent = remember(remaining) {
    BigDecimal.valueOf(remaining).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
  }
  val fraction = (remaining / 100).toFloat()
  val targetLabel = target?.let { "Even pace · ${it.roundToInt()}% left" }
  val tick = with(LocalDensity.current) { 2.dp.toPx() }
  val pace = when {
    target == null -> null
    remaining - target > 5 -> "Under pace"
    remaining - target < -5 -> "Ahead of pace"
    else -> "On pace"
  }
  Column(Modifier.fillMaxWidth().semantics {
    role = Role.Button
    val state = if (expanded) "Expanded" else "Collapsed"
    stateDescription = if (targetLabel != null && !expanded) "$state. $targetLabel" else state
  }.fastClickable(FastPressFeedback.Row) { expanded = !expanded }.padding(horizontal = 18.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
      Txt(label, type.body, colors.foreground, Modifier.weight(1f))
      Txt("$percent% left", type.bodyBold, colors.foreground)
      Icon(if (expanded) Glyphs.ChevronUp else if (members != null) Glyphs.ChevronDown else Glyphs.ChevronRight,
        colors.foregroundMuted, 14.dp)
    }
    Canvas(Modifier.fillMaxWidth().height(7.dp).semantics { contentDescription = label }.progressSemantics(fraction)) {
      val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
      drawRoundRect(colors.border, cornerRadius = radius)
      drawRoundRect(color, size = size.copy(width = size.width * fraction), cornerRadius = radius)
      if (target != null) {
        val x = size.width * target.toFloat() / 100
        val start = androidx.compose.ui.geometry.Offset(x, -tick * 1.5f)
        val end = androidx.compose.ui.geometry.Offset(x, size.height + tick * 1.5f)
        drawLine(colors.card, start, end, tick * 2.5f)
        drawLine(colors.foreground, start, end, tick * 1.25f)
      }
    }
    if (window.blocked) Txt("Limit reached", type.label, colors.dangerForeground, Modifier.announceUsage())
    val reset = window.resetCountdown(clock.value)
    if (reset != null) Row {
      Txt(if (reset == "now") "Resets now" else if (members != null) "Next reset in $reset" else "Resets in $reset", type.labelTnum, colors.foregroundMuted, Modifier.weight(1f))
      if (pace != null) Txt(pace, type.labelMedium, colors.foregroundMuted)
    }
    if (window.overageAllowed) Txt("Overage allowed", type.label, colors.foregroundMuted)
    if (expanded && members != null) members()
    else if (expanded) {
      val used = remember(window.usedPercent) { BigDecimal.valueOf(window.usedPercent).stripTrailingZeros().toPlainString() }
      Txt("$used% used", type.footnote, colors.foreground)
      if (targetLabel != null) Txt(targetLabel, type.label, colors.foregroundMuted)
      if (window.resetsAt.isPresent) Txt("Resets ${window.resetsAt.localTime()}", type.label, colors.foregroundMuted)
      val models = window.modelIds.mapNotNull { it.displayLabel() }
      if (models.isNotEmpty()) Txt(models.joinToString(), type.label, colors.foregroundMuted)
    }
  }
}
