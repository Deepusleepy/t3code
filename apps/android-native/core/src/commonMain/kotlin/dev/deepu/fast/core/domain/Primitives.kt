package dev.deepu.fast.core.domain

import kotlin.jvm.JvmInline

/** A server sequence number. [None] means no sequence has been applied yet. */
@JvmInline
value class Seq(val value: Long) : Comparable<Seq> {
  val isKnown: Boolean
    get() = value >= 0

  override fun compareTo(other: Seq): Int = value.compareTo(other.value)

  companion object {
    val None = Seq(-1)
  }
}

/** Epoch milliseconds from the wire, where an absent or null time is [None] instead of a boxed null. */
@JvmInline
value class Timestamp(val epochMs: Long) : Comparable<Timestamp> {
  val isPresent: Boolean
    get() = epochMs > MALFORMED

  val isMalformed: Boolean
    get() = epochMs == MALFORMED

  fun orElse(fallback: Timestamp): Timestamp = if (isPresent) this else fallback

  override fun compareTo(other: Timestamp): Int = epochMs.compareTo(other.epochMs)

  companion object {
    const val ABSENT = Long.MIN_VALUE
    const val MALFORMED = Long.MIN_VALUE + 1
    val None = Timestamp(ABSENT)
  }
}

sealed interface LoadState {
  data object Idle : LoadState

  data object Loading : LoadState

  data class Failed(val reason: String) : LoadState
}

/** Whether a body is whole or the server sent only a preview that a fill can complete. */
sealed interface Detail {
  data object Full : Detail

  data class Clipped(val load: LoadState) : Detail

  companion object {
    val ClippedIdle: Detail = Clipped(LoadState.Idle)
  }
}

/** JSON the model carries without interpreting; presentation reads it when it draws the row. */
@JvmInline value class RawJson(val text: String)

/** [epochMs] as the UTC ISO-8601 instant with milliseconds the host writes, such as `2026-12-15T08:00:00.000Z`. */
internal fun isoInstant(epochMs: Long): String {
  val msOfDay = ((epochMs % 86_400_000L) + 86_400_000L) % 86_400_000L
  val days = (epochMs - msOfDay) / 86_400_000L
  val z = days + 719_468
  val era = (if (z >= 0) z else z - 146_096) / 146_097
  val doe = z - era * 146_097
  val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
  val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
  val mp = (5 * doy + 2) / 153
  val day = doy - (153 * mp + 2) / 5 + 1
  val month = if (mp < 10) mp + 3 else mp - 9
  val year = yoe + era * 400 + if (month <= 2) 1 else 0
  fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
  return "${pad(year, 4)}-${pad(month, 2)}-${pad(day, 2)}T${pad(msOfDay / 3_600_000, 2)}:${pad(msOfDay / 60_000 % 60, 2)}:${pad(msOfDay / 1_000 % 60, 2)}.${pad(msOfDay % 1_000, 3)}Z"
}
