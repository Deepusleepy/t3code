package dev.deepu.fast.app.usage

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.usage.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UsageScreenTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val laptop = EnvironmentId("Laptop")
  private val desktop = EnvironmentId("Desktop")
  private val checked = Timestamp(1_800_000_000_000)
  private val quota = QuotaWindow("week", "weekly", "Weekly", 81.25)
  private val account = UsageAccount("main", "codex", ProviderLimits(checked, listOf(quota)), email = "sam@example.com")

  private fun show(
    hosts: List<EnvironmentId> = listOf(laptop),
    fetch: suspend (EnvironmentId) -> ToolResult<UsageSnapshot>,
  ) {
    val env = rig.pair().environmentId
    val session = checkNotNull(rig.core.shell(env)?.value?.confirmedSession)
    compose.setContent {
      val scope = rememberCoroutineScope()
      val monitor = remember { UsageMonitor(scope) { id, _ -> fetch(id) } }
      LaunchedEffect(monitor) { monitor.setHosts(hosts.associateWith { session }) }
      FastThemeProvider { UsageScreen(monitor, { scope.launch { monitor.refresh() } }) }
    }
  }

  private fun snapshot(vararg accounts: UsageAccount, summary: UsageSummary? = null): ToolResult<UsageSnapshot> {
    val env = rig.core.environments.value.single().id
    return ToolResult.Ok(UsageSnapshot(accounts.toList(), summary), checkNotNull(rig.core.shell(env)?.value?.confirmedSession))
  }

  @Test
  fun onlyResumedVisibleScreenFetchesAndPauseOrDisposalCancelsInFlightWork() {
    rig.pair()
    val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    owner.lifecycle.currentState = Lifecycle.State.STARTED
    val shown = mutableStateOf(false)
    var requests = 0
    var cancelled = 0
    compose.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides owner) {
        val monitor = rememberUsageMonitor(rig.core, rig.core.environments.value) { _, _, _ ->
          requests++
          try { awaitCancellation() } finally { cancelled++ }
        }
        FastThemeProvider { UsageScreen(monitor, {}, visible = shown.value) }
      }
    }
    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
    compose.runOnIdle {
      assertEquals(0, requests)
      owner.lifecycle.currentState = Lifecycle.State.STARTED
      shown.value = true
    }
    compose.runOnIdle {
      assertEquals(0, requests)
      owner.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    compose.onNodeWithText("Checking usage…").assertIsDisplayed()
    compose.onNodeWithText("Refreshing…").assertIsNotEnabled()
    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
    compose.runOnIdle {
      assertEquals(1, cancelled)
      owner.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    compose.runOnIdle {
      assertEquals(2, requests)
      shown.value = false
    }
    compose.runOnIdle { assertEquals(2, cancelled) }
  }

  @Test
  fun quotaShowsExactProgressResetOverageAndAvailableCredits() {
    show {
      val reset = Timestamp(System.currentTimeMillis() + 90_000)
      val limits = account.limits.copy(
        windows = listOf(quota.copy(resetsAt = reset, overageAllowed = true), QuotaWindow("s", "session", "Session", 100.0)),
        resetCredits = ResetCredits(2, Timestamp.None, null, emptyList()),
        zeroSpendCap = true,
      )
      snapshot(account.copy(limits = limits, plan = "Pro"))
    }
    compose.onNodeWithText("Codex · Pro").assertIsDisplayed()
    compose.onNodeWithText("Weekly").assertIsDisplayed()
    compose.onNodeWithText("81.25% used").assertIsDisplayed()
    compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.8125f, 0f..1f))).assertIsDisplayed()
    compose.onNodeWithText("100% used").assertIsDisplayed()
    compose.onNodeWithText("Resets in 1m").assertIsDisplayed()
    compose.onNodeWithText("Overage allowed").assertIsDisplayed()
    compose.onNodeWithText("Spending limit set to $0").assertIsDisplayed()
    compose.onNodeWithText("2 available").assertIsDisplayed()
  }

  @Test
  fun sharedLoginCollapsesAcrossHostsButKeepsSeparateWorkspaces() {
    val work = account.copy(workspaceId = "Work")
    show(listOf(laptop, desktop)) { host ->
      if (host == laptop) snapshot(work, account.copy(workspaceId = "Studio")) else snapshot(work)
    }
    compose.onNodeWithText("sam@example.com · Work").assertIsDisplayed()
    compose.onNodeWithText("Desktop · Laptop").assertIsDisplayed()
    compose.onNodeWithText("sam@example.com · Studio").assertIsDisplayed()
    compose.onAllNodesWithText("81.25% used").assertCountEquals(2)
  }

  @Test
  fun refreshKeepsStaleQuotasWithTimestampThenClearsThemOnDenial() {
    var calls = 0
    show {
      when (++calls) {
        1 -> snapshot(account)
        2 -> ToolResult.Stale
        else -> ToolResult.Denied
      }
    }
    compose.onNodeWithText("81.25% used").assertIsDisplayed()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Usage may be out of date · Last updated", substring = true).assertIsDisplayed()
    compose.onNodeWithText("81.25% used").assertIsDisplayed()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Usage access restricted", substring = true).assertIsDisplayed()
    compose.onNodeWithText("81.25% used").assertDoesNotExist()
    assertEquals(3, calls)
  }

  @Test
  fun restrictedProviderHidesQuotaWithoutHidingOtherAccounts() {
    show {
      snapshot(account, account.copy(driver = "claudeAgent", limits = account.limits.copy(usageAccessDenied = true)))
    }
    compose.onNodeWithText("Usage access denied").assertIsDisplayed()
    compose.onNodeWithText("Claude").assertIsDisplayed()
    compose.onNodeWithText("81.25% used").assertIsDisplayed()
  }

  @Test
  fun unpairedScreenExplainsHowToGetUsageWithoutRefreshing() {
    compose.setContent {
      val scope = rememberCoroutineScope()
      val monitor = remember { UsageMonitor(scope) { _, _ -> error("Unexpected fetch") } }
      FastThemeProvider { UsageScreen(monitor, {}) }
    }
    compose.onNodeWithText("Pair a computer to see usage and quotas.").assertIsDisplayed()
    compose.onNodeWithText("Refresh").assertIsNotEnabled()
  }

  @Test
  fun pairedComputerWithNoReportsDoesNotShowPairingPrompt() {
    show { snapshot() }
    compose.onNodeWithText("No usage yet").assertIsDisplayed()
    compose.onNodeWithText("Refresh").assertIsEnabled()
  }

  @Test
  fun restrictedSummaryDoesNotClaimZeroCostOrHideOtherComputers() {
    val summary = UsageSummary(
      6, checked, UsageRange("2026-03-02", "2026-03-31", "UTC"), emptyList(), emptyList(),
      listOf(UsageAccessRequest("main", "codex", "codex")),
    )
    show(listOf(laptop, desktop)) {
      if (it == laptop) snapshot(summary = summary) else snapshot(account)
    }
    compose.onNodeWithText("Laptop · Usage access restricted", substring = true).assertIsDisplayed()
    compose.onNodeWithText("Usage unavailable").assertIsDisplayed()
    compose.onNodeWithText("$0.00 estimated cost").assertDoesNotExist()
    compose.onNodeWithText("81.25% used").assertIsDisplayed()
  }

  @Test
  fun rangeSwitchUsesSevenInclusiveCalendarDaysWithoutRefetchingOrDoubleCounting() {
    fun bucket(day: String, input: Long, cost: Double) = UsageBucket(
      day, null, UsageModel("codex", "model"), null, UsageTotals(TokenTotals(input, outputTokens = 50), cost),
      "modelPriced", 1, null,
    )
    val summary = UsageSummary(
      6, checked, UsageRange("2026-03-02", "2026-03-31", "UTC"),
      listOf(bucket("2026-03-24", 950, 2.50), bucket("2026-03-25", 200, 1.25)),
      listOf(UsageSource("codex", "shared", "logs", "volume", null, "ok", 1, false)),
    )
    var calls = 0
    show(listOf(laptop, desktop)) {
      calls++
      snapshot(summary = summary)
    }
    compose.onNodeWithText("7d").assertIsSelected()
    compose.onNodeWithText("200 input · 50 output").assertIsDisplayed()
    compose.onNodeWithText("$1.25 estimated cost").assertIsDisplayed()
    compose.onNodeWithText("30d").performClick().assertIsSelected()
    compose.onNodeWithText("1,150 input · 100 output").assertIsDisplayed()
    compose.onNodeWithText("$3.75 estimated cost").assertIsDisplayed()
    compose.onNodeWithText("7d").performClick().assertIsSelected()
    compose.onNodeWithText("200 input · 50 output").assertIsDisplayed()
    assertEquals(2, calls)
  }
}
