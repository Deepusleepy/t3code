package dev.deepu.fast.app.usage

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.usage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CompletableDeferred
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
      FastThemeProvider { UsageScreen(UsageState(monitor) { scope.launch { monitor.refresh() } }, hostLabels = mapOf(laptop to "Laptop", desktop to "Desktop")) }
    }
  }

  private fun snapshot(vararg accounts: UsageAccount, summary: UsageSummary? = null): ToolResult<UsageSnapshot> {
    val env = rig.core.environments.value.single().id
    return ToolResult.Ok(UsageSnapshot(accounts.toList(), summary), checkNotNull(rig.core.shell(env)?.value?.confirmedSession))
  }

  @Test
  fun visibleUsageKeepsFetchingThroughPauseAndStopsOnStopHideOrRemoval() {
    rig.pair()
    val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    owner.lifecycle.currentState = Lifecycle.State.STARTED
    val mounted = mutableStateOf(true)
    val shown = mutableStateOf(false)
    val first = CompletableDeferred<Unit>()
    var requests = 0
    var cancelled = 0
    val monitor = UsageMonitor(compose.activity.lifecycleScope) { _, _ ->
      if (++requests == 1) {
        first.await()
        snapshot(account)
      } else {
        try { awaitCancellation() } finally { cancelled++ }
      }
    }
    compose.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides owner) {
        val state = rememberUsageState(rig.core, rig.core.environments.value, monitor)
        if (mounted.value) FastThemeProvider { UsageScreen(state, visible = shown.value) }
      }
    }
    compose.runOnIdle {
      assertEquals(0, requests)
      shown.value = true
    }
    compose.onNodeWithText("Checking usage…").assertIsDisplayed()
    compose.onNodeWithText("Refreshing…").assertDoesNotExist()
    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
    compose.runOnIdle {
      assertEquals(1, requests)
      first.complete(Unit)
    }
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsEnabled().performClick()
    compose.runOnIdle {
      assertEquals(2, requests)
      owner.lifecycle.currentState = Lifecycle.State.CREATED
    }
    compose.runOnIdle {
      assertEquals(1, cancelled)
      owner.lifecycle.currentState = Lifecycle.State.STARTED
    }
    compose.runOnIdle {
      assertEquals(3, requests)
      shown.value = false
    }
    compose.runOnIdle {
      assertEquals(2, cancelled)
      shown.value = true
    }
    compose.runOnIdle {
      assertEquals(4, requests)
      mounted.value = false
    }
    compose.runOnIdle { assertEquals(3, cancelled) }
  }

  @Test
  fun returningToUsageRestoresQuotasAndPushedBackDismissesThePage() {
    rig.pair()
    val shown = mutableStateOf(true)
    var requests = 0
    val monitor = UsageMonitor(compose.activity.lifecycleScope) { _, _ ->
      if (++requests == 1) snapshot(account) else awaitCancellation()
    }
    compose.setContent {
      if (shown.value) {
        val state = rememberUsageState(rig.core, rig.core.environments.value, monitor)
        FastThemeProvider { UsageScreen(state, onBack = { shown.value = false }) }
      }
    }
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
    compose.onNodeWithText("Usage").assertDoesNotExist()
    compose.runOnIdle { shown.value = true }
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithText("Checking usage…").assertDoesNotExist()
    compose.runOnIdle { assertEquals(1, requests) }
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Refreshing…").assertIsDisplayed()
    compose.onNodeWithText("Checking usage…").assertDoesNotExist()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
  }

  @Test
  fun quotaShowsExactProgressResetOverageAndAvailableCredits() {
    show {
      val reset = Timestamp(System.currentTimeMillis() + 90_000)
      val limits = account.limits.copy(
        windows = listOf(quota.copy(resetsAt = reset, windowDurationMins = 300, overageAllowed = true), QuotaWindow("s", "session", "Session", 105.0)),
        resetCredits = ResetCredits(2, Timestamp.None, null, emptyList()),
        zeroSpendCap = true,
      )
      snapshot(account.copy(limits = limits, plan = "Pro"))
    }
    compose.onNodeWithText("Codex · Pro").assertIsDisplayed()
    compose.onNodeWithText("Weekly").assertIsDisplayed()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
      .assert(SemanticsMatcher("Announces even pace") {
        it.config[SemanticsProperties.StateDescription].startsWith("Collapsed. Even pace")
      }).performClick().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
      .performClick()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNode(hasContentDescription("Weekly") and hasProgressBarRangeInfo(ProgressBarRangeInfo(0.1875f, 0f..1f))).assertIsDisplayed()
    compose.onNode(hasContentDescription("Session") and hasProgressBarRangeInfo(ProgressBarRangeInfo(0f, 0f..1f))).assertIsDisplayed()
    compose.onNodeWithText("Limit reached").assertIsDisplayed()
    compose.onNodeWithText("0% left").assertIsDisplayed()
    compose.onNodeWithText("Resets in 1m").assertIsDisplayed()
    compose.onNodeWithText("Overage allowed").assertIsDisplayed()
    compose.onNodeWithText("Spending limit set to $0").assertIsDisplayed()
    compose.onNodeWithText("2 available").assertIsDisplayed()
  }

  @Test
  fun sharedLoginCollapsesAcrossHostsButKeepsSeparateWorkspaces() {
    val workspace = "adc19682-65fe-49e3-86f2-afebd5eba4e0"
    val id = "07bd9b19-5fb7-43b6-9fc6-8a48d89285e5"
    val work = account.copy(id = id, workspaceId = workspace, displayName = account.email, plan = "Team · $workspace")
    val studio = account.copy(workspaceId = "Studio", displayName = id,
      limits = account.limits.copy(windows = listOf(quota.copy(usedPercent = 25.0))))
    show(listOf(laptop, desktop)) { host ->
      if (host == laptop) snapshot(work, studio) else snapshot(work)
    }
    compose.onNodeWithText("Codex · 2 accounts").assertIsDisplayed()
    compose.onNodeWithText("Codex · Account 1").assertIsDisplayed()
    compose.onNodeWithText("Desktop · Laptop").assertIsDisplayed()
    compose.onNodeWithText("Codex · Account 2").assertIsDisplayed()
    for (secret in listOf("sam@example.com", workspace, id, "Studio")) {
      compose.onNode(hasText(secret, substring = true) or hasContentDescription(secret, substring = true), useUnmergedTree = true)
        .assertDoesNotExist()
    }
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithText("75% left").assertIsDisplayed()
  }

  @Test
  fun filterAndExpandedWindowsNeverRevealHostIdsOrWorkspaceAliases() {
    val env = EnvironmentId("workspace-private")
    val secret = "009cd36b9a2c43989adba50f304e3e87"
    val privateAccount = account.copy(
      workspaceId = env.value, plan = "Team · ${env.value}",
      limits = account.limits.copy(windows = listOf(quota.copy(modelIds = listOf(secret, env.value, "Public model")))),
    )
    val hosts = listOf(
      HostUsage(env, UsageStatus.Online, UsageSnapshot(listOf(privateAccount))),
      HostUsage(desktop, UsageStatus.Disconnected),
    )
    compose.setContent {
      FastThemeProvider { UsageContent(hosts, mapOf(desktop to "private@example.com")) }
    }
    fun assertPrivate() {
      for (value in listOf(env.value, secret, "private@example.com")) {
        compose.onNode(hasText(value, substring = true) or hasContentDescription(value, substring = true), useUnmergedTree = true)
          .assertDoesNotExist()
      }
    }
    compose.onNodeWithText("Weekly").performClick()
    compose.onNodeWithText("Public model").assertIsDisplayed()
    assertPrivate()
    compose.onNodeWithContentDescription("Filter computers").performClick()
    assertPrivate()
    compose.onNodeWithText("Computer 2").performClick()
    compose.onNodeWithText("Computer 2 · Offline").assertIsDisplayed()
    compose.onNodeWithText("Weekly").assertDoesNotExist()
  }

  @Test
  fun resetConfirmationUsesTheSamePrivateLabelAsTheCard() {
    val workspace = "adc19682-65fe-49e3-86f2-afebd5eba4e0"
    val privateAccount = account.copy(displayName = account.email, workspaceId = workspace, plan = workspace)
    val credits = ResetCredits(1, Timestamp.None, null, emptyList())
    compose.setContent {
      FastThemeProvider {
        androidx.compose.foundation.layout.Column {
          CreditOptions(credits, CreditSource(laptop, privateAccount), privateAccount.cardTitle(2)) { _, _ -> error("Unexpected redemption") }
        }
      }
    }
    compose.onNodeWithText("Use reset credit").performClick()
    compose.onNodeWithText("Use one reset credit for Codex · Account 2?").assertIsDisplayed()
    compose.onNodeWithText("sam@example.com", substring = true).assertDoesNotExist()
    compose.onNodeWithText(workspace, substring = true).assertDoesNotExist()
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
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Usage may be out of date · Last updated", substring = true).assertIsDisplayed()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Usage access restricted", substring = true).assertIsDisplayed()
    compose.onNodeWithText("18.75% left").assertDoesNotExist()
    assertEquals(3, calls)
  }

  @Test
  fun failedProbeMarksRetainedQuotaEvenWhenAnotherProviderIsRestricted() {
    val failed = account.copy(limits = ProviderLimits(Timestamp(checked.epochMs + 7_200_000), emptyList(), unavailable = "probeFailed"))
    val restricted = account.copy(driver = "claudeAgent", limits = account.limits.copy(usageAccessDenied = true))
    var calls = 0
    show {
      when (++calls) {
        1 -> snapshot(account)
        2 -> snapshot(failed)
        else -> snapshot(failed, restricted)
      }
    }
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Quota may be out of date · Last checked", substring = true).assertIsDisplayed()
    compose.onNodeWithText("Last updated", substring = true).assertDoesNotExist()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Usage access restricted", substring = true).assertIsDisplayed()
    compose.onNodeWithText("Quota may be out of date · Last checked", substring = true).assertIsDisplayed()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
    compose.onNodeWithText("Last updated", substring = true).assertDoesNotExist()
  }

  @Test
  fun refreshRequiresAConfirmedSessionEvenWhenComputersArePaired() {
    rig.pair()
    val paired = rig.core.environments.value.single()
    val offline = paired.copy(id = laptop)
    val connected = mutableStateOf(false)
    var requests = 0
    val monitor = UsageMonitor(compose.activity.lifecycleScope) { _, _ ->
      requests++
      ToolResult.Disconnected
    }
    compose.setContent {
      val hosts = if (connected.value) listOf(offline, paired) else listOf(offline)
      val state = rememberUsageState(rig.core, hosts, monitor)
      FastThemeProvider { UsageScreen(state, hostLabels = mapOf(laptop to "Laptop")) }
    }
    compose.onNodeWithText("Laptop · Offline").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsNotEnabled()
    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    compose.runOnIdle {
      assertEquals(0, requests)
      connected.value = true
    }
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsEnabled().performClick()
    compose.runOnIdle {
      assertEquals(2, requests)
      connected.value = false
    }
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsNotEnabled()
  }

  @Test
  fun failedFirstLoadAndDisconnectedSessionCanRetryWithoutClaimingCachedData() {
    var calls = 0
    show {
      when (++calls) {
        1 -> ToolResult.Stale
        2 -> ToolResult.Disconnected
        else -> snapshot(account)
      }
    }
    compose.onNodeWithText("Usage unavailable").assertIsDisplayed()
    compose.onNodeWithText("out of date", substring = true).assertDoesNotExist()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Laptop · Offline").assertIsDisplayed()
    compose.onNodeWithText("Usage unavailable").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsEnabled().performClick()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
  }

  @Test fun liveProviderDecisionPreventsAStalePermissionWrite() {
    rig.world.scopes += " providers:manage"
    val env = rig.pair().environmentId
    val session = checkNotNull(rig.core.shell(env)?.value?.confirmedSession)
    val send = checkNotNull(rig.core.usageActions(env, session))
    rig.host.onCall("server.getConfig") {
      Reply.Success(Json.parseToJsonElement("""{"providers":[{"instanceId":"main","driver":"codex","enabled":true}],
        "settings":{"providerInstances":{"main":{"driver":"codex","usageAccess":"denied"}}}}"""))
    }
    val message = runBlocking { send(UsageAction.Access("main", "codex", true)) }
    assertEquals("Usage access has already been answered or the provider is unavailable.", message)
    assertEquals(0, rig.host.requestsFor("server.updateSettings").size)
  }

  @Test
  fun restrictedProviderHidesQuotaWithoutHidingOtherAccounts() {
    show {
      snapshot(account, account.copy(driver = "claudeAgent", limits = account.limits.copy(usageAccessDenied = true)))
    }
    compose.onNodeWithText("Usage access denied").assertIsDisplayed()
    compose.onNodeWithText("Claude Code").assertIsDisplayed()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
  }

  @Test
  fun unpairedScreenExplainsHowToGetUsageWithoutRefreshing() {
    compose.setContent {
      val scope = rememberCoroutineScope()
      val monitor = remember { UsageMonitor(scope) { _, _ -> error("Unexpected fetch") } }
      FastThemeProvider { UsageScreen(UsageState(monitor, null)) }
    }
    compose.onNodeWithText("Pair a computer to see usage and quotas.").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").assertIsNotEnabled()
  }

  @Test
  fun pairedComputerWithNoReportsDoesNotShowPairingPrompt() {
    show { snapshot() }
    compose.onNodeWithText("No usage yet").assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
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
    compose.onNodeWithText("Usage access · Codex").assertIsDisplayed()
    compose.onNodeWithText("$0.00 estimated cost").assertDoesNotExist()
    compose.onNodeWithText("18.75% left").assertIsDisplayed()
  }

  @Test
  fun adjacentRangesWarnAboutExcludedComputerUntilRefreshAlignsThem() {
    val yesterday = UsageSummary(
      6, checked, UsageRange("2026-03-02", "2026-03-31", "UTC"),
      listOf(UsageBucket("2026-03-31", null, UsageModel("codex", "model"), null,
        UsageTotals(TokenTotals(250), 1.25), "modelPriced", 1, null)),
      listOf(UsageSource("codex", "laptop", "logs", "volume", null, "ok", 1, false)),
    )
    val today = yesterday.copy(
      readAt = Timestamp(checked.epochMs + 60_000),
      range = UsageRange("2026-03-03", "2026-04-01", "UTC"),
      buckets = emptyList(), sources = emptyList(),
    )
    var refreshed = false
    show(listOf(laptop, desktop)) { host ->
      snapshot(summary = when {
        host == desktop -> today
        refreshed -> yesterday.copy(range = today.range, readAt = today.readAt)
        else -> yesterday
      })
    }
    compose.onNodeWithText("Cost").performClick()
    compose.onNodeWithText("Laptop · Totals incomplete", substring = true).assertIsDisplayed()
    compose.onNodeWithText("No usage in this period").assertDoesNotExist()
    compose.onNodeWithText("250 tokens").assertDoesNotExist()
    compose.onNodeWithText("30d").performClick()
    compose.onNodeWithText("Laptop · Totals incomplete", substring = true).assertIsDisplayed()
    refreshed = true
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("Totals incomplete", substring = true).assertDoesNotExist()
    compose.onNodeWithText("250 input").assertIsDisplayed()
    compose.onNodeWithText("$1.25 estimated cost").assertIsDisplayed()
  }

  @Test
  fun lateComputerShowsIncompleteTotalsInTheVisibleSummaryUntilRefresh() {
    fun summary(host: EnvironmentId, input: Long, today: Boolean) = UsageSummary(
      6, if (today) Timestamp(checked.epochMs + 60_000) else checked,
      if (today) UsageRange("2026-03-03", "2026-04-01", "UTC") else UsageRange("2026-03-02", "2026-03-31", "UTC"),
      listOf(UsageBucket("2026-03-31", null, UsageModel("codex", "model"), null,
        UsageTotals(TokenTotals(input)), "modelPriced", 1, null)),
      listOf(UsageSource("codex", host.value, "logs", "volume", null, "ok", 1, false)),
    )
    val accounts = Array(10) { account.copy(workspaceId = "Workspace $it") }
    val desktopReady = CompletableDeferred<Unit>()
    var laptopReads = 0
    show(listOf(laptop, desktop)) { host ->
      if (host == laptop) {
        snapshot(*accounts, summary = summary(laptop, 250, today = ++laptopReads > 1))
      } else {
        desktopReady.await()
        snapshot(summary = summary(desktop, 100, today = true))
      }
    }
    compose.onNodeWithText("Cost").performClick()
    compose.onNodeWithText("250 input").assertIsDisplayed()
    compose.onNodeWithText("Account 10", substring = true).assertIsNotDisplayed()
    compose.runOnIdle { desktopReady.complete(Unit) }
    compose.onNodeWithText("100 input").assertIsDisplayed()
    compose.onNodeWithText("Laptop · Totals incomplete", substring = true).assertIsDisplayed()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Refresh").performClick()
    compose.onNodeWithText("350 input").assertIsDisplayed()
    compose.onNodeWithText("Totals incomplete", substring = true).assertDoesNotExist()
  }

  @Test
  fun costAndTokensKeepTheChartAndControlsFixedAndShowModelSavings() {
    val totals = UsageTotals(TokenTotals(150, 50, outputTokens = 25), costUsd = 1.25, cacheSavingsUsd = 0.35)
    val summary = UsageSummary(
      6, checked, UsageRange("2026-03-02", "2026-03-31", "UTC"),
      listOf(UsageBucket("2026-03-31", null, UsageModel("codex", "Model A"), null, totals, "modelPriced", 1, null)),
      listOf(UsageSource("codex", "shared", "logs", "volume", null, "ok", 1, false)),
    )
    show { snapshot(summary = summary) }
    compose.onNodeWithText("Limits").assertIsSelected()
    compose.onNodeWithText("Cost").performClick()
    compose.onNodeWithText("7d").performClick()
    fun bounds() = listOf("Usage chart", "Last 7 days", "More").map {
      compose.onNodeWithContentDescription(it).getUnclippedBoundsInRoot()
    }
    val cost = bounds()
    compose.onNodeWithText("Tokens").performClick()
    compose.onNodeWithText("225 tokens").assertIsDisplayed()
    compose.onNodeWithText("7d").assertIsSelected().assertHeightIsAtLeast(48.dp)
    compose.onNodeWithText("Tokens").assertHeightIsAtLeast(44.dp)
    assertEquals(cost, bounds())
    compose.onNodeWithText("Cost").performClick()
    assertEquals(cost, bounds())
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Cache savings"))
    for (label in listOf("Model A", "Input", "200", "Cached input", "50", "Output", "25", "Cache savings", "$0.35")) {
      compose.onNodeWithText(label).assertIsDisplayed()
    }
    compose.onNodeWithText("Tokens").performClick()
    compose.onNodeWithText("Cached input").assertIsDisplayed()
    compose.onNodeWithText("Cache savings").assertDoesNotExist()
    compose.onNodeWithText("$0.35").assertDoesNotExist()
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
    compose.onNodeWithText("Limits").assertIsSelected()
    compose.onNodeWithText("Cost").performClick()
    compose.onNodeWithContentDescription("Last 7 days").performClick().assertIsSelected()
    compose.onNodeWithText("200 input · 50 output").assertIsDisplayed()
    compose.onNodeWithText("$1.25 estimated cost").assertIsDisplayed()
    compose.onNodeWithContentDescription("Last 30 days").performClick().assertIsSelected()
    compose.onNodeWithText("1,150 input · 100 output").assertIsDisplayed()
    compose.onNodeWithText("$3.75 estimated cost").assertIsDisplayed()
    compose.onNodeWithText("7d").performClick().assertIsSelected()
    compose.onNodeWithText("200 input · 50 output").assertIsDisplayed()
    assertEquals(2, calls)
  }
}
