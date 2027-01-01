package dev.deepu.fast.app.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Immutable
class FastMotion(
  val timerTickMs: Long,
  val relativeTimeTickMs: Long,
  val copiedFlashMs: Long,
  val disabledAlpha: Float,
) {
  companion object {
    const val QUICK = 105
    const val CONTROL = 160
    const val LIST = 185
    const val NAV = 245
    const val PARALLAX = 0.22f
    val main = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
    val outgoing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val provider = CubicBezierEasing(0.18f, 0.8f, 0.22f, 1f)

    fun settle(remaining: Float, reducedMotion: Boolean = false) =
      duration(maxOf(QUICK, (NAV * remaining.coerceIn(0f, 1f)).roundToInt()), reducedMotion)

    fun menu(opening: Boolean, remaining: Float, reducedMotion: Boolean = false): Int {
      val full = if (opening) LIST else CONTROL
      return duration(maxOf(QUICK, (full * sqrt(remaining.coerceIn(0f, 1f))).roundToInt()), reducedMotion)
    }

    fun duration(ms: Int, reducedMotion: Boolean) = if (reducedMotion) 0 else ms

    fun <T> spec(ms: Int, reducedMotion: Boolean = false, exiting: Boolean = false) =
      tween<T>(duration(ms, reducedMotion), easing = if (exiting) outgoing else main)
  }
}
