package dev.deepu.fast.core.usage

import dev.deepu.fast.core.wire.WireFault
import kotlin.test.*

class UsageCodecTest {
  private val window = """{"id":"5h","kind":"session","label":"5h","usedPercent":100,"overageAllowed":true,
    "windowDurationMins":300,"modelIds":["a"],"providerIds":["b"],"resetsAt":"2026-12-31T12:00:00+01:00"}"""
  private val limits = """{"windows":[$window],"checkedAt":"2026-12-31T10:00:00Z","credentialFingerprint":"private",
    "resetCredits":{"availableCount":3,"nextExpiresAt":"2027-01-01T00:00:00Z","nextCreditId":"c",
    "options":[null,{"label":"Weekly","creditId":"c","description":"Refill","availableCount":2}]}}"""

  @Test fun readsScopedWindowsCreditsAndCountdownWithoutClock() {
    val quota = UsageCodec.limits(limits)
    val window = quota.windows.single()
    assertEquals(0.0, window.remainingPercent)
    assertFalse(window.blocked)
    assertTrue(window.overageAllowed)
    assertEquals(300L, window.windowDurationMins)
    assertEquals(listOf("a"), window.modelIds)
    assertEquals(listOf("b"), window.providerIds)
    assertEquals("1h 0m", window.resetCountdown(quota.checkedAt.epochMs))
    assertEquals("<1m", window.resetCountdown(window.resetsAt.epochMs - 1))
    assertEquals("now", window.resetCountdown(window.resetsAt.epochMs))
    val credits = assertNotNull(quota.resetCredits)
    assertEquals(3L, credits.availableCount)
    assertEquals("c", credits.nextCreditId)
    assertEquals(2L, credits.options.single().availableCount)
    assertTrue(credits.nextExpiresAt.isPresent)
    assertFalse(quota.toString().contains("private"))
  }

  @Test fun skipsUnknownAndInvalidRowsWithoutLosingNeighboringWindows() {
    val weekly = window.replace("session", "weekly").replace("5h", "7d").replace("300", "10080")
    val monthly = window.replace("session", "monthly").replace("5h", "month").replace("2026-12-31T12:00:00+01:00", "later")
    val rows = listOf("null", window.replace("100", "101"), window.replace("100", "1e999"),
      weekly, window.replace("session", "future"), """{"new":[[{}]]}""", monthly)
    val windows = UsageCodec.limits(limits.replace(window, rows.joinToString())).windows
    assertEquals(listOf("weekly", "monthly"), windows.map { it.kind })
    assertEquals(10080L, windows.first().windowDurationMins)
    assertNull(windows.last().resetCountdown(0))
    assertFailsWith<WireFault> { UsageCodec.limits(limits.dropLast(1)) }
    assertFailsWith<WireFault> { UsageCodec.limits("$limits {}") }
  }

  @Test fun readsHostAndHubAccountsButNeverShowsBarsWhenAccessIsDenied() {
    val denied = limits.replaceFirst("{", """{"needsUsageAccess":true,"usageAccessDenied":true,"zeroSpendCap":true,""")
    val accounts = UsageCodec.accounts("""{
      "providers":[{"instanceId":"a","driver":"codex","usageLimits":$denied,"auth":{"email":"a@b","workspaceId":"w"}},
        {"enabled":false,"driver":"codex","instanceId":"b","usageLimits":$limits}],
      "usageLimitSources":[{"accounts":[{"id":"x","driver":"claude","plan":"Pro","usageLimits":$limits}],
        "quotaAccounts":[{"id":"q","label":"Shared","windows":[$window]}],
        "id":"hub","checkedAt":"2026-12-31T10:00:00Z"}]}""")
    assertEquals(listOf("a", "x", "q"), accounts.map { it.id })
    val first = accounts.first()
    assertEquals("w", first.workspaceId)
    assertTrue(first.limits.usageAccessDenied)
    assertTrue(first.limits.needsUsageAccess)
    assertTrue(first.limits.windows.isEmpty())
    assertNull(first.limits.resetCredits)
    assertNull(first.limits.credentialFingerprint)
    assertFalse(first.toString().contains("a@b"))
    assertEquals("Pro", accounts[1].plan)
    assertEquals("hub", accounts.last().sourceId)
    assertTrue(accounts.last().limits.checkedAt.isPresent)
    assertEquals(1, accounts.last().limits.windows.size)
  }

