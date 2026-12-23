package dev.deepu.fast.core.domain

/** A time kept as four bytes and a two-bit mode beside the time it follows. One too far away for that is [EXTRAS], and its owner keeps it whole. */
internal object TimeDelta {
  const val SAME = 0
  const val DELTA = 1
  const val ABSENT_OR_MALFORMED = 2
  const val EXTRAS = 3
  const val MODE_MASK = 0x3

  fun mode(base: Timestamp, value: Timestamp): Int {
    if (value == base) return SAME
    if (!value.isPresent) return ABSENT_OR_MALFORMED
    if (base.isPresent) {
      val diff = value.epochMs - base.epochMs
      if (diff in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && base.epochMs + diff == value.epochMs) return DELTA
    }
    return EXTRAS
  }

  fun pack(base: Timestamp, value: Timestamp): Int =
    when (mode(base, value)) {
      DELTA -> (value.epochMs - base.epochMs).toInt()
      ABSENT_OR_MALFORMED -> if (value.epochMs == Timestamp.ABSENT) 0 else 1
      else -> 0
    }

  fun unpack(mode: Int, baseMs: Long, delta: Int, wholeMs: Long): Timestamp =
    when (mode) {
      SAME -> Timestamp(baseMs)
      DELTA -> Timestamp(baseMs + delta.toLong())
      ABSENT_OR_MALFORMED -> Timestamp(if (delta == 0) Timestamp.ABSENT else Timestamp.MALFORMED)
      else -> Timestamp(wholeMs)
    }
}
