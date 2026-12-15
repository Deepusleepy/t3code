package dev.deepu.fast.core.domain

import dev.deepu.fast.core.EnvironmentId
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

/** One pairing of this device with a host. [gen] is never reused: it bumps on re-pair or grant change. */
data class Owner(val env: EnvironmentId, val gen: Long)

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
