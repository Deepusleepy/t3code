package dev.deepu.fast.app.picker

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

@Stable
internal class ProviderMotion(
  private val scope: CoroutineScope,
  private val last: Int,
  initial: Int,
) {
  var index by mutableIntStateOf(initial)
    private set
  var position by mutableFloatStateOf(initial.toFloat())
    private set
  var neighbor by mutableIntStateOf(-1)
    private set
  private var settle: Job? = null
  private var start: Float? = null

  fun drag(pages: Float) {
    if (start == null) {
      settle?.cancel()
      start = index + (position - index).coerceIn(-1f, 1f)
    }
    val next = (checkNotNull(start) + pages).coerceIn(index - 1f, index + 1f)
    position = next.coerceIn(0f, last.toFloat())
    neighbor = if (position == index.toFloat()) -1 else index + (position - index).sign.toInt()
  }

  fun release(step: Int) {
    val distance = position - index
    val direction = when {
      step * distance > 0 -> step
      abs(distance) >= .5f -> distance.sign.toInt()
      else -> 0
    }
    select((index + direction).coerceIn(0, last))
  }

  fun select(target: Int) {
    start = null
    settle?.cancel()
    if (index != target) neighbor = index
    index = target
    val end = target.toFloat()
    val remaining = abs(position - end).coerceAtMost(1f)
    if (remaining == 0f) {
      neighbor = -1
      return
    }
    settle = scope.launch {
      animate(position, end, animationSpec = tween(90 + (50 * remaining).toInt(),
        easing = CubicBezierEasing(.18f, .8f, .22f, 1f))) { value, _ -> position = value }
      neighbor = -1
    }
  }

  fun offset(page: Int): Float {
    val span = abs(index - neighbor).coerceAtLeast(1)
    return (page - position) / span
  }
}

@Composable
internal fun ProviderPages(
  tabs: List<String?>,
  motion: ProviderMotion,
  searching: Boolean,
  positions: SaveableStateHolder,
  modifier: Modifier,
  page: @Composable (String?) -> Unit,
) {
  val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
  val gap = with(LocalDensity.current) { 8.dp.toPx() }
  var width by remember { mutableIntStateOf(0) }
  Box(modifier.clipToBounds().onSizeChanged { width = it.width }
    .horizontalSwipe(!searching && tabs.size > 1, beforeChildren = true,
      drag = { dx -> motion.drag(-sign * dx / (width + gap)) },
      release = { step, _ -> motion.release(step * sign) },
    )) {
    for (slot in 0..1) {
      val active = slot == 0
      val at = if (active) motion.index else motion.neighbor
      if (!active && (searching || at !in tabs.indices)) continue
      val id = tabs[at]
      val key = if (searching) "search" else if (id == null) "favorites" else "provider:$id"
      key(key) {
        Box((if (active) Modifier.fillMaxWidth() else Modifier.matchParentSize()).graphicsLayer {
          translationX = if (searching) 0f else sign * motion.offset(at) * (size.width + gap)
        }) {
          positions.SaveableStateProvider(key) { page(id) }
        }
      }
    }
  }
}
