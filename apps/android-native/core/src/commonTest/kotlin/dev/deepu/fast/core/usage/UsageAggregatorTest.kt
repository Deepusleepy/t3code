package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.lane.Outcome
import kotlin.test.*

class UsageAggregatorTest {
  private val mac = EnvironmentId("mac")
  private val msi = EnvironmentId("msi")
  private val window = QuotaWindow("5h", "session", "5h", 75.0)
  private val limits = ProviderLimits(Timestamp(100), listOf(window))
  private val account = UsageAccount("default", "codex", limits, email = "person@example.test")
  private val range = UsageRange("2026-12-30", "2026-12-31", "UTC")
  private val model = UsageModel("codex", "a")
  private val source = UsageSource("codex", "msi", "home", "1", "disk", "ok", 1, false)
  private val bucket = UsageBucket(range.sinceDay, null, model, null,
    UsageTotals(TokenTotals(8, 5, 2, 3, 1), 4.0, 1.25, 0.2, 3), "modelPriced", 1, 0)
  private val summary = UsageSummary(6, Timestamp(100), range, listOf(bucket), listOf(source))

  private fun host(env: EnvironmentId, vararg accounts: UsageAccount, usage: UsageSummary? = null) =
    HostUsage(env, UsageStatus.Online, UsageSnapshot(accounts.toList(), usage))

  @Test fun deduplicatesSharedSubscriptionsButAddsSeparateHistories() {
    val fresh = account.copy(id = "second", email = " PERSON@example.test ", workspaceId = "team",
      limits = limits.copy(checkedAt = Timestamp(200), windows = listOf(window.copy(usedPercent = 91.0))))
    val first = host(mac, account, usage = summary.copy(sources = listOf(source.copy(hostId = "mac", physicalSourceId = null))))
    val second = host(msi, fresh, usage = summary)
    val result = UsageAggregator.aggregate(listOf(second, first))
    assertEquals(result, UsageAggregator.aggregate(listOf(first, second)))
    assertEquals(setOf(mac, msi), result.accounts.single().environments)
    assertEquals(fresh, result.accounts.single().account)
    assertEquals(36L, result.totals.tokens.totalTokens)
    assertEquals(2.5, result.byProvider.getValue("codex").t3CostUsd)
    assertEquals(6L, result.byModel.getValue(model).pricedCachedInputTokens)
    assertEquals(2L, result.distinctSessions)
  }

  @Test fun sharedAccountHistoryReplacesLocalFillOnlyDuringPeriodsWithMoreEvents() {
    val earlier = "2026-12-29"
    val history = summary.copy(range = UsageRange(earlier, range.untilDay, "UTC"))
    val fill = source.copy(resolvedHomePath = "fill", physicalSourceId = null, distinctSessions = 2,
      accountFill = AccountFill("home", mapOf(range.sinceDay to (range.sinceDay to range.untilDay)),
        listOf(FillSessions(1, listOf(range.sinceDay)), FillSessions(1, listOf(earlier)))))
    val local = history.copy(sources = listOf(source.copy(accountEvents = emptyMap()), fill),
      buckets = listOf(bucket.copy(sourcePath = "fill"), bucket.copy(sourcePath = "fill", day = earlier)))
    val remote = history.copy(readAt = Timestamp(200), sources = listOf(source.copy(accountEvents = mapOf(range.untilDay to 1L))),
      buckets = listOf(bucket.copy(day = range.untilDay)))
    val cached = UsageCache.decode(UsageCache.encode(UsageSnapshot(emptyList(), local)))
    assertEquals(local, cached.summary)
    val merged = UsageAggregator.aggregate(listOf(host(mac, usage = cached.summary), host(msi, usage = remote)))
    assertEquals(8.0, merged.totals.costUsd)
    assertEquals(36L, merged.totals.tokens.totalTokens)
    assertEquals(2L, merged.distinctSessions)
  }

  @Test fun enabledLoginWithoutLimitsPreventsAnAmbiguousWorkspaceMerge() {
    fun provider(id: String, hour: Int, used: Int) = """{"instanceId":"$id","driver":"codex",
      "auth":{"email":"shared@example.test"},"usageLimits":{"checkedAt":"2026-12-31T$hour:00:00Z",
      "windows":[{"id":"5h","kind":"session","label":"5h","usedPercent":$used}]}}"""
    val scoped = provider("a", 10, 20).replace("\"email\"", "\"workspaceId\":\"A\",\"email\"")
    val other = """{"instanceId":"b","driver":"codex","enabled":true,"auth":{"email":"shared@example.test","workspaceId":"B"}}"""
    fun config(env: EnvironmentId, providers: String) =
      HostUsage(env, UsageStatus.Online, UsageSnapshot(UsageCodec.accounts("""{"providers":[$providers]}""")))
    val second = config(msi, provider("c", 11, 100))
    val first = config(mac, "$scoped,$other")
    val result = UsageAggregator.aggregate(listOf(first, second))
    assertEquals(listOf(100.0, 20.0), result.accounts.map { it.account.limits.windows.single().usedPercent })
    assertEquals(result, UsageAggregator.aggregate(listOf(second, first)))
    val disabled = config(mac, "$scoped,$other".replace("true", "false"))
    assertEquals(setOf(mac, msi), UsageAggregator.aggregate(listOf(disabled, second)).accounts.single().environments)
  }

