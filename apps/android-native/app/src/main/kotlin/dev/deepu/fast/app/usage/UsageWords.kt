package dev.deepu.fast.app.usage

import dev.deepu.fast.core.usage.HostUsage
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

internal fun HostUsage.notice(label: String): String? {
  val message = when (status) {
    UsageStatus.Online -> return null
    UsageStatus.AccessDenied -> return "$label · Usage access restricted. Check permissions on this computer."
    UsageStatus.Disconnected -> "Offline"
    UsageStatus.Stale -> if (snapshot == null && refreshing) return null else "Usage may be out of date"
  }
  val checked = snapshot?.accounts?.maxOfOrNull { it.limits.checkedAt }
  val last = listOfNotNull(checked, snapshot?.summary?.readAt).maxOrNull()
  if (last == null || !last.isPresent) return "$label · $message"
  val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(last.epochMs))
  return "$label · $message · Last updated $time"
}

internal fun UsageTotals.price() = when {
  unpricedRecords > 0 && unpricedRecords == records -> null
  costUsd > 0 && costUsd < 0.01 -> "<$0.01"
  else -> String.format(Locale.US, "$%,.2f", costUsd)
}

internal fun tokens(count: Long) = String.format(Locale.US, "%,d", count)
