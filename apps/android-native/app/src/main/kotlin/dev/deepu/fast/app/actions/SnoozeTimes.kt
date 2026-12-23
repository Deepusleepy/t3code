package dev.deepu.fast.app.actions

import androidx.compose.runtime.Immutable
import dev.deepu.fast.core.present.INDEFINITE_SNOOZE_MS
import dev.deepu.fast.core.present.isIndefiniteSnooze
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** [wakes] says when in the user's own clock. */
@Immutable
class SnoozeTime(val label: String, val untilEpochMs: Long, val wakes: String?)

class SnoozeTimes(private val nowMs: Long, private val is24Hour: Boolean, private val zone: ZoneId = ZoneId.systemDefault()) {
  private val now: ZonedDateTime = Instant.ofEpochMilli(nowMs).atZone(zone)

  /** The soonest first, never two for the same minute, and last the one that no clock ends. */
  val choices: List<SnoozeTime> by lazy {
    val tomorrow = now.toLocalDate().plusDays(1).atTime(MORNING).atZone(zone)
    val evening = now.toLocalDate().atTime(EVENING).atZone(zone)
    val monday = now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atTime(MORNING).atZone(zone)
    listOf("In 1 hour" to now.plusHours(1), "In 3 hours" to now.plusHours(3), "This evening" to evening, "Tomorrow" to tomorrow, "Next week" to monday)
      .filter { (_, at) -> at.isAfter(now) }
      .sortedBy { (_, at) -> at.toInstant() }
      .distinctBy { (_, at) -> at.toEpochSecond() / 60 }
      .map { (label, at) -> SnoozeTime(label, at.toInstant().toEpochMilli(), clock(at)) } + SnoozeTime("Until I wake it", INDEFINITE_SNOOZE_MS, null)
  }

  /** Reads on after "Snoozed": "until 18:00", "until Mon 09:00". */
  fun until(untilEpochMs: Long): String = if (isIndefiniteSnooze(untilEpochMs)) "until you wake it" else "until " + clock(Instant.ofEpochMilli(untilEpochMs).atZone(zone))

  private fun clock(at: ZonedDateTime): String {
    val day =
      when {
        at.toLocalDate() == now.toLocalDate() -> ""
        at.toLocalDate() < now.toLocalDate().plusDays(DAYS_NAMED_BY_WEEKDAY) -> "EEE "
        at.year == now.year -> "d MMM "
        else -> "d MMM yyyy "
      }
    return at.format(DateTimeFormatter.ofPattern(day + if (is24Hour) "HH:mm" else "h:mm a", Locale.ENGLISH))
  }

  private companion object {
    val MORNING: LocalTime = LocalTime.of(9, 0)
    val EVENING: LocalTime = LocalTime.of(18, 0)
    const val DAYS_NAMED_BY_WEEKDAY = 7L
  }
}
