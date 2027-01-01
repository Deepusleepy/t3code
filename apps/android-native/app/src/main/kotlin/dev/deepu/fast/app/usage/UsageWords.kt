package dev.deepu.fast.app.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.usage.UsageAccount
import dev.deepu.fast.core.usage.HostUsage
import dev.deepu.fast.core.usage.ProviderLimits
import dev.deepu.fast.core.usage.UsageStatus
import dev.deepu.fast.core.usage.UsageTotals
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val uuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

internal fun String.usageLabel() = takeUnless { it.isBlank() || '@' in it || uuid.containsMatchIn(it) }

internal fun Map<EnvironmentId, String>.computer(id: EnvironmentId) = (get(id) ?: id.value).usageLabel() ?: "Computer"

internal fun UsageAccount.cardTitle(number: Int?): String {
  val name = when (displayName?.lowercase()) {
    "personal" -> "Personal"
    "work" -> "Work"
    else -> number?.let { "Account $it" }
  }
  return listOfNotNull(providerName(driver), name, plan?.usageLabel()).joinToString(" · ")
}

internal fun providerName(driver: String) = when (driver) {
  "claudeAgent" -> "Claude"
  "opencode" -> "OpenCode"
  "githubCopilot" -> "GitHub Copilot"
  "http" -> "Quota"
  else -> driver.usageLabel()?.replaceFirstChar { it.uppercase() } ?: "Provider"
}

internal val ProviderLimits.probeFailed get() = unavailable == "probeFailed"

internal fun Timestamp.localTime(): String =
  DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))

internal fun HostUsage.notice(label: String): String? {
  val message = when (status) {
    UsageStatus.Online -> return null
    UsageStatus.AccessDenied -> return "$label · Usage access restricted. Check permissions on this computer."
    UsageStatus.Disconnected -> "Offline"
    UsageStatus.Stale -> when {
      snapshot != null -> "Usage may be out of date"
      refreshing -> return null
      else -> "Couldn’t load usage"
    }
  }
  if (snapshot?.accounts?.any { it.limits.probeFailed } == true) return "$label · $message"
  val checked = snapshot?.accounts?.maxOfOrNull { it.limits.checkedAt }
  val last = listOfNotNull(checked, snapshot?.summary?.readAt).maxOrNull()
  if (last == null || !last.isPresent) return "$label · $message"
  return "$label · $message · Last updated ${last.localTime()}"
}

internal fun UsageTotals.price() = when {
  unpricedRecords > 0 && unpricedRecords == records -> null
  costUsd > 0 && costUsd < 0.01 -> "<$0.01"
  else -> String.format(Locale.US, "$%,.2f", costUsd)
}

internal fun tokens(count: Long) = String.format(Locale.US, "%,d", count)
