package dev.deepu.fast.core.sync

object Timestamps {
  /** Parses `YYYY-MM-DDTHH:MM:SS[.fff…](Z|±HH:MM)` into epoch milliseconds, or null when malformed. */
  fun parseMs(text: String?): Long? {
    if (text == null || text.length < 20) return null
    fun digits(start: Int, count: Int): Int? {
      var value = 0
      for (index in start until start + count) {
        val char = text.getOrNull(index) ?: return null
        if (char !in '0'..'9') return null
        value = value * 10 + (char - '0')
      }
      return value
    }
    val year = digits(0, 4) ?: return null
    if (text[4] != '-' || text[7] != '-' || (text[10] != 'T' && text[10] != 't' && text[10] != ' ') || text[13] != ':' || text[16] != ':') return null
    val month = digits(5, 2) ?: return null
    val day = digits(8, 2) ?: return null
    val hour = digits(11, 2) ?: return null
    val minute = digits(14, 2) ?: return null
    val second = digits(17, 2) ?: return null
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
    var index = 19
    var millis = 0
    if (text.getOrNull(index) == '.') {
      index++
      var scale = 100
      while (index < text.length && text[index] in '0'..'9') {
        millis += (text[index] - '0') * scale
        scale /= 10
        index++
      }
    }
    val offsetMinutes =
      when (text.getOrNull(index)) {
        'Z', 'z' -> 0.also { index++ }
        '+', '-' -> {
          val sign = if (text[index] == '-') -1 else 1
          val offsetHour = digits(index + 1, 2) ?: return null
          val offsetMinute = (if (text.getOrNull(index + 3) == ':') digits(index + 4, 2) else digits(index + 3, 2)) ?: return null
          index = text.length
          sign * (offsetHour * 60 + offsetMinute)
        }
        else -> return null
      }
    if (index != text.length) return null
    val days = daysFromCivil(year, month, day)
    return ((days * 86_400L + hour * 3_600L + minute * 60L + second) - offsetMinutes * 60L) * 1_000L + millis
  }

  private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = (if (month <= 2) year - 1 else year).toLong()
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
  }
}
