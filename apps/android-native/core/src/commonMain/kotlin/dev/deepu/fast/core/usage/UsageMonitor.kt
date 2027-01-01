package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.RefreshWindow
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class UsageMonitor(
  private val scope: CoroutineScope,
  private val fetch: suspend (EnvironmentId, UsageSummary?) -> ToolResult<UsageSnapshot>,
) {
  private val lock = Mutex()
  private val freshness = RefreshWindow<EnvironmentId>()
  private val sessions = mutableMapOf<EnvironmentId, SessionIdentity?>()
  private val jobs = mutableMapOf<EnvironmentId, Job>()
  private val rows = mutableMapOf<EnvironmentId, HostUsage>()
  private val state = MutableStateFlow<List<HostUsage>>(emptyList())
  val hosts = state.asStateFlow()
  private var visible = false
  private var foreground = true
  private var closed = false

  suspend fun setHosts(current: Map<EnvironmentId, SessionIdentity?>) = lock.withLock {
    if (closed) return@withLock
    for (env in sessions.keys - current.keys) remove(env)
    for ((env, session) in current) {
      if (sessions.containsKey(env) && sessions[env] === session) continue
      stop(env)
      freshness.invalidate(env)
      sessions[env] = session
      val status = if (session == null) UsageStatus.Disconnected else UsageStatus.Stale
      rows[env] = HostUsage(env, status, rows[env]?.snapshot)
      if (visible && foreground) start(env)
    }
    publish()
  }

  suspend fun setVisible(value: Boolean) = lock.withLock {
    if (closed || visible == value) return@withLock
    visible = value
    updateDemand()
  }

  suspend fun setForeground(value: Boolean) = lock.withLock {
    if (closed || foreground == value) return@withLock
    foreground = value
    updateDemand()
  }

  suspend fun refresh() = lock.withLock {
    if (closed || !foreground) return@withLock
    sessions.keys.forEach(::start)
    publish()
  }

  suspend fun forget(environment: EnvironmentId) = lock.withLock {
    remove(environment)
    publish()
  }

  suspend fun close() = lock.withLock {
    closed = true
    sessions.keys.toList().forEach(::remove)
    publish()
  }

  private fun updateDemand() {
    for (env in sessions.keys) {
      if (!visible || !foreground) stop(env)
      else if (!freshness.fresh(env)) start(env)
    }
    publish()
  }

  private fun remove(env: EnvironmentId) {
    stop(env)
    freshness.invalidate(env)
    sessions.remove(env)
    rows.remove(env)
  }

  private fun stop(env: EnvironmentId) {
    jobs.remove(env)?.cancel()
  }

  private fun publish() {
    state.value = rows.values.map { it.copy(refreshing = it.environment in jobs) }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun start(env: EnvironmentId) {
    val session = sessions[env] ?: return
    if (env in jobs || !scope.isActive) return
    freshness.invalidate(env)
    val previous = rows.getValue(env)
    jobs[env] = scope.launch(start = CoroutineStart.ATOMIC) {
      val request = coroutineContext.job
      var next = previous.copy(status = UsageStatus.Stale)
      try {
        ensureActive()
        val result = fetch(env, previous.snapshot?.summary)
        ensureActive()
        next = when (result) {
          is ToolResult.Ok -> if (result.session === session) previous.updated(result.value) else next
          ToolResult.Denied -> HostUsage(env, UsageStatus.AccessDenied)
          ToolResult.Disconnected -> previous.copy(status = UsageStatus.Disconnected)
          else -> next
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        next = previous.copy(status = UsageStatus.Stale)
      } finally {
        withContext(NonCancellable) {
          lock.withLock {
            if (jobs[env] === request) {
              jobs.remove(env)
              if (request.isActive) {
                rows[env] = next
                if (next.status == UsageStatus.Online) freshness.loaded(env)
              }
              publish()
            }
          }
        }
      }
    }
  }
}

private fun HostUsage.updated(value: UsageSnapshot): HostUsage {
  val accounts = value.accounts.map { account ->
    val limits = account.limits
    if (limits.unavailable != "probeFailed" || limits.restricted || limits.windows.isNotEmpty()) return@map account
    val identified = !account.email.isNullOrBlank() || !account.workspaceId.isNullOrBlank() ||
      !limits.credentialFingerprint.isNullOrBlank()
    if (!account.isNative || !identified) return@map account
    val prior = snapshot?.accounts?.find {
      !it.limits.restricted && it.limits.windows.isNotEmpty() &&
        it.isNative && it.driver == account.driver && it.id == account.id &&
        it.workspaceId == account.workspaceId && it.email.equals(account.email, ignoreCase = true) &&
        it.limits.credentialFingerprint == limits.credentialFingerprint
    } ?: return@map account
    account.copy(limits = limits.copy(windows = prior.limits.windows))
  }
  val status = when {
    accounts.any { it.limits.restricted } || !value.summary?.accessRequests.isNullOrEmpty() -> UsageStatus.AccessDenied
    accounts.any { it.limits.unavailable == "probeFailed" } ||
      value.summary?.sources?.any { it.refreshing || it.status == "failed" || it.status == "partial" } == true -> UsageStatus.Stale
    else -> UsageStatus.Online
  }
  return HostUsage(environment, status, value.copy(accounts = accounts))
}
