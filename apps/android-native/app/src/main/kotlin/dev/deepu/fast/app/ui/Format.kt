package dev.deepu.fast.app.ui

import java.time.Instant
import java.time.ZoneId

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

  fun messageTime(epochMs: Long, nowMs: Long, is24Hour: Boolean): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(epochMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone)
    val hour = if (is24Hour) at.hour else ((at.hour % 12).let { if (it == 0) 12 else it })
    val min = at.minute
    val sb = StringBuilder(16)
    val sameDay = at.year == today.year && at.dayOfYear == today.dayOfYear
    if (!sameDay) {
      sb.append(at.monthValue).append('/').append(at.dayOfMonth)
      if (at.year != today.year) sb.append('/').append(at.year)
      sb.append(' ')
    }
    sb.append(hour).append(':')
    if (min < 10) sb.append('0')
    sb.append(min)
    return sb.toString()
  }
}
