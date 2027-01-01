package dev.deepu.fast.app.thread

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.IntState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.PerfMarks
import dev.deepu.fast.app.PerfMarksPublished
import dev.deepu.fast.app.rememberPerfMarksThread
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.ThreadHandle

@Composable
internal fun PresentedMark(handle: ThreadHandle, fronts: IntState) {
  key(handle) { PresentedMark(handle, handle.model.collectAsStateWithLifecycle().value, fronts) }
}

/**
 * Reports [model] as presented in the frame that draws it, and again after each return to the
 * front ([fronts] goes up by one on each). It must be the last child of the screen's root so no
 * sibling can cull it; its own layer keeps the redraw to 1 dp.
 */
@Composable
fun PresentedMark(handle: ThreadHandle, model: ThreadModel, fronts: IntState) {
  val marked = if (BuildConfig.BENCH_BUILD) remember(handle) { BooleanArray(2) } else null
  val onDrawn = if (BuildConfig.BENCH_BUILD) rememberPerfMarksThread(handle) else null
  if (BuildConfig.BENCH_BUILD) PerfMarksPublished(handle)
  Spacer(
    Modifier.size(1.dp).graphicsLayer().drawBehind {
      fronts.intValue
      handle.presented(model)
      onDrawn?.invoke(model)
      if (marked != null) {
        if (!marked[0] && model.rows.isNotEmpty() && model.status != ThreadStatus.Current) {
          marked[0] = true
          PerfMarks.threadPaintStale(handle.ref)
        }
        if (!marked[1] && model.status == ThreadStatus.Current) {
          marked[1] = true
          PerfMarks.threadCurrent(handle.ref)
        }
      }
    }
  )
}
