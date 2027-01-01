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

@Composable
internal fun Modifier.horizontalSwipe(
  enabled: Boolean,
  beforeChildren: Boolean = false,
  peek: ((Boolean) -> Unit)? = null,
  onStep: (Int) -> Unit = {},
): Modifier {
  val step by rememberUpdatedState(onStep)
  val reveal by rememberUpdatedState(peek)
  if (!enabled) return this
  return pointerInput(beforeChildren) {
    val pass = if (beforeChildren) PointerEventPass.Initial else PointerEventPass.Main
    val edge = 24.dp.toPx()
    val threshold = 44.dp.toPx()
    awaitEachGesture {
      val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
      if (down.position.x !in edge..(size.width - edge)) return@awaitEachGesture
      var claimed = false
      try {
        while (true) {
          val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
          if (change.id != down.id || change.isConsumed) break
          val delta = change.position - down.position
          if (!claimed) {
            if (!change.pressed) break
            if (delta.getDistance() < viewConfiguration.touchSlop) continue
            if (abs(delta.x) < abs(delta.y) * 1.4f || (reveal != null && delta.x <= 0)) break
            claimed = true
          }
          change.consume()
          reveal?.invoke(delta.x >= threshold / 2)
          if (!change.pressed) {
            if (abs(delta.x) >= threshold) step(if (delta.x < 0) 1 else -1)
            break
          }
        }
      } finally {
        if (claimed) reveal?.invoke(false)
      }
    }
  }
}
