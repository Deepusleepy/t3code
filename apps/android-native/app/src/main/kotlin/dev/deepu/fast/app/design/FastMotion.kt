package dev.deepu.fast.app.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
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
    val provider = CubicBezierEasing(0.18f, 0.8f, 0.22f, 1f)

    fun menu(opening: Boolean, remaining: Float, reducedMotion: Boolean = false): Int {
      val full = if (opening) LIST else CONTROL
      return duration(maxOf(QUICK, (full * sqrt(remaining.coerceIn(0f, 1f))).roundToInt()), reducedMotion)
    }

    fun duration(ms: Int, reducedMotion: Boolean) = if (reducedMotion) 0 else ms

    fun stiffnessFor(ms: Int): Float = when {
      ms >= NAV -> 520f
      ms >= LIST -> 700f
      ms >= CONTROL -> 850f
      else -> 1100f
    }

    inline fun <reified T> spec(
      ms: Int,
      reducedMotion: Boolean = false,
      exiting: Boolean = false,
      visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> {
      if (reducedMotion || ms == 0) return snap()
      @Suppress("UNCHECKED_CAST")
      val threshold = visibilityThreshold ?: if (T::class == Float::class) 0.001f as T else null
      return spring(
        dampingRatio = if (exiting) 1f else 0.88f,
        stiffness = stiffnessFor(ms),
        visibilityThreshold = threshold,
      )
    }

    fun pixelSpec(
      ms: Int,
      reducedMotion: Boolean = false,
      exiting: Boolean = false,
    ): FiniteAnimationSpec<Float> =
      if (reducedMotion || ms == 0) snap()
      else spring(dampingRatio = if (exiting) 1f else 0.88f, stiffness = stiffnessFor(ms), visibilityThreshold = 0.5f)
  }
}