  @Test fun flattenedReportKeepsSeparateBalancesForSameEmail() {
    val report = """{"createdAt":"2026-12-31T10:00:00Z","notices":[],"accounts":[
      {"id":"a","driver":"codex","email":"shared@example.test","label":"A",
       "limits":{"checkedAt":"2026-12-31T10:00:00Z","windows":[],"resetCredits":{"availableCount":2}}},
      {"id":"b","driver":"codex","email":"shared@example.test","label":"B",
       "limits":{"checkedAt":"2026-12-31T10:00:00Z","windows":[],"resetCredits":{"availableCount":5}}}]}"""
    val snapshot = UsageSnapshot(UsageCodec.accounts(report))
    val result = UsageAggregator.aggregate(listOf(HostUsage(mac, UsageStatus.Online, snapshot)))
    val balances = result.accounts.associate { it.account.id to it.account.limits.resetCredits?.availableCount }
    assertEquals(mapOf("a" to 2L, "b" to 5L), balances)
  }

  @Test fun separatesAmbiguousWorkspacesDriversAndAnonymousInstances() {
    val anonymous = account.copy(email = null)
    val identified = anonymous.copy(id = "key", limits = limits.copy(credentialFingerprint = "a"))
    val result = UsageAggregator.aggregate(listOf(
      host(mac, account.copy(workspaceId = "one"), account.copy(workspaceId = "two"), anonymous, identified),
      host(msi, account, account.copy(driver = "claude"), anonymous, identified),
    ))
    assertEquals(7, result.accounts.size)
    assertEquals(identified, result.accounts.single { it.environments.size == 2 }.account)
  }

  @Test fun prioritizesBlockedQuotasAndRetainsOfflineStatusAndCredits() {
    val blocked = window.copy(usedPercent = 100.0)
    val high = account.copy(id = "high", email = null, limits = limits.copy(windows = listOf(blocked.copy(overageAllowed = true))))
    val low = account.copy(id = "low", email = null)
    val credits = ResetCredits(2, Timestamp.None, null, emptyList())
    val first = host(mac, low, account.copy(limits = limits.copy(resetCredits = credits))).copy(status = UsageStatus.Disconnected)
    val second = host(msi, high, account.copy(limits = limits.copy(checkedAt = Timestamp(200), windows = listOf(window, blocked))))
    val result = UsageAggregator.aggregate(listOf(first, second))
    assertEquals(listOf("default", "high", "low"), result.accounts.map { it.account.id })
    assertTrue(result.accounts.first().account.limits.windows.first().blocked)
    assertEquals(credits, result.accounts.first().account.limits.resetCredits)
    assertEquals(UsageStatus.Disconnected, result.hosts.first().status)
  }

  @Test fun mergesNativeWslAndLegacyAliasesAndOnlyAddsNewPartialCells() {
    val legacy = summary.copy(sources = listOf(source.copy(physicalSourceId = null)))
    val partial = summary.copy(readAt = Timestamp(300),
      sources = listOf(source.copy(hostId = "wsl", resolvedHomePath = "/mnt/c", status = "partial", distinctSessions = 2)),
      buckets = listOf(bucket.copy(totals = UsageTotals(costUsd = 50.0)), bucket.copy(day = range.untilDay)))
    val result = UsageAggregator.aggregate(listOf(
      host(msi, usage = summary), host(mac, usage = legacy), host(EnvironmentId("wsl"), usage = partial),
    ))
    assertEquals(8.0, result.totals.costUsd)
    assertEquals(2L, result.distinctSessions)
  }

  @Test fun onlyCountsBucketsOwnedByTheirSourceAndSelectedRange() {
    val other = bucket.copy(model = UsageModel("codex", "b"), sourcePath = "second")
    val current = summary.copy(
      buckets = listOf(bucket.copy(sourcePath = "home"), other, bucket),
      sources = listOf(source, source.copy(resolvedHomePath = "second", physicalSourceId = null)),
    )
    val old = summary.copy(range = range.copy(sinceDay = "2026-12-01"))
    val result = UsageAggregator.aggregate(listOf(host(mac, usage = old), host(msi, usage = current)), range)
    assertEquals(setOf(model, other.model), result.byModel.keys)
    assertEquals(8.0, result.totals.costUsd)
    assertEquals(2L, result.distinctSessions)
  }

