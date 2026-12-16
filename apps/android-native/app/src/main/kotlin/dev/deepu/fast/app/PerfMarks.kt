package dev.deepu.fast.app

import android.util.Log
import dev.deepu.fast.core.ThreadRef

internal object PerfMarks {
  private const val TAG = "T3Perf"
  private val THREAD_ID = Regex("\"threadId\"\\s*:\\s*\"([^\"]+)\"")

  fun touchDown(ref: ThreadRef) {
    if (BuildConfig.BENCH_BUILD) Log.i(TAG, "touch_down thread=${ref.threadId.value}")
  }

  fun subscribeSent(frame: String) {
    if (!BuildConfig.BENCH_BUILD || !frame.contains("\"orchestration.subscribeThread\"")) return
    val threadId = THREAD_ID.find(frame)?.groupValues?.getOrNull(1) ?: return
    Log.i(TAG, "subscribe_sent thread=$threadId")
  }

  fun threadPaintStale(ref: ThreadRef) {
    if (BuildConfig.BENCH_BUILD) Log.i(TAG, "thread_paint_stale thread=${ref.threadId.value}")
  }

  fun threadCurrent(ref: ThreadRef) {
    if (BuildConfig.BENCH_BUILD) Log.i(TAG, "thread_current thread=${ref.threadId.value}")
  }
}
