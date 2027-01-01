package dev.deepu.fast.app.details

import dev.deepu.fast.app.files.byteWords
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.details.volumes
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.present.ThreadModel
import java.text.DateFormat
import java.text.NumberFormat
import java.time.Instant
import java.util.Date

internal object DetailsWords {
  fun status(model: ThreadModel, row: ThreadSummary?): String {
    Words.status(model.status)?.let { return it }
    if (model.requests.any { it.answerable } || row?.pendingRequest?.blocking == true) return "Waiting for you"
    return when (row?.status) {
      RunStatus.Failed -> row.lastError?.takeIf { it.isNotBlank() }?.let { "Failed · $it" } ?: "Failed"
      RunStatus.Preparing, RunStatus.Starting -> "Starting"
      RunStatus.Queued -> "Queued"
      RunStatus.Running -> "Working"
      RunStatus.Waiting -> "Waiting"
      RunStatus.Interrupted, RunStatus.Cancelled -> "Stopped"
      RunStatus.RolledBack -> "Rolled back"
      RunStatus.Completed -> "Done"
      else -> when {
        model.stop?.leftBehind == false -> "Working"
        row?.latestRunCompletedAt?.isPresent == true -> "Done"
        else -> "Idle"
      }
    }
  }

  fun context(usage: ContextUsage): String {
    val number = NumberFormat.getIntegerInstance()
    return "Context · " + number.format(usage.usedTokens) + (usage.maxTokens?.let { " / " + number.format(it) } ?: "") + " tokens"
  }

  private fun time(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

  private fun parse(instant: String?) = instant?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

  private fun percent(value: Double) = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }.format(value)

  fun usage(limits: UsageLimits, now: Long): List<String> = buildList {
    if (limits.needsUsageAccess) {
      add("Usage access required")
      return@buildList
    }
    if (limits.unavailable != null || limits.windows.isEmpty()) {
      add(limits.message?.takeIf { it.isNotBlank() } ?: "Usage unavailable")
      return@buildList
    }
    val checked = parse(limits.checkedAt)
    val stale = checked == null || now - checked > 2 * 60_000 || limits.windows.any { (parse(it.resetsAt) ?: Long.MAX_VALUE) <= now }
    if (stale) add(if (checked == null) "Usage may be out of date" else "Out of date · Checked ${time(checked)}")
    for (window in limits.windows) {
      val reset = parse(window.resetsAt)?.takeIf { it > now }
      add("${window.label} · ${percent(window.usedPercent / 100)} used" + (reset?.let { " · Resets ${time(it)}" } ?: ""))
    }
  }

  private fun size(bytes: Long): String {
    if (bytes < 1_073_741_824L) return byteWords(bytes)
    val value = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(bytes / 1_073_741_824.0)
    return "$value GB"
  }

  fun cpu(sample: HostResources) = sample.cpuUtilization?.let { "${percent(it)} CPU" }

  fun load(sample: HostResources): List<String> = buildList {
    add("Computer · ${time(sample.sampledAt)}")
    sample.cpuUtilization?.let { add("CPU · ${percent(it)}") }
    add("RAM · ${size((sample.totalMemoryBytes - sample.availableMemoryBytes).coerceAtLeast(0L))} / ${size(sample.totalMemoryBytes)}")
    for (disk in sample.volumes) {
      val name = listOfNotNull(disk.mount.ifBlank { "Disk" }, "WSL".takeIf { disk.isWslDrive }, "T3".takeIf { disk.isT3Storage }).joinToString(" · ")
      add("$name · ${size(disk.freeBytes)} free of ${size(disk.totalBytes)}")
    }
  }
}