  @Test fun paceUsesRemainingTimeAndFivePointToleranceOnlyForKnownWindows() {
    val now = 1_800_000_000_000L
    val half = window.copy(resetsAt = Timestamp(now + 150 * 60_000), windowDurationMins = 300)
    assertEquals(50.0, half.evenRemaining(now))
    assertEquals(Pace.Ahead, half.pace(now))
    assertEquals(Pace.On, half.copy(usedPercent = 45.0).pace(now))
    assertEquals(Pace.On, half.copy(usedPercent = 55.0).pace(now))
    assertEquals(Pace.Ahead, half.copy(usedPercent = 55.1).pace(now))
    assertEquals(Pace.Under, half.copy(usedPercent = 44.9).pace(now))
    assertNull(half.pace(half.resetsAt.epochMs))
    assertNull(half.copy(windowDurationMins = 0).pace(now))
    assertNull(window.pace(now))
  }

  @Test fun perModelAndChartTotalsShareDeduplicationAndCachedSavings() {
    val aggregate = UsageAggregator.aggregate(listOf(host(mac, usage = summary), host(msi, usage = summary)))
    val total = aggregate.byModel.getValue(model)
    assertEquals(total, aggregate.byDay.getValue(range.sinceDay))
    assertEquals(15L, total.tokens.inputTokens)
    assertEquals(3L, total.tokens.outputTokens)
    assertEquals(5L, total.tokens.cachedInputTokens)
    assertEquals(0.2, total.cacheSavingsUsd)
  }

  @Test fun creditsStayBoundToReportingHostAccountAndSelectedOption() {
    val credits = ResetCredits(1, Timestamp.None, "weekly", emptyList())
    val hub = account.copy(id = "shared", sourceId = "pool", limits = limits.copy(resetCredits = credits))
    val row = UsageAggregator.aggregate(listOf(host(mac, account), host(msi, hub))).accounts.single()
    assertEquals(CreditSource(msi, hub), row.creditSource)
    assertEquals("""{"sourceId":"pool","accountId":"shared","creditId":"weekly"}""", UsageAction.Redeem(hub, "weekly").payload())
    assertFailsWith<IllegalArgumentException> { UsageAction.Redeem(hub, null).payload() }
    val direct = account.copy(limits = limits.copy(resetCredits = credits.copy(nextCreditId = null)))
    assertEquals("""{"instanceId":"default"}""", UsageAction.Redeem(direct, null).payload())
    assertFailsWith<IllegalArgumentException> { UsageAction.Redeem(direct.copy(fromReport = true), null).payload() }
  }

  @Test fun creditRefusalIsDistinctFromMissingOrMalformedConfirmation() {
    assertContains(creditMessage(Outcome.Refused("Denied", null)), "refused")
    assertContains(creditMessage(Outcome.Unconfirmed), "before retrying")
    assertEquals(creditMessage(Outcome.Unconfirmed), creditMessage(Outcome.Unreadable("invalid")))
  }

  @Test fun failedLimitsRefreshAndGenericRedemptionErrorsMayFollowASuccessfulReset() {
    val failures = listOf(
      Outcome.Refused("ProviderSetupError", "The reset was applied, but Codex could not confirm the new limits. Refresh to check."),
      Outcome.Refused("ProviderSetupError", null),
      Outcome.Refused("Unknown", "Request failed"),
    )
    for (failure in failures) {
      assertContains(creditMessage(failure), "Check limits before retrying")
      assertFalse("refused" in creditMessage(failure))
    }
  }

  @Test fun staleAccessPromptsCannotReplaceAnotherDevicesDecision() {
    val access = UsageAction.Access("main", "codex", true)
    for (answer in listOf("allowed", "denied")) {
      val config = """{"settings":{"providerInstances":{"main":{"driver":"codex","usageAccess":"$answer"}}}}"""
      assertNull(access.copy(allow = answer == "denied").payload(config))
    }
    assertNull(access.payload("""{"settings":{"providerInstances":{"main":{"enabled":false}}}}"""))
  }

  @Test fun accessAnswerPreservesExistingProviderSettingsAndRefusesChangedDriver() {
    val config = """{"settings":{"providerInstances":{"main":{"driver":"codex","enabled":true,"config":{"path":"x"}}}}}"""
    val access = UsageAction.Access("main", "codex", true)
    assertContains(assertNotNull(access.payload(config)), """"enabled":true,"config":{"path":"x"},"usageAccess":"allowed"""")
    assertFailsWith<IllegalArgumentException> { access.copy(driver = "other").payload(config) }
  }
}
