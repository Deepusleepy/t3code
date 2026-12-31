package dev.deepu.fast.app.usage

import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.usage.HostUsage
import dev.deepu.fast.core.usage.ProviderLimits
import dev.deepu.fast.core.usage.UsageRange
import dev.deepu.fast.core.usage.UsageStatus
import dev.deepu.fast.core.usage.UsageTotals
import java.text.DateFormat
import java.util.Date
import java.util.Locale

internal fun providerName(driver: String) = when (driver) {
  "claudeAgent" -> "Claude"
  "opencode" -> "OpenCode"
  "githubCopilot" -> "GitHub Copilot"
  "http" -> "Quota"
  else -> driver.replaceFirstChar { it.uppercase() }
}

internal val ProviderLimits.probeFailed get() = unavailable == "probeFailed"

internal fun Timestamp.localTime(): String =
  DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))

internal fun HostUsage.notice(label: String, range: UsageRange?): String? {
  val message = when (status) {
    UsageStatus.Online -> return if (excludedFrom(range)) {
      "$label · Totals incomplete. Refresh to include this computer’s usage for the same dates."
    } else null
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
