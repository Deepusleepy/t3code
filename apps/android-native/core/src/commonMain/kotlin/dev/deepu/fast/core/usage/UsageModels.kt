package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp

data class QuotaWindow(
  val id: String,
  val kind: String,
  val label: String,
  val usedPercent: Double,
  val resetsAt: Timestamp = Timestamp.None,
  val windowDurationMins: Long? = null,
  val overageAllowed: Boolean = false,
  val modelIds: List<String> = emptyList(),
  val providerIds: List<String> = emptyList(),
) {
  val remainingPercent get() = 100.0 - usedPercent
  val blocked get() = usedPercent >= 100 && !overageAllowed
}

data class ResetCreditOption(
  val creditId: String,
  val label: String,
  val description: String,
  val availableCount: Long,
  val expiresAt: Timestamp,
)

data class ResetCredits(
  val availableCount: Long,
  val nextExpiresAt: Timestamp,
  val nextCreditId: String?,
  val options: List<ResetCreditOption>,
)

data class ProviderLimits(
  val checkedAt: Timestamp,
  val windows: List<QuotaWindow>,
  val resetCredits: ResetCredits? = null,
  val zeroSpendCap: Boolean = false,
  val needsUsageAccess: Boolean = false,
  val usageAccessDenied: Boolean = false,
  val unavailable: String? = null,
  val credentialFingerprint: String? = null,
  val message: String? = null,
) {
  val restricted get() = needsUsageAccess || usageAccessDenied
  override fun toString() = "ProviderLimits(checkedAt=$checkedAt, windows=${windows.size})"
}

data class UsageAccount(
  val id: String,
  val driver: String,
  val limits: ProviderLimits,
  val displayName: String? = null,
  val email: String? = null,
  val workspaceId: String? = null,
  val plan: String? = null,
  val sourceId: String? = null,
  val fromReport: Boolean = false,
  val providerInstanceId: String? = null,
  val sourceLabel: String? = null,
  val models: List<String> = emptyList(),
) {
  internal val isNative get() = sourceId == null && !fromReport
  override fun toString() = "UsageAccount(driver=$driver, limits=$limits)"
}

data class TokenTotals(
  val uncachedInputTokens: Long = 0,
  val cachedInputTokens: Long = 0,
  val cacheCreationTokens: Long = 0,
  val outputTokens: Long = 0,
  val reasoningTokens: Long = 0,
) {
  val inputTokens get() = uncachedInputTokens + cachedInputTokens + cacheCreationTokens
  val totalTokens get() = inputTokens + outputTokens

  operator fun plus(other: TokenTotals) = TokenTotals(
    uncachedInputTokens + other.uncachedInputTokens,
    cachedInputTokens + other.cachedInputTokens,
    cacheCreationTokens + other.cacheCreationTokens,
    outputTokens + other.outputTokens,
    reasoningTokens + other.reasoningTokens,
  )
}

data class UsageTotals(
  val tokens: TokenTotals = TokenTotals(),
  val costUsd: Double = 0.0,
  val t3CostUsd: Double = 0.0,
  val cacheSavingsUsd: Double = 0.0,
  val pricedCachedInputTokens: Long? = 0,
  val records: Long = 0,
  val unpricedRecords: Long = 0,
) {
  operator fun plus(other: UsageTotals) = UsageTotals(
    tokens + other.tokens,
    costUsd + other.costUsd,
    t3CostUsd + other.t3CostUsd,
    cacheSavingsUsd + other.cacheSavingsUsd,
    if (pricedCachedInputTokens == null || other.pricedCachedInputTokens == null) null
    else pricedCachedInputTokens + other.pricedCachedInputTokens,
    records + other.records,
    unpricedRecords + other.unpricedRecords,
  )
}

data class UsageModel(val provider: String, val model: String)

data class UsageBucket(
  val day: String,
  val hourStart: String?,
  val model: UsageModel,
  val sourcePath: String?,
  val totals: UsageTotals,
  val costSource: String,
  val sessions: Long,
  val unpricedTokens: Long?,
) {
  override fun toString() = "UsageBucket(day=$day, model=$model)"
}

data class AccountFill(
  val account: String,
  val spans: Map<String, Pair<String, String>>,
  val sessions: List<FillSessions>,
)

data class FillSessions(val count: Long, val periods: List<String>)

data class UsageSource(
  val provider: String,
  val hostId: String,
  val resolvedHomePath: String,
  val volumeId: String,
  val physicalSourceId: String?,
  val status: String,
  val distinctSessions: Long,
  val refreshing: Boolean,
  val message: String? = null,
  val accountEvents: Map<String, Long>? = null,
  val accountFill: AccountFill? = null,
) {
  override fun toString() = "UsageSource(provider=$provider, status=$status)"
}

data class UsageAccessRequest(val instanceId: String, val driver: String, val provider: String)

data class UsageRange(val sinceDay: String, val untilDay: String, val timeZone: String)

data class UsageSummary(
  val contractVersion: Int,
  val readAt: Timestamp,
  val range: UsageRange,
  val buckets: List<UsageBucket>,
  val sources: List<UsageSource>,
  val accessRequests: List<UsageAccessRequest> = emptyList(),
  val revision: String? = null,
  val filtered: Boolean = false,
)

data class UsageLimitSource(
  val id: String,
  val label: String?,
  val error: String?,
  val unreadProviders: List<String>,
) {
  override fun toString() = "UsageLimitSource(failed=${error != null})"
}

data class UsageSnapshot(
  val accounts: List<UsageAccount>,
  val summary: UsageSummary? = null,
  val sources: List<UsageLimitSource> = emptyList(),
  val historyFailed: Boolean = false,
)

enum class UsageStatus { Online, Stale, AccessDenied, Disconnected }

data class HostUsage(
  val environment: EnvironmentId,
  val status: UsageStatus,
  val snapshot: UsageSnapshot? = null,
  val refreshing: Boolean = false,
  val loadingHistory: Boolean = false,
)

data class CreditSource(val environment: EnvironmentId, val account: UsageAccount)

data class AccountUsage(val account: UsageAccount, val environments: Set<EnvironmentId>, val creditSource: CreditSource? = null)

data class AggregatedUsage(
  val hosts: List<HostUsage>,
  val accounts: List<AccountUsage>,
  val range: UsageRange?,
  val totals: UsageTotals,
  val byProvider: Map<String, UsageTotals>,
  val byModel: Map<UsageModel, UsageTotals>,
  val distinctSessions: Long,
  val byDay: Map<String, UsageTotals> = emptyMap(),
)
