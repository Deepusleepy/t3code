package dev.deepu.fast.app.usage

import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import dev.deepu.fast.core.engine.SessionIdentity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

private fun usageRange(): UsageRange {
  val zone = ZoneId.systemDefault()
  val today = LocalDate.now(zone)
  return UsageRange(today.minusDays(89).toString(), today.toString(), zone.id)
}

internal class UsageModel : ViewModel() {
  private var core: T3Core? = null
  private var sessions: Map<EnvironmentId, SessionIdentity?> = emptyMap()
  private var range: UsageRange? = null
  private var current: UsageMonitor? = null

  fun get(client: T3Core, hosts: Map<EnvironmentId, SessionIdentity?>, period: UsageRange, create: () -> UsageMonitor): UsageMonitor {
    if (client !== core || hosts != sessions || range != period) {
      core = client
      sessions = hosts
      range = period
      current = create()
    }
    return checkNotNull(current)
  }
}

class UsageState(val monitor: UsageMonitor, val onRefresh: (() -> Unit)?) {
  internal var actions: Map<EnvironmentId, suspend (UsageAction) -> String> = emptyMap()
}

@Composable
fun rememberUsageState(
  core: T3Core,
  environments: List<EnvironmentModel>,
  fetch: suspend (EnvironmentId, UsageRange, UsageSummary?) -> ToolResult<UsageSnapshot>,
): UsageState {
  val scope = rememberCoroutineScope()
  val sessions = environments.associate { host ->
    host.id to key(host.id) {
      core.shell(host.id)?.let { shell ->
        remember(shell) { shell.map { it.confirmedSession }.distinctUntilChanged() }
          .collectAsStateWithLifecycle(shell.value.confirmedSession).value
      }
    }
  }
  val owner = LocalView.current.findViewTreeViewModelStoreOwner()
  val holder = remember(owner) { owner?.let { ViewModelProvider(it)[UsageModel::class.java] } }
  val range = usageRange()
  val monitor = remember(core, holder, sessions, range) {
    val create = {
      UsageMonitor(holder?.viewModelScope ?: scope) { environment, previous ->
        val current = usageRange()
        fetch(environment, current, previous?.takeIf { it.range == current && !it.filtered })
      }
    }
    holder?.get(core, sessions, range, create) ?: create()
  }
  LaunchedEffect(monitor, sessions) { monitor.setHosts(sessions) }
  val hasSession = sessions.values.any { it != null }
  return remember(monitor, sessions) {
    val state =
      if (hasSession) UsageState(monitor) { scope.launch { monitor.refresh() } }
      else UsageState(monitor, null)
    state.actions = sessions.mapNotNull { (env, session) ->
      session?.let { core.usageActions(env, it) }?.let { env to it }
    }.toMap()
    state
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
