package t3.perf.compose

import android.util.Log
import t3.perf.core.ItemRow

/**
 * Benchmark markers. The text matches the harness on perf-rn (`T3PERF <event> <detail>`, read
 * with logcat's own timestamps). home-rows: first drawn frame holding a Home row (Ui.kt,
 * drawWithContent). thread-rows <env>:<id>: first drawn timeline row after each open (Ui.kt).
 */
object Perf {
  const val TAG = "T3PerfCompose"
  /** Marker lines go out under this tag so the harness's logcat filter sees them. */
  var markerTag = "T3PERF"

  private var homeMarked = false
  private var threadMarkedFor: String? = null
  private val streamDoneMarked = HashSet<String>()

  fun mark(event: String, detail: String) = Log.i(markerTag, "T3PERF $event $detail")
  fun info(message: String) = Log.i(TAG, message)

  /** First drawn frame that holds a home thread row. */
  fun homeRowDrawn() {
    if (homeMarked) return
    homeMarked = true
    mark("home-rows", "-")
  }

  fun threadOpening(id: String, environmentId: String) {
    threadMarkedFor = null; pendingThread = id; pendingEnvironment = environmentId
  }
  private var pendingThread: String? = null
  private var pendingEnvironment = "-"

  /** First drawn frame that holds a timeline row of the thread just opened. */
  fun threadRowDrawn(id: String, rows: Int) {
    if (pendingThread != id || threadMarkedFor == id) return
    threadMarkedFor = id
    mark("thread-rows", "$pendingEnvironment:$id")
    info("thread-rows $id rows=$rows")
  }

  /** A streamed reply finished (its done delta was applied to the UI state). */
  fun streamDone(row: ItemRow) {
    if (!streamDoneMarked.add(row.id)) return
    mark("stream-done", row.id)
  }
}
