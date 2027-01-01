package dev.deepu.fast.app.picker

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun ProviderPages(
  tabs: List<String?>,
  tab: String?,
  searching: Boolean,
  browse: (String?) -> Unit,
  modifier: Modifier,
  position: MutableFloatState,
  page: @Composable (String?) -> Unit,
) {
  val positions = rememberSaveableStateHolder()
  val scope = rememberCoroutineScope()
  val index = tabs.indexOf(tab)
  BoxWithConstraints(modifier.clipToBounds()) {
    val span = with(LocalDensity.current) { (maxWidth + 8.dp).toPx() }
    var offset by remember(tab, searching, span) { mutableFloatStateOf(0f) }
    var origin by remember(tab, searching, span) { mutableFloatStateOf(0f) }
    var settle by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(tab, searching, span, tabs) { onDispose { settle?.cancel(); position.floatValue = Float.NaN } }
    val neighbor by remember(tab, searching, span) {
      derivedStateOf { when { offset < 0 -> 1; offset > 0 -> -1; else -> 0 } }
    }
    Box(Modifier.fillMaxWidth().horizontalSwipe(!searching && tabs.size > 1, beforeChildren = true,
      drag = { dx ->
        if (settle != null) {
          settle?.cancel()
          settle = null
          origin = offset
        }
        val next = (origin + dx).coerceIn(-span, span)
        val edge = index == 0 && next > 0 || index == tabs.lastIndex && next < 0
        offset = if (edge) next * .18f else next
        position.floatValue = index - offset / span
      },
      release = { step, velocity ->
        val desired = when {
          offset * step < 0 -> step
          offset < -span * .5f -> 1
          offset > span * .5f -> -1
          else -> 0
        }
        val direction = if (index + desired in tabs.indices) desired else 0
        settle = scope.launch {
          animate(offset, -direction * span, initialVelocity = velocity.coerceIn(-span * 6, span * 6),
            animationSpec = spring(dampingRatio = .88f, stiffness = 520f)) { x, _ ->
            offset = x
            position.floatValue = index - x / span
          }
          if (direction != 0) browse(tabs[index + direction])
          offset = 0f
          origin = 0f
          if (direction == 0) position.floatValue = Float.NaN
        }
      },
    )) {
      @Composable
      fun show(at: Int, delta: Int) {
        val id = tabs.getOrNull(at)
        val key = if (searching) "search" else if (id == null) "favorites" else "provider:$id"
        key(key) {
          Box((if (delta == 0) Modifier.fillMaxWidth() else Modifier.matchParentSize()).graphicsLayer { translationX = offset + delta * span }) {
            positions.SaveableStateProvider(key) { page(id) }
          }
        }
      }
      show(index, 0)
      if (neighbor != 0 && index + neighbor in tabs.indices) show(index + neighbor, neighbor)
    }
  }
}
