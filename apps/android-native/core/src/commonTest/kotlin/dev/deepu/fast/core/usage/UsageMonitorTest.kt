package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class UsageMonitorTest {
  private val mac = EnvironmentId("mac")
  private val msi = EnvironmentId("msi")
  private val session = SessionIdentity()
  private val limits = ProviderLimits(Timestamp(10), listOf(QuotaWindow("5h", "session", "5h", 72.0)))
  private val account = UsageAccount("a", "codex", limits, email = "a@example.test")
  private val snapshot = UsageSnapshot(listOf(account))

  @Test fun noStartupReadsAndConcurrentRequestsShareEachLiveHost() = runTest {
    val reads = mutableListOf<EnvironmentId>()
    val gate = CompletableDeferred<Unit>()
    val monitor = UsageMonitor(this) { env, _ ->
      reads.add(env)
      gate.await()
      ToolResult.Ok(snapshot, session)
    }
    val connected = mapOf(mac to session, msi to null)
    monitor.setHosts(connected)
    runCurrent()
    assertTrue(reads.isEmpty())
    monitor.setVisible(true)
    repeat(10) { launch { monitor.refresh() } }
    monitor.setHosts(connected)
    runCurrent()
    assertEquals(listOf(mac), reads)
    assertTrue(monitor.hosts.value.single { it.environment == mac }.refreshing)
    assertEquals(UsageStatus.Disconnected, monitor.hosts.value.single { it.environment == msi }.status)
    gate.complete(Unit)
    runCurrent()
    assertEquals(UsageStatus.Online, monitor.hosts.value.first().status)
    monitor.setVisible(false)
    monitor.setVisible(true)
    monitor.setForeground(false)
    monitor.setForeground(true)
    runCurrent()
    assertEquals(listOf(mac), reads)
    monitor.setVisible(false)
    monitor.refresh()
    runCurrent()
    assertEquals(listOf(mac, mac), reads)
    assertFalse(monitor.hosts.value.any { it.refreshing })
    monitor.close()
  }

  @Test fun manualProbeReadsNewGeminiLimitsBeforeMergingBothComputers() = runTest {
    var checked = false
    val monitor = UsageMonitor(this) { env, _ ->
      val fresh = env == mac && checked
      val time = if (fresh) "12" else "11"
      val used = if (fresh) 42 else 2
      val config = """{"providers":[{"instanceId":"agy","driver":"antigravity","auth":{"email":"shared@example.test"},
        "usageLimits":{"checkedAt":"2026-12-31T$time:00:00Z","windows":[
          {"id":"gemini-5h","kind":"session","label":"Session","usedPercent":$used},
          {"id":"3p-weekly","kind":"weekly","label":"Claude and GPT weekly","usedPercent":2}]}}]}"""
      ToolResult.Ok(UsageCodec.quotas(config), session)
    }
    monitor.probe = { env, _, fresh ->
      if (env == mac) checked = fresh
      true
    }
    monitor.setHosts(mapOf(mac to session, msi to session))
    monitor.setVisible(true)
    runCurrent()
    fun remaining() = UsageAggregator.aggregate(monitor.hosts.value).accounts.single().account.limits.windows
      .single { it.id == "gemini-5h" }.remainingPercent
    assertEquals(98.0, remaining())
    monitor.refresh()
    runCurrent()
    assertEquals(58.0, remaining())
    monitor.close()
  }

  @Test fun aSlowProbeKeepsCachedLimitsVisibleAndFailureLeavesThemStale() = runTest {
    val gate = CompletableDeferred<Unit>()
    val monitor = UsageMonitor(this) { _, _ -> ToolResult.Ok(snapshot, session) }
    monitor.restore = { snapshot }
    monitor.probe = { _, _, _ ->
      gate.await()
      false
    }
    monitor.setVisible(true)
    monitor.setHosts(mapOf(mac to session))
    runCurrent()
    val loading = monitor.hosts.value.single()
    assertTrue(loading.refreshing)
    assertEquals(snapshot, loading.snapshot)
    gate.complete(Unit)
    runCurrent()
    val complete = monitor.hosts.value.single()
    assertFalse(complete.refreshing)
    assertEquals(UsageStatus.Stale, complete.status)
    monitor.close()
  }

  @Test fun repeatedHiddenStateKeepsAnExplicitForegroundRefresh() = runTest {
    val gate = CompletableDeferred<Unit>()
    val monitor = UsageMonitor(this) { _, _ ->
      gate.await()
      ToolResult.Ok(snapshot, session)
    }
    monitor.setHosts(mapOf(mac to session))
    monitor.refresh()
    runCurrent()
    monitor.setVisible(false)
    gate.complete(Unit)
    runCurrent()
    assertEquals(snapshot, monitor.hosts.value.single().snapshot)
  }

  @Test fun leavingKeepsLimitsButBackgroundingForgettingAndClosingCancelWork() = runTest {
    val live = mutableSetOf<EnvironmentId>()
    val monitor = UsageMonitor(this) { env, _ ->
      live.add(env)
      try {
        awaitCancellation()
      } finally {
        live.remove(env)
      }
    }
    monitor.setHosts(mapOf(mac to session, msi to session))
    monitor.setVisible(true)
    runCurrent()
    assertEquals(setOf(mac, msi), live)
    monitor.setVisible(false)
    runCurrent()
    assertEquals(setOf(mac, msi), live)
    monitor.setVisible(true)
    runCurrent()
    monitor.setForeground(false)
    monitor.refresh()
    runCurrent()
    assertTrue(live.isEmpty())
    assertFalse(monitor.hosts.value.any { it.refreshing })
    monitor.setForeground(true)
    runCurrent()
    monitor.forget(mac)
    runCurrent()
    assertEquals(setOf(msi), live)
    assertEquals(msi, monitor.hosts.value.single().environment)
    monitor.close()
    monitor.setHosts(mapOf(mac to session))
    monitor.refresh()
    runCurrent()
    assertTrue(live.isEmpty())
    assertTrue(monitor.hosts.value.isEmpty())
    assertFalse(coroutineContext.job.children.any())
  }

  @Test fun staleResultsCannotReplaceAReconnectedOrForgottenHost() = runTest {
    val replacement = SessionIdentity()
    val unblock = CompletableDeferred<Unit>()
    var calls = 0
    val monitor = UsageMonitor(this) { _, _ ->
      when (++calls) {
        1 -> {
          withContext(NonCancellable) { unblock.await() }
          ToolResult.Ok(snapshot, session)
        }
        2 -> ToolResult.Ok(snapshot, session)
        else -> ToolResult.Ok(UsageSnapshot(emptyList()), replacement)
      }
    }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    monitor.setHosts(mapOf(mac to replacement))
    runCurrent()
    assertEquals(UsageStatus.Stale, monitor.hosts.value.single().status)
    assertNull(monitor.hosts.value.single().snapshot)
    monitor.refresh()
    runCurrent()
    assertEquals(UsageStatus.Online, monitor.hosts.value.single().status)
    monitor.setHosts(emptyMap())
    unblock.complete(Unit)
    runCurrent()
    assertTrue(monitor.hosts.value.isEmpty())
  }

  @Test fun failedRefreshAndOfflinePreserveDataButDenialClearsIt() = runTest {
    var response: ToolResult<UsageSnapshot> = ToolResult.Ok(snapshot, session)
    val monitor = UsageMonitor(this) { _, _ -> response }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    response = ToolResult.Malformed
    monitor.refresh()
    runCurrent()
    assertEquals(HostUsage(mac, UsageStatus.Stale, snapshot), monitor.hosts.value.single())
    monitor.setHosts(mapOf(mac to null))
    assertEquals(HostUsage(mac, UsageStatus.Disconnected, snapshot), monitor.hosts.value.single())
    response = ToolResult.Denied
    monitor.setHosts(mapOf(mac to session))
    runCurrent()
    assertEquals(HostUsage(mac, UsageStatus.AccessDenied), monitor.hosts.value.single())
    monitor.forget(mac)
    assertTrue(monitor.hosts.value.isEmpty())
  }

  @Test fun retainsFailedProbesOnlyForTheSameLoginAndNeverAfterProviderDenial() = runTest {
    var current = account
    val monitor = UsageMonitor(this) { _, _ -> ToolResult.Ok(UsageSnapshot(listOf(current)), session) }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    val failed = limits.copy(checkedAt = Timestamp(20), windows = emptyList(), unavailable = "probeFailed")
    current = account.copy(limits = failed)
    monitor.refresh()
    runCurrent()
    val stale = monitor.hosts.value.single()
    assertEquals(UsageStatus.Stale, stale.status)
    assertEquals(limits.checkedAt, stale.snapshot?.accounts?.single()?.limits?.checkedAt)
    assertEquals(limits.windows, stale.snapshot?.accounts?.single()?.limits?.windows)
    current = current.copy(email = "different@example.test")
    monitor.refresh()
    runCurrent()
    assertEquals(failed, monitor.hosts.value.single().snapshot?.accounts?.single()?.limits)
    current = account.copy(limits = ProviderLimits(Timestamp(30), emptyList(), usageAccessDenied = true))
    monitor.refresh()
    runCurrent()
    val denied = monitor.hosts.value.single()
    assertEquals(UsageStatus.AccessDenied, denied.status)
    assertTrue(denied.snapshot!!.accounts.single().limits.windows.isEmpty())
    current = account.copy(limits = failed)
    monitor.refresh()
    runCurrent()
    assertEquals(UsageStatus.Stale, monitor.hosts.value.single().status)
    assertEquals(failed, monitor.hosts.value.single().snapshot?.accounts?.single()?.limits)
  }

  @Test fun failedProbeCannotBorrowWindowsFromAnAnonymousLoginOrRepointedHub() = runTest {
    val anonymous = account.copy(email = null)
    val hub = account.copy(sourceId = "hub")
    var current = listOf(anonymous, hub)
    val monitor = UsageMonitor(this) { _, _ -> ToolResult.Ok(UsageSnapshot(current), session) }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    val failed = ProviderLimits(Timestamp(20), emptyList(), unavailable = "probeFailed")
    current = current.map { it.copy(limits = failed) }
    monitor.refresh()
    runCurrent()
    assertEquals(UsageSnapshot(current), monitor.hosts.value.single().snapshot)
  }

  @Test fun flattenedHubReportsCannotBorrowQuotaAcrossWorkspaceChanges() = runTest {
    fun report(time: String, reading: String) = """{"createdAt":"$time","notices":[],"accounts":[{
      "id":"hub:a.json","driver":"codex","email":"a@example.test","label":"Hub A","sourceLabel":"CLI Proxy",
      "limits":{"checkedAt":"$time",$reading}}]}"""
    val first = report("2026-12-31T10:00:00Z", """"windows":[{"id":"5h","kind":"session","label":"5h","usedPercent":90}]""")
    val failed = report("2026-12-31T11:00:00Z", """"windows":[],"unavailable":{"reason":"probeFailed"}""")
    var reply = first
    val monitor = UsageMonitor(this) { _, _ -> ToolResult.Ok(UsageSnapshot(UsageCodec.accounts(reply)), session) }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    assertEquals(90.0, monitor.hosts.value.single().snapshot!!.accounts.single().limits.windows.single().usedPercent)
    reply = failed
    monitor.refresh()
    runCurrent()
    val stale = monitor.hosts.value.single()
    assertEquals(UsageStatus.Stale, stale.status)
    assertTrue(stale.snapshot!!.accounts.single().limits.windows.isEmpty())
  }

  @Test fun repeatedFailuresRetainOnlyWindowsForAnIdentifiedLogin() = runTest {
    val credits = ResetCredits(2, Timestamp.None, null, emptyList())
    var current = account.copy(limits = limits.copy(resetCredits = credits, zeroSpendCap = true))
    val monitor = UsageMonitor(this) { _, _ -> ToolResult.Ok(UsageSnapshot(listOf(current)), session) }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    runCurrent()
    val failed = ProviderLimits(Timestamp(20), emptyList(), unavailable = "probeFailed")
    current = account.copy(limits = failed)
    repeat(2) {
      monitor.refresh()
      runCurrent()
      assertEquals(failed.copy(checkedAt = limits.checkedAt, windows = limits.windows), monitor.hosts.value.single().snapshot?.accounts?.single()?.limits)
    }
  }

  @Test fun malformedReplyFromOneHostDoesNotCancelItsPeers() = runTest {
    val monitor = UsageMonitor(this) { env, _ ->
      if (env == mac) UsageCodec.summary("malformed")
      ToolResult.Ok(snapshot, session)
    }
    monitor.setHosts(mapOf(mac to session, msi to session))
    monitor.setVisible(true)
    runCurrent()
    assertEquals(listOf(UsageStatus.Stale, UsageStatus.Online), monitor.hosts.value.map { it.status })
    assertFalse(monitor.hosts.value.any { it.refreshing })
  }

  @Test fun cancellationBeforeDispatchDoesNotStartAnRpcOrLeaveARefreshPending() = runTest {
    val owner = CoroutineScope(coroutineContext + Job(coroutineContext.job))
    val monitor = UsageMonitor(owner) { _, _ -> fail("unexpected read") }
    monitor.setHosts(mapOf(mac to session))
    monitor.setVisible(true)
    owner.cancel()
    runCurrent()
    assertFalse(monitor.hosts.value.single().refreshing)
    assertFalse(coroutineContext.job.children.any())
  }
}
