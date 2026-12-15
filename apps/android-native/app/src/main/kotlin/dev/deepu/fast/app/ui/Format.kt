package dev.deepu.fast.app.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object Format {
  fun relative(fromEpochMs: Long, nowMs: Long): String {
    val minutes = (nowMs - fromEpochMs).coerceAtLeast(0) / 60_000
    return when {
      minutes < 1 -> "<1m"
      minutes < 60 -> "${minutes}m"
      minutes < 60 * 24 -> "${minutes / 60}h"
      else -> "${minutes / (60 * 24)}d"
    }
  }

  fun elapsed(fromEpochMs: Long, toEpochMs: Long): String {
    val seconds = (toEpochMs - fromEpochMs).coerceAtLeast(0) / 1000
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return when {
      h > 0 -> "${h}h ${m}m"
      m > 0 -> "${m}m ${s}s"
      else -> "${s}s"
    }
  }

  private val time12 = DateTimeFormatter.ofPattern("h:mm")
  private val time24 = DateTimeFormatter.ofPattern("H:mm")
  private val dayMonth = DateTimeFormatter.ofPattern("M/d")
  private val dayMonthYear = DateTimeFormatter.ofPattern("M/d/yyyy")

  fun messageTime(epochMs: Long, nowMs: Long, is24Hour: Boolean): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(epochMs).atZone(zone)
    val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
    val clock = at.format(if (is24Hour) time24 else time12)
    return when {
      at.toLocalDate() == today -> clock
      at.year == today.year -> "${at.format(dayMonth)} $clock"
      else -> "${at.format(dayMonthYear)} $clock"
    }
  }
}