  private val bucket = """{"day":"2026-12-30","provider":"codex","model":"a","sourcePath":"private-dir",
    "totals":{"uncachedInputTokens":5000000000,"cachedInputTokens":20,"cacheCreationTokens":10,
      "outputTokens":7,"reasoningTokens":3},"costUsd":2.75,"t3CostUsd":1.25,"cacheSavingsUsd":0.2,
    "pricedCachedInputTokens":17,"costSource":"providerReported","records":2,"unpricedRecords":0,"sessions":2}"""

  private fun summary(buckets: String = bucket) = """{"contractVersion":6,"readAt":"2026-12-31T00:00:00Z",
    "timeZone":"UTC","sinceDay":"2026-12-30","untilDay":"2026-12-31","revision":"abc","buckets":[$buckets],
    "sources":[{"fingerprint":{"hostId":"mac","provider":"codex","resolvedHomePath":"private-dir",
      "volumeId":"","physicalSourceId":"d"},"distinctSessions":1,"status":"ok"}],
    "accessRequests":[{"instanceId":"other","driver":"claude","provider":"claude","paths":["private-dir"]}],
    "pricing":{"status":"fresh","source":"pricing","fetchedAt":null,"knownModels":1},"scanDurationMs":11}"""

  @Test fun skipsBrokenBucketsAndPreservesCostCoverageAndLargeCounts() {
    val bad = bucket.replace("5000000000", "-1")
    val invalidDay = bucket.replace("2026-12-30", "2026-1x-30")
    val read = UsageCodec.summary(summary("$bad,42,$bucket,$invalidDay,{}"))
    val totals = read.buckets.single().totals
    assertEquals(5000000037L, totals.tokens.totalTokens)
    assertEquals(3L, totals.tokens.reasoningTokens)
    assertEquals(1.25, totals.t3CostUsd)
    assertEquals(17L, totals.pricedCachedInputTokens)
    assertEquals("d", read.sources.single().physicalSourceId)
    val account = UsageCodec.summary(summary().replace(""""distinctSessions":1""", """
      "distinctSessions":1,"accountEvents":{"2026-12-30":2},"accountFill":{"account":"primary",
        "spans":{"2026-12-30":["2026-12-30","2026-12-31"]},"sessions":[{"count":1,"periods":["2026-12-30"]}]}"""))
      .sources.single()
    assertEquals(mapOf("2026-12-30" to 2L), account.accountEvents)
    assertEquals("2026-12-30" to "2026-12-31", account.accountFill?.spans?.get("2026-12-30"))
    assertEquals(listOf(FillSessions(1, listOf("2026-12-30"))), account.accountFill?.sessions)
    assertEquals("other", read.accessRequests.single().instanceId)
    assertFalse(read.toString().contains("private-dir"))
    val older = UsageCodec.summary(summary().replace("Version\":6", "Version\":4")
      .replace("\"pricedCachedInputTokens\":17,", "").replace("\"t3CostUsd\":1.25,", ""))
    assertNull(older.buckets.single().totals.pricedCachedInputTokens)
    assertEquals(0.0, older.buckets.single().totals.t3CostUsd)
  }

  @Test fun reportIdentityComesFromIdEvenWhenInstanceIsNullOrDifferent() {
    val report = """{"createdAt":"2026-12-31T10:00:00Z","notices":[],"accounts":[
      {"id":"a","instanceId":null,"driver":"codex","label":"A","limits":$limits},
      {"id":"b","instanceId":"provider","driver":"codex","label":"B","limits":$limits},
      {"instanceId":"missing-id","driver":"codex","label":"C","limits":$limits}]}"""
    assertEquals(listOf("a", "b"), UsageCodec.accounts(report).map { it.id })
  }

