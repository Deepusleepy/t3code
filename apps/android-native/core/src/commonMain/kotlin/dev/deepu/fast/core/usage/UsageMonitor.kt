package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val refreshLimits = Rpc<Boolean, Unit>("server.refreshProviders", { fresh, out ->
  out.append("""{"limitsOnly":true,"fresh":$fresh}""")
}) { it.skipValue() }

fun T3Core.usageMonitor(range: UsageRange): UsageMonitor {
  val registry = runtime as Registry
  return registry.usageMonitor(range).also { it.probe = registry::probeLimits }
}

private suspend fun Registry.probeLimits(env: EnvironmentId, identity: SessionIdentity, fresh: Boolean): Boolean {
  val engine = engines.firstOrNull { it.owner.env == env } ?: return false
  val port = port(env) ?: return false
  val session = port.sessions.value ?: return false
  return port.callOn(session, refreshLimits, fresh) {
    engine.grantLease.isCurrent && engine.permissions.allows("orchestration:read") &&
      engine.shell.value.confirmedSession === identity && port.sessions.value === session
  } is Outcome.Ok
}

internal class UsageProgress(
  val refresh: Boolean,
  val send: suspend (UsageSnapshot, Boolean) -> Unit,
) : AbstractCoroutineContextElement(Key) {
  companion object Key : CoroutineContext.Key<UsageProgress>
}

