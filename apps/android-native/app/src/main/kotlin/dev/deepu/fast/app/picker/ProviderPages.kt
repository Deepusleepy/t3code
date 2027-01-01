package dev.deepu.fast.app.picker

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun ProviderPages(
  tabs: List<String?>,
  tab: String?,
  searching: Boolean,
  browse: (String?) -> Unit,
  modifier: Modifier,
  page: @Composable (String?) -> Unit,
) {
  val positions = rememberSaveableStateHolder()
  val scope = rememberCoroutineScope()
  val index = tabs.indexOf(tab)
  BoxWithConstraints(modifier.clipToBounds()) {
    val span = with(LocalDensity.current) { (maxWidth + 8.dp).toPx() }
    var offset by remember(tab, searching, span) { mutableFloatStateOf(0f) }
    var settle by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(tab, searching, span, tabs) { onDispose { settle?.cancel() } }
    val neighbor by remember(tab, searching, span) {
      derivedStateOf { when { offset < 0 -> 1; offset > 0 -> -1; else -> 0 } }
    }
    Box(Modifier.fillMaxSize().horizontalSwipe(!searching && tabs.size > 1, beforeChildren = true,
      drag = { dx ->
        settle?.cancel()
        val edge = index == 0 && dx > 0 || index == tabs.lastIndex && dx < 0
        offset = dx.coerceIn(-span, span) * if (edge) .18f else 1f
      },
      release = { step ->
        val direction = if (index + step in tabs.indices) step else 0
        settle = scope.launch {
          animate(offset, -direction * span, animationSpec = tween(FastMotion.CONTROL, easing = FastMotion.provider)) { x, _ -> offset = x }
          if (direction != 0) browse(tabs[index + direction])
          offset = 0f
        }
      },
    )) {
      @Composable
      fun show(at: Int, delta: Int) {
        val id = tabs.getOrNull(at)
        val key = if (searching) "search" else if (id == null) "favorites" else "provider:$id"
        key(key) {
          Box(Modifier.fillMaxSize().graphicsLayer { translationX = offset + delta * span }) {
            positions.SaveableStateProvider(key) { page(id) }
          }
        }
      }
      show(index, 0)
      if (neighbor != 0 && index + neighbor in tabs.indices) show(index + neighbor, neighbor)
    }
  }
}
