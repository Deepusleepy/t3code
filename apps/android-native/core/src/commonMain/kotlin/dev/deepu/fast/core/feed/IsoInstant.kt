package dev.deepu.fast.core.feed

object IsoInstant {
  fun parseEpochMs(value: String?): Long? {
    val ms = parseEpochMsPrimitive(value)
    return if (ms == INVALID) null else ms
  }

  internal const val INVALID = Long.MIN_VALUE

  internal fun parseEpochMsPrimitive(value: String?): Long {
    if (value == null || value.length < 19) return INVALID
    if (value[4] != '-' || value[7] != '-' || (value[10] != 'T' && value[10] != ' ')) return INVALID
    if (value[13] != ':' || value[16] != ':') return INVALID
    val year = digits4(value, 0)
    val month = digits2(value, 5)
    val day = digits2(value, 8)
    val hour = digits2(value, 11)
    val minute = digits2(value, 14)
    val second = digits2(value, 17)
    if ((year or month or day or hour or minute or second) < 0) return INVALID
    var index = 19
    val length = value.length
    var millis = 0
    if (index < length && value[index] == '.') {
      index++
      var scale = 100
      while (index < length) {
        val d = value[index] - '0'
        if (d < 0 || d > 9) break
        millis += d * scale
        scale /= 10
        index++
      }
    }
    var offsetMinutes = 0
    if (index < length) {
      when (val tz = value[index]) {
        'Z', 'z' -> index++
        '+', '-' -> {
          val sign = if (tz == '-') -1 else 1
          val offsetHour = digits2(value, index + 1)
          if (offsetHour < 0) return INVALID
          val minuteStart = if (index + 3 < length && value[index + 3] == ':') index + 4 else index + 3
          val offsetMinute = digits2(value, minuteStart).let { if (it < 0) 0 else it }
          offsetMinutes = sign * (offsetHour * 60 + offsetMinute)
        }
        else -> return INVALID
      }
    }
    val days = daysFromCivil(year, month, day)
    val seconds = days * 86_400L + hour * 3_600L + minute * 60L + second - offsetMinutes * 60L
    return seconds * 1_000L + millis
  }

  private fun digits2(value: String, start: Int): Int {
    if (start + 2 > value.length) return -1
    val d0 = value[start] - '0'
    val d1 = value[start + 1] - '0'
    return if (d0 in 0..9 && d1 in 0..9) d0 * 10 + d1 else -1
  }

  private fun digits4(value: String, start: Int): Int {
    if (start + 4 > value.length) return -1
    val d0 = value[start] - '0'
    val d1 = value[start + 1] - '0'
    val d2 = value[start + 2] - '0'
    val d3 = value[start + 3] - '0'
    return if (d0 in 0..9 && d1 in 0..9 && d2 in 0..9 && d3 in 0..9) d0 * 1000 + d1 * 100 + d2 * 10 + d3 else -1
  }

  private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val monthIndex = (month + 9) % 12
    val dayOfYear = (153 * monthIndex + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097L + dayOfEra - 719_468L
  }
}
