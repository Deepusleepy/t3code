package dev.deepu.fast.app.details

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.ui.chromeTween
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Stable
internal class DetailsMotion(
  private val scope: CoroutineScope,
  private val fling: Float,
  initiallyOpen: Boolean,
  private val changed: (Boolean) -> Unit,
) {
  var mounted by mutableStateOf(initiallyOpen)
    private set
  private var height by mutableFloatStateOf(0f)
  private var fraction by mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
  private var pixels = 0f
  private var held = false
  private var target = initiallyOpen
  private var animation: Job? = null
  val progress = { fraction }

  fun measure(size: Int) {
    height = size.toFloat()
    if (held && height > 0) {
      pixels = pixels.coerceIn(0f, height)
      fraction = pixels / height
    }
  }

  fun grab() {
    animation?.cancel()
    held = true
    pixels = fraction * height
    mounted = true
  }

  fun move(delta: Float): Float {
    val before = pixels
    pixels = (pixels + delta).coerceIn(0f, height.takeIf { it > 0f } ?: Float.MAX_VALUE)
    if (height > 0f) fraction = pixels / height
    return pixels - before
  }

  fun release(velocity: Float) {
    if (!held) return
    if (height == 0f) {
      animation = scope.launch {
        snapshotFlow { height }.first { it > 0f }
        release(velocity)
      }
      return
    }
    val open = when {
      velocity >= fling -> true
      velocity <= -fling -> false
      else -> pixels + .12f * velocity >= height / 2f
    }
    settle(open, velocity)
  }

  fun cancel() = settle(target, 0f)

  fun settle(open: Boolean, velocity: Float? = null) {
    val wasMounted = mounted
    if (!wasMounted && !open) return
    animation?.cancel()
    held = false
    mounted = true
    target = open
    changed(open)
    animation = scope.launch {
      if (!wasMounted) {
        snapshotFlow { height }.first { it > 0f }
        withFrameNanos { }
      }
      val end = if (open) 1f else 0f
      val h = height.coerceAtLeast(1f)
      val spec = if (velocity == null) chromeTween<Float>(if (open) 185 else 150)
        else spring(dampingRatio = 1f, stiffness = 900f, visibilityThreshold = .5f / h)
      animate(fraction, end, initialVelocity = (velocity ?: 0f) / h, animationSpec = spec) { value, _ ->
        fraction = value.coerceIn(0f, 1f)
      }
      fraction = end
      mounted = open
      if (!open) height = 0f
    }
  }

  fun pull(clearFocus: () -> Unit) = Modifier.pointerInput(this) {
    val tracker = VelocityTracker()
    detectDragGestures(
      orientationLock = Orientation.Vertical,
      shouldAwaitTouchSlop = { animation?.isActive != true },
      onDragStart = { down, _, _ ->
        clearFocus()
        grab()
        tracker.resetTracking()
        tracker.addPointerInputChange(down)
      },
      onDragEnd = { up ->
        tracker.addPointerInputChange(up)
        release(tracker.calculateVelocity().y)
      },
      onDragCancel = ::cancel,
    ) { change, delta ->
      tracker.addPointerInputChange(change)
      move(delta.y)
    }
  }

  @Composable
  fun body(scroll: ScrollState): Modifier {
    val connection = remember(this, scroll) {
      object : NestedScrollConnection {
        var fromTop = false
        var dragging = false

        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
          if (source != NestedScrollSource.UserInput) return Offset.Zero
          if (!dragging && fromTop && available.y < 0f && scroll.value == 0) {
            grab()
            dragging = true
          }
          return if (dragging) Offset(0f, move(available.y)) else Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
          if (!dragging) return Velocity.Zero
          dragging = false
          release(available.y)
          return Velocity(0f, available.y)
        }
      }
    }
    return Modifier.pointerInput(connection) {
      awaitPointerEventScope {
        while (true) {
          val event = awaitPointerEvent(PointerEventPass.Initial)
          val down = event.changes.firstOrNull { it.pressed && !it.previousPressed }
          if (down != null) connection.fromTop = scroll.value == 0 && (scroll.maxValue == 0 || down.position.y <= 56.dp.toPx())
          if (event.changes.none { it.pressed }) connection.fromTop = false
        }
      }
    }.nestedScroll(connection)
  }
}
