package dev.deepu.fast.core.feed

object IsoInstant {
  fun parseEpochMs(value: String?): Long? {
    if (value == null || value.length < 19) return null
    val year = digits(value, 0, 4) ?: return null
    if (value[4] != '-' || value[7] != '-' || (value[10] != 'T' && value[10] != ' ')) return null
    if (value[13] != ':' || value[16] != ':') return null
    val month = digits(value, 5, 2) ?: return null
    val day = digits(value, 8, 2) ?: return null
    val hour = digits(value, 11, 2) ?: return null
    val minute = digits(value, 14, 2) ?: return null
    val second = digits(value, 17, 2) ?: return null
    var index = 19
    var millis = 0
    if (index < value.length && value[index] == '.') {
      index++
      var scale = 100
      while (index < value.length && value[index].isDigit()) {
        millis += (value[index] - '0') * scale
        scale /= 10
        index++
      }
    }
    var offsetMinutes = 0
    if (index < value.length) {
      when (value[index]) {
        'Z', 'z' -> index++
        '+', '-' -> {
          val sign = if (value[index] == '-') -1 else 1
          val offsetHour = digits(value, index + 1, 2) ?: return null
          val minuteStart = if (value.getOrNull(index + 3) == ':') index + 4 else index + 3
          val offsetMinute = digits(value, minuteStart, 2) ?: 0
          offsetMinutes = sign * (offsetHour * 60 + offsetMinute)
        }
        else -> return null
      }
    }
    val days = daysFromCivil(year, month, day)
    val seconds = days * 86_400L + hour * 3_600L + minute * 60L + second - offsetMinutes * 60L
    return seconds * 1_000L + millis
  }

  private fun digits(value: String, start: Int, count: Int): Int? {
    if (start + count > value.length) return null
    var result = 0
    for (index in start until start + count) {
      val char = value[index]
      if (char !in '0'..'9') return null
      result = result * 10 + (char - '0')
    }
    return result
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
