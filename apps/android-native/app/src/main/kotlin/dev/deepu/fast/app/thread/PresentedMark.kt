package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.PerfMarks
import dev.deepu.fast.app.PerfMarksPublished
import dev.deepu.fast.app.rememberPerfMarksFrames
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.ThreadHandle

/**
 * Reports [model] as presented in the frame that draws it, and again after each return to the
 * front ([fronts] goes up by one on each). It must be the last child of the screen's root so no
 * sibling can cull it; its own layer keeps the redraw to 1 dp.
 */
@Composable
fun PresentedMark(handle: ThreadHandle, model: ThreadModel, fronts: IntState) {
  val marked = if (BuildConfig.BENCH_BUILD) remember(handle) { BooleanArray(2) } else null
  val drawn = if (BuildConfig.BENCH_BUILD) remember(handle) { arrayOfNulls<ThreadModel>(1) } else null
  val frames = if (BuildConfig.BENCH_BUILD) rememberPerfMarksFrames() else null
  if (BuildConfig.BENCH_BUILD) PerfMarksPublished(handle)
  Spacer(
    Modifier.size(1.dp).graphicsLayer().drawBehind {
      fronts.intValue
      handle.presented(model)
      if (drawn != null && frames != null && drawn[0] !== model) {
        drawn[0] = model
        PerfMarks.threadDrawn(frames, handle.ref, model)
      }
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
