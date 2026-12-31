package dev.deepu.fast.app.usage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.usage.*
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class UsageState(val monitor: UsageMonitor, val onRefresh: (() -> Unit)?)

/**
 * [fetch] reads server.getConfig ({}) and server.getUsageSummary (range, resolution = day,
 * ifRevision = previous?.revision) on one confirmed session. Decode with UsageCodec.accounts
 * and UsageCodec.summary(text, previous), returning ToolResult.Ok(snapshot, session).
 */
@Composable
fun rememberUsageState(
  core: T3Core,
  environments: List<EnvironmentModel>,
  fetch: suspend (EnvironmentId, UsageRange, UsageSummary?) -> ToolResult<UsageSnapshot>,
): UsageState {
  val scope = rememberCoroutineScope()
  val currentFetch = rememberUpdatedState(fetch)
  val monitor = remember(core) {
    UsageMonitor(scope) { environment, previous ->
      val zone = ZoneId.systemDefault()
      val today = LocalDate.now(zone)
      val range = UsageRange(today.minusDays(29).toString(), today.toString(), zone.id)
      currentFetch.value(environment, range, previous?.takeIf { it.range == range && !it.filtered })
    }
  }
  val sessions = environments.associate { host ->
    host.id to key(host.id) {
      core.shell(host.id)?.let { shell ->
        remember(shell) { shell.map { it.confirmedSession }.distinctUntilChanged() }
          .collectAsStateWithLifecycle(shell.value.confirmedSession).value
      }
    }
  }
  LaunchedEffect(monitor, sessions) { monitor.setHosts(sessions) }
  val hasSession = sessions.values.any { it != null }
  return remember(monitor, hasSession) {
    if (hasSession) UsageState(monitor) { scope.launch { monitor.refresh() } }
    else UsageState(monitor, null)
  }
}

internal fun AccountUsage.cardKey() = listOf(
  account.driver, account.sourceId, account.id, account.fromReport, account.workspaceId,
  environments.map { it.value },
)

internal fun HostUsage.excludedFrom(range: UsageRange?): Boolean {
  val reported = snapshot?.summary?.range ?: return false
  return reported != range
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