  @Test fun nullQuotaFieldsBehaveLikeOmissions() {
    val accounts = UsageCodec.accounts("""{"providers":[{"instanceId":"a","driver":"codex",
      "workspaceId":null,"email":null,"plan":null,"auth":{"workspaceId":null,"email":null,"label":null},
      "usageLimits":{"checkedAt":"2026-12-31T10:00:00Z","unavailable":null,"credentialFingerprint":null,
      "zeroSpendCap":null,"needsUsageAccess":null,"usageAccessDenied":null,
      "resetCredits":{"availableCount":1,"nextCreditId":null,"options":null},
      "windows":[{"id":"w","label":"Week","kind":"weekly","usedPercent":42,"overageAllowed":null,
      "windowDurationMins":null,"modelIds":null,"providerIds":null}]}},
      {"instanceId":"b","driver":"codex","auth":null,"usageLimits":{"checkedAt":"2026-12-31T10:00:00Z",
      "resetCredits":null,"windows":[]}}],"usageLimitSources":null}""")
    assertEquals(listOf("a", "b"), accounts.map { it.id })
    val quota = accounts.first().limits
    assertEquals(1L, quota.resetCredits?.availableCount)
    assertEquals(QuotaWindow("w", "weekly", "Week", 42.0), quota.windows.single())
  }

  @Test fun nullSummaryFieldsKeepTheBucketAndUnfilteredSource() {
    val cell = bucket.replace("\"private-dir\"", "null").replace("\"t3CostUsd\":1.25", "\"t3CostUsd\":null")
      .replace("\"pricedCachedInputTokens\":17", "\"pricedCachedInputTokens\":null,\"unpricedTokens\":null,\"hourStart\":null")
    val read = UsageCodec.summary(summary(cell).replace("\"physicalSourceId\":\"d\"", "\"physicalSourceId\":null")
      .replace("\"status\":\"ok\"", "\"status\":\"ok\",\"refreshing\":null")
      .replaceFirst("{", """{"modelFilter":null,"notModified":null,"""))
    assertFalse(read.filtered)
    assertFalse(read.sources.single().refreshing)
    assertEquals(0.0, read.buckets.single().totals.t3CostUsd)
    assertNull(read.buckets.single().totals.pricedCachedInputTokens)
  }

  @Test fun snapshotRoundTripKeepsQuotaAttributionAndHistoryWithoutPersistingProviderConfig() {
    val quota = UsageCodec.quotas("""{"providers":[{"driver":"codex","instanceId":"native","usageLimits":$limits}],
      "usageLimitSources":[{"id":"hub","label":"Team","checkedAt":"2026-12-31T10:00:00Z",
        "error":"One account unavailable","unreadProviders":["claude"],
        "quotaAccounts":[{"id":"q","label":"Shared","providerInstanceId":"router","windows":[$window]}],
        "accounts":[{"id":"x","driver":"codex","models":["one"],"usageLimits":$limits}]}]}""")
    assertEquals("router", quota.accounts.last().providerInstanceId)
    assertEquals(listOf("one"), quota.accounts[1].models)
    assertEquals("One account unavailable", quota.sources.single().error)
    val snapshot = quota.copy(summary = UsageCodec.summary(summary()))
    assertEquals(snapshot, UsageCache.decode(UsageCache.encode(snapshot)))
  }

  @Test fun onlyReusesMatchingConditionalReplies() {
    val prior = UsageCodec.summary(summary())
    val update = summary("").replaceFirst("{", """{"notModified":true,""")
    assertSame(prior.buckets, UsageCodec.summary(update, prior).buckets)
    assertFailsWith<WireFault> { UsageCodec.summary(update) }
    assertFailsWith<WireFault> { UsageCodec.summary(update.replace("abc", "def"), prior) }
    assertFailsWith<WireFault> { UsageCodec.summary(update.replace("UTC", "Asia/Tokyo"), prior) }
    assertFailsWith<WireFault> { UsageCodec.summary(summary().replace("Version\":6", "Version\":7")) }
    assertFailsWith<WireFault> { UsageCodec.summary("{}") }
  }
}
