package dev.deepu.fast.app.ui

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class FormatTest {
  @Test
  fun messageTimeHandles12And24HourAndCrossYear() {
    val zone = ZoneId.systemDefault()
    val now = ZonedDateTime.of(2026, 12, 15, 14, 5, 0, 0, zone).toInstant().toEpochMilli()
    val sameDayMidnight = ZonedDateTime.of(2026, 12, 15, 0, 7, 0, 0, zone).toInstant().toEpochMilli()
    val sameDayNoon = ZonedDateTime.of(2026, 12, 15, 12, 30, 0, 0, zone).toInstant().toEpochMilli()
    val sameYear = ZonedDateTime.of(2026, 3, 4, 15, 9, 0, 0, zone).toInstant().toEpochMilli()
    val priorYear = ZonedDateTime.of(2025, 11, 2, 9, 45, 0, 0, zone).toInstant().toEpochMilli()

    assertEquals("12:07", Format.messageTime(sameDayMidnight, now, is24Hour = false))
    assertEquals("0:07", Format.messageTime(sameDayMidnight, now, is24Hour = true))
    assertEquals("12:30", Format.messageTime(sameDayNoon, now, is24Hour = false))
    assertEquals("3/4 3:09", Format.messageTime(sameYear, now, is24Hour = false))
    assertEquals("3/4 15:09", Format.messageTime(sameYear, now, is24Hour = true))
    assertEquals("11/2/2025 9:45", Format.messageTime(priorYear, now, is24Hour = false))
  }
}
