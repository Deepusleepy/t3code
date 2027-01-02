package dev.deepu.fast.app.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

private val selectionTrackSpring = spring(dampingRatio = 1f, stiffness = 1200f, visibilityThreshold = 0.001f)

@Composable
internal fun Modifier.selectionTrack(index: Int, count: Int, inset: Dp): Modifier {
  val position = animateFloatAsState(index.toFloat(), selectionTrackSpring, label = "Selection")
  return layout { measurable, constraints ->
    val margin = inset.roundToPx()
    val step = (constraints.maxWidth - 2 * margin).coerceAtLeast(0).toFloat() / count
    val height = (constraints.maxHeight - 2 * margin).coerceAtLeast(0)
    val thumb = measurable.measure(Constraints.fixed(step.roundToInt(), height))
    val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    layout(constraints.maxWidth, constraints.maxHeight) {
      thumb.placeRelativeWithLayer(margin, margin) {
        translationX = step * position.value * direction
      }
    }
  }
}
