package dev.deepu.fast.app.picker

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal fun commitsSwipe(distance: Float, width: Float, milliseconds: Long) =
  distance > minOf(45f, .13f * width) || distance > 17f && distance / milliseconds.coerceAtLeast(1) > .34f

@Composable
internal fun Modifier.horizontalSwipe(
  enabled: Boolean,
  beforeChildren: Boolean = false,
  rightOnly: Boolean = false,
  drag: (Float) -> Unit = {},
  release: (Int) -> Unit = {},
  onStep: (Int) -> Unit = {},
): Modifier {
  val move by rememberUpdatedState(drag)
  val finish by rememberUpdatedState(release)
  val step by rememberUpdatedState(onStep)
  if (!enabled) return this
  return pointerInput(beforeChildren, rightOnly) {
    val pass = if (beforeChildren) PointerEventPass.Initial else PointerEventPass.Main
    val edge = 24.dp.toPx()
    val slop = 6.dp.toPx()
    awaitEachGesture {
      val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
      if (down.position.x !in edge..(size.width - edge)) return@awaitEachGesture
      var claimed = false
      var commit = 0
      try {
        while (true) {
          val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
          if (change.id != down.id || change.isConsumed) break
          val delta = change.position - down.position
          if (!claimed) {
            if (!change.pressed || change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
            if (maxOf(abs(delta.x), abs(delta.y)) < slop) continue
            if (abs(delta.y) >= abs(delta.x) * .92f || rightOnly && delta.x <= 0) break
            claimed = true
          }
          change.consume()
          move(delta.x)
          if (!change.pressed) {
            if (commitsSwipe(abs(delta.x) / density, size.width / density, change.uptimeMillis - down.uptimeMillis)) {
              commit = if (delta.x < 0) 1 else -1
            }
            break
          }
        }
      } finally {
        if (claimed) finish(commit)
      }
      if (commit != 0) step(commit)
    }
  }
}
