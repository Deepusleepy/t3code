package dev.deepu.fast.app.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt

@Composable
internal fun Modifier.selectionTrack(index: Int, count: Int, inset: Dp): Modifier {
  val position = animateFloatAsState(index.toFloat(), tween(160, easing = FastMotion.provider), label = "Selection")
  return layout { measurable, constraints ->
    val margin = inset.roundToPx()
    val step = (constraints.maxWidth - 2 * margin).coerceAtLeast(0).toFloat() / count
    val height = (constraints.maxHeight - 2 * margin).coerceAtLeast(0)
    val thumb = measurable.measure(Constraints.fixed(step.roundToInt(), height))
    layout(constraints.maxWidth, constraints.maxHeight) {
      thumb.placeRelative(margin + (step * position.value).roundToInt(), margin)
    }
  }
}
