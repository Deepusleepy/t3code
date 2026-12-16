package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.runtime.ThreadHandle

/**
 * Reports [model] as presented in the frame that draws it, and again after each return to the
 * front ([fronts] goes up by one on each). It must be the last child of the screen's root so no
 * sibling can cull it; its own layer keeps the redraw to 1 dp.
 */
@Composable
fun PresentedMark(handle: ThreadHandle, model: ThreadModel, fronts: IntState) {
  Spacer(
    Modifier.size(1.dp).graphicsLayer().drawBehind {
      fronts.intValue
      handle.presented(model)
    }
  )
}
