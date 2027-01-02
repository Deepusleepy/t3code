package dev.deepu.fast.app.usage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.usage.*
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal fun usageRange(): UsageRange {
  val zone = ZoneId.systemDefault()
  val today = LocalDate.now(zone)
  return UsageRange(today.minusDays(89).toString(), today.toString(), zone.id)
}

@Stable
class UsageState internal constructor(
  val monitor: UsageMonitor,
  val onRefresh: (() -> Unit)?,
  internal val actions: Map<EnvironmentId, suspend (UsageAction) -> String>,
) {
  constructor(monitor: UsageMonitor, onRefresh: (() -> Unit)?) : this(monitor, onRefresh, emptyMap())
}

@Composable
fun rememberUsageState(
  core: T3Core,
  environments: List<EnvironmentModel>,
  monitor: UsageMonitor? = null,
): UsageState {
  val activeMonitor = monitor ?: remember(core) { core.usageMonitor(usageRange()) }
  val scope = rememberCoroutineScope()
  val sessions = environments.associate { host ->
    host.id to key(host.id) {
      core.shell(host.id)?.let { shell ->
        remember(shell) { shell.map { it.confirmedSession }.distinctUntilChanged() }
          .collectAsStateWithLifecycle(shell.value.confirmedSession).value
      }
    }
  }
  if (!activeMonitor.managesHosts) LaunchedEffect(activeMonitor, sessions) { activeMonitor.setHosts(sessions) }
  val hasSession = sessions.values.any { it != null }
  return remember(activeMonitor, sessions) {
    val actions = sessions.mapNotNull { (env, session) ->
      session?.let { core.usageActions(env, it) }?.let { env to it }
    }.toMap()
    if (hasSession) UsageState(activeMonitor, { scope.launch { activeMonitor.refresh() } }, actions)
    else UsageState(activeMonitor, null, actions)
  }
}

internal fun AccountUsage.cardKey(): String = buildString {
  append(account.driver).append('|').append(account.sourceId.orEmpty()).append('|')
    .append(account.id).append('|').append(account.fromReport).append('|')
    .append(account.workspaceId.orEmpty())
  for (env in environments) append('|').append(env.value)
}

internal fun HostUsage.excludedFrom(range: UsageRange?): Boolean {
  val reported = snapshot?.summary?.range ?: return false
  return reported != range
}

internal fun HostUsage.forHistory(): HostUsage {
  val report = snapshot?.summary
  val historyStatus = when {
    status == UsageStatus.Disconnected -> status
    report != null && report.accessRequests.isNotEmpty() -> UsageStatus.AccessDenied
    snapshot?.historyFailed == true || report == null ||
      report.sources.any { it.refreshing || it.status == "partial" || it.status == "failed" } -> UsageStatus.Stale
    else -> UsageStatus.Online
  }
  return copy(status = historyStatus, refreshing = loadingHistory)
}

internal fun usageForDays(hosts: List<HostUsage>, days: Int): AggregatedUsage {
  val range = hosts.mapNotNull { it.snapshot?.summary }.maxByOrNull { it.readAt }?.range
    ?: return UsageAggregator.aggregate(hosts)
  val start = try {
    LocalDate.parse(range.untilDay).minusDays(days - 1L).toString()
  } catch (_: DateTimeException) {
    return UsageAggregator.aggregate(hosts, range)
  }
  if (start <= range.sinceDay) return UsageAggregator.aggregate(hosts, range)
  val filtered = hosts.map { host ->
    val snapshot = host.snapshot ?: return@map host
    val summary = snapshot.summary ?: return@map host
    if (summary.range != range) return@map host
    val slice = summary.copy(buckets = summary.buckets.filter { it.day in start..range.untilDay })
    host.copy(snapshot = snapshot.copy(summary = slice))
  }
  return UsageAggregator.aggregate(filtered, range)
}
