package dev.deepu.fast.app.actions

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** The phone's own date and then time pickers, starting an hour from now. Leaving either picks nothing. */
fun pickTime(context: Context, nowMs: Long, onPicked: (epochMs: Long) -> Unit) {
  val zone = ZoneId.systemDefault()
  val first = Instant.ofEpochMilli(nowMs).atZone(zone).plusHours(1)
  DatePickerDialog(
      context,
      { _, year, month, day ->
        val date = LocalDate.of(year, month + 1, day)
        TimePickerDialog(
            context,
            { _, hour, minute -> onPicked(date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()) },
            first.hour,
            first.minute,
            DateFormat.is24HourFormat(context),
          )
          .show()
      },
      first.year,
      first.monthValue - 1,
      first.dayOfMonth,
    )
    .apply { datePicker.minDate = nowMs }
    .show()
}