class UsageMonitor(
  private val scope: CoroutineScope,
  private val fetch: suspend (EnvironmentId, UsageSummary?) -> ToolResult<UsageSnapshot>,
) {
  internal var probe: (suspend (EnvironmentId, SessionIdentity, Boolean) -> Boolean)? = null
  internal var restore: (suspend (EnvironmentId) -> UsageSnapshot?)? = null
  internal var history: (suspend (EnvironmentId, UsageSummary?) -> ToolResult<UsageSummary>)? = null
  internal var observer: Job? = null
  val managesHosts get() = restore != null
  private val parallel = Semaphore(3)
  private val histories = mutableMapOf<EnvironmentId, Job>()
  private val historyFreshness = RefreshWindow<EnvironmentId>()
  private var needsHistory = false
  private val lock = Mutex()
  private val freshness = RefreshWindow<EnvironmentId>()
  private val sessions = mutableMapOf<EnvironmentId, SessionIdentity?>()
  private val jobs = mutableMapOf<EnvironmentId, Job>()
  private val restores = mutableMapOf<EnvironmentId, Job>()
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
      if (foreground) {
        if (visible) start(env)
        else if (restore != null && rows[env]?.snapshot == null) startRestore(env)
      }
    }
    publish()
  }

  suspend fun setVisible(value: Boolean) = lock.withLock {
    if (closed || visible == value) return@withLock
    visible = value
    if (value) updateDemand() else needsHistory = false
  }

  suspend fun setHistoryVisible(value: Boolean) = lock.withLock {
    if (closed) return@withLock
    needsHistory = value
    if (value && foreground) sessions.keys.forEach { startHistory(it) }
    publish()
  }

  suspend fun setForeground(value: Boolean) = lock.withLock {
    if (closed || foreground == value) return@withLock
    foreground = value
    updateDemand()
  }

  suspend fun refresh() = lock.withLock {
    if (closed || !foreground) return@withLock
    sessions.keys.forEach {
      if (needsHistory && history != null) startHistory(it, force = true) else start(it, refresh = true)
    }
    publish()
  }

  suspend fun forget(environment: EnvironmentId) = lock.withLock {
    remove(environment)
    publish()
  }

  suspend fun close() = lock.withLock {
    closed = true
    observer?.cancel()
    sessions.keys.toList().forEach(::remove)
    publish()
  }

  private fun updateDemand() {
    for (env in sessions.keys) {
      if (!foreground) stop(env)
      else if (visible) {
        if (!freshness.fresh(env)) start(env)
        if (needsHistory) startHistory(env)
      } else if (restore != null && rows[env]?.snapshot == null) {
        startRestore(env)
      }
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
    restores.remove(env)?.cancel()
    histories.remove(env)?.cancel()
    historyFreshness.invalidate(env)
  }

  private fun publish() {
    state.value = rows.values.map { it.copy(refreshing = it.environment in jobs, loadingHistory = it.environment in histories) }
  }

  private fun startHistory(env: EnvironmentId, force: Boolean = false) {
    val read = history ?: return
    val session = sessions[env] ?: return
    val previous = rows[env]?.snapshot ?: return
    if (env in histories || !force && historyFreshness.fresh(env)) return
    val job = scope.launch(start = CoroutineStart.LAZY) {
      val request = coroutineContext.job
      val result = try {
        read(env, previous.summary)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        ToolResult.Malformed
      }
      lock.withLock {
        if (histories[env] !== request || sessions[env] !== session) return@withLock
        histories.remove(env)
        val current = rows[env]
        val snapshot = current?.snapshot
        if (snapshot != null) {
          val next = when {
            result is ToolResult.Ok && result.session === session -> {
              if (result.value.sources.none { it.refreshing || it.status in setOf("partial", "failed") }) historyFreshness.loaded(env)
              snapshot.copy(summary = result.value, historyFailed = false)
            }
            result == ToolResult.Denied -> snapshot.copy(summary = null, historyFailed = true)
            else -> snapshot.copy(historyFailed = true)
          }
          rows[env] = current.copy(snapshot = next)
        }
        publish()
      }
    }
    histories[env] = job
    job.start()
  }

  private fun startRestore(env: EnvironmentId) {
    val load = restore ?: return
    if (rows[env]?.snapshot != null || env in jobs || env in restores || !scope.isActive) return
    val job = scope.launch(start = CoroutineStart.LAZY) {
      val request = coroutineContext.job
      val cached = try {
        load(env)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }
      withContext(NonCancellable) {
        lock.withLock {
          if (restores[env] !== request) return@withLock
          restores.remove(env)
          if (request.isActive && cached != null) {
            val current = rows[env]
            if (current != null && current.snapshot == null) {
              rows[env] = current.copy(snapshot = cached)
              publish()
            }
          }
        }
      }
    }
    restores[env] = job
    job.start()
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun start(env: EnvironmentId, refresh: Boolean = false) {
    val session = sessions[env]
    if (session == null && (restore == null || rows[env]?.snapshot != null)) return
    if (env in jobs || !scope.isActive) return
    restores.remove(env)?.cancel()
    freshness.invalidate(env)
    val previous = rows.getValue(env)
    jobs[env] = scope.launch(start = CoroutineStart.ATOMIC) {
      val request = coroutineContext.job
      var next = previous.copy(status = if (session == null) UsageStatus.Disconnected else UsageStatus.Stale)
      try {
        ensureActive()
        if (session == null) {
          next = next.copy(snapshot = restore?.invoke(env))
          return@launch
        }
        val probe = probe
        val progress = UsageProgress(refresh || probe != null) { snapshot, cached ->
          lock.withLock {
            if (jobs[env] === request && request.isActive) {
              if (!cached || rows[env]?.snapshot == null) {
                next = next.updated(snapshot).copy(status = UsageStatus.Stale)
                rows[env] = next
                if (needsHistory) startHistory(env)
                publish()
              }
            }
          }
        }
        if (previous.snapshot == null && probe != null) {
          restore?.invoke(env)?.let { progress.send(it, true) }
        }
        val (probed, result) = parallel.withPermit {
          val probed = probe?.invoke(env, session, refresh) != false
          ensureActive()
          probed to withContext(progress) { fetch(env, next.snapshot?.summary) }
        }
        ensureActive()
        next = when (result) {
          is ToolResult.Ok -> if (result.session !== session) next else {
            val updated = next.updated(result.value)
            if (probed || updated.status != UsageStatus.Online) updated else updated.copy(status = UsageStatus.Stale)
          }
          ToolResult.Denied -> HostUsage(env, UsageStatus.AccessDenied)
          ToolResult.Disconnected -> next.copy(status = UsageStatus.Disconnected)
          else -> next
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        next = next.copy(status = UsageStatus.Stale)
      } finally {
        withContext(NonCancellable) {
          lock.withLock {
            if (jobs[env] === request) {
              jobs.remove(env)
              if (request.isActive) {
                val current = rows[env]?.snapshot
                val limits = next.snapshot
                rows[env] = if (history != null && current != null && limits != null)
                  next.copy(snapshot = limits.copy(summary = current.summary, historyFailed = current.historyFailed)) else next
                if (next.status == UsageStatus.Online) freshness.loaded(env)
                if (needsHistory) startHistory(env)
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
    account.copy(limits = limits.copy(checkedAt = prior.limits.checkedAt, windows = prior.limits.windows))
  }
  return HostUsage(environment, value.status(), value.copy(accounts = accounts))
}

internal fun UsageSnapshot.status() = when {
  accounts.any { it.limits.restricted } -> UsageStatus.AccessDenied
  sources.any { it.error != null || it.unreadProviders.isNotEmpty() } ||
    accounts.any { it.limits.unavailable == "probeFailed" } -> UsageStatus.Stale
  else -> UsageStatus.Online
}
