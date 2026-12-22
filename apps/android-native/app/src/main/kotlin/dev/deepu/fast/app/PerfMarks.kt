package dev.deepu.fast.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Trace
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.ThreadHandle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What a benchmark reads from the log and the system trace. Everything here is dead code unless the
 * build has `-PbenchBuild=true`, and `verifyReleaseHasNoPerfMarks` fails a shipping build in which any
 * of it survives, so every mark belongs in this file.
 */
internal object PerfMarks {
  private const val TAG = "T3Perf"
  private const val LISTED_ROWS = 40

  fun touchDown(ref: ThreadRef) = mark { "touch_down thread=${ref.threadId.value}" }

  fun lifecycle(event: AppLifecycle) = mark { if (event == AppLifecycle.Foreground) "app_front" else "app_hidden" }

  fun network(context: Context, event: NetworkEvent) = mark {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val carrier = manager.getNetworkCapabilities(manager.activeNetwork)
    val via =
      when {
        carrier == null -> "unknown"
        carrier.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        carrier.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
        else -> "other"
      }
    if (event == NetworkEvent.Available) "network_back via=$via" else "network_lost"
  }

  fun signed(startNs: Long) = mark { "dpop_sign_us=${(System.nanoTime() - startNs) / 1000}" }

  fun threadPaintStale(ref: ThreadRef) = mark { "thread_paint_stale thread=${ref.threadId.value}" }

  fun threadCurrent(ref: ThreadRef) = mark { "thread_current thread=${ref.threadId.value}" }

  fun threadDrawn(frames: PerfMarksFrames, ref: ThreadRef, model: ThreadModel) {
    if (!BuildConfig.BENCH_BUILD) return
    val number = Drawn.next()
    frames.whenShown {
      Drawn.tell(number, "thread", "thread=${ref.threadId.value} revision=${model.revision} status=${model.status} rows=${model.rows.size}") { "messages=${messages(model)}" }
    }
  }

  fun listDrawn(frames: PerfMarksFrames, model: ThreadListModel) {
    if (!BuildConfig.BENCH_BUILD) return
    val number = Drawn.next()
    frames.whenShown {
      Drawn.tell(number, "list", "revision=${model.revision} rows=${model.rows.size}") {
        "threads=${model.rows.take(LISTED_ROWS).joinToString(",") { "${named(it.ref.threadId.value)}:${named(it.title.orEmpty())}:${it.status}" }}"
      }
    }
  }

  fun published(ref: ThreadRef, model: ThreadModel) = mark { "thread_published thread=${ref.threadId.value} revision=${model.revision} status=${model.status}" }

  fun sockets(delegate: WireSocketFactory): WireSocketFactory = if (BuildConfig.BENCH_BUILD) PerfMarksSockets(delegate) else delegate

  fun begin(section: String) {
    if (BuildConfig.BENCH_BUILD) Trace.beginSection(section)
  }

  fun end() {
    if (BuildConfig.BENCH_BUILD) Trace.endSection()
  }

  inline fun mark(text: () -> String) {
    if (BuildConfig.BENCH_BUILD) Log.i(TAG, text())
  }

  private fun messages(model: ThreadModel): String {
    val shown = ArrayList<String>(LISTED_ROWS)
    for (row in model.rows.asReversed()) {
      when (row) {
        is UserMessageRow -> shown += "${named(row.messageId.value)}:${row.text.length}:${named(row.text)}"
        is AssistantMessageRow -> shown += "${named(row.messageId.value)}:${row.text.length}:${named(row.text.toString())}"
        else -> continue
      }
      if (shown.size == LISTED_ROWS) break
    }
    return shown.asReversed().joinToString(",")
  }

  private fun named(text: String): String = Integer.toHexString(text.hashCode())

  /** Each drawn frame gets a number when it is drawn, a line once it is shown and a line with what it held, so a reader can tell that one is missing. */
  private object Drawn {
    private var frame = 0
    private val background: Executor = Executors.newSingleThreadExecutor { work -> Thread(work, "perf-marks").apply { priority = Thread.MIN_PRIORITY } }

    fun next(): Int = ++frame

    fun tell(number: Int, kind: String, what: String, held: () -> String) {
      mark { "${kind}_drawn frame=$number $what" }
      background.execute { mark { "${kind}_rows frame=$number $what ${held()}" } }
    }
  }
}

/**
 * Tells what a frame drew once that frame reached the display's queue. Android collects a frame's
 * commit callbacks before it draws, so one registered while drawing would wait for the next frame.
 */
internal class PerfMarksFrames(private val view: View) : ViewTreeObserver.OnPreDrawListener {
  private var drawing = ArrayList<() -> Unit>()

  fun whenShown(tell: () -> Unit) {
    drawing += tell
  }

  override fun onPreDraw(): Boolean {
    val frame = ArrayList<() -> Unit>()
    drawing = frame
    view.viewTreeObserver.registerFrameCommitCallback { frame.forEach { it() } }
    return true
  }
}

@Composable
private fun rememberPerfMarksFrames(): PerfMarksFrames {
  val view = LocalView.current
  val frames = remember(view) { PerfMarksFrames(view) }
  DisposableEffect(frames) {
    view.viewTreeObserver.addOnPreDrawListener(frames)
    onDispose { view.viewTreeObserver.removeOnPreDrawListener(frames) }
  }
  return frames
}

/**
 * Takes each model as it is drawn and marks the ones not drawn before. It is a plain function so that
 * no type of this file is part of a signature in a shipping build.
 */
@Composable
internal fun rememberPerfMarksThread(handle: ThreadHandle): (ThreadModel) -> Unit {
  val frames = rememberPerfMarksFrames()
  return remember(handle, frames) {
    var last: ThreadModel? = null
    fun drawn(model: ThreadModel) {
      if (last === model) return
      last = model
      PerfMarks.threadDrawn(frames, handle.ref, model)
    }
    ::drawn
  }
}

/** Names every publication of [handle]'s model from off the main thread. Its caller asks for `BENCH_BUILD`. */
@Composable
internal fun PerfMarksPublished(handle: ThreadHandle) {
  LaunchedEffect(handle) { withContext(Dispatchers.Default) { handle.model.collect { PerfMarks.published(handle.ref, it) } } }
}

/** Its caller asks for `BENCH_BUILD`, because a composable that returns at once still ships. */
@Composable
internal fun PerfMarksList(model: ThreadListModel) {
  val frames = rememberPerfMarksFrames()
  val drawn = remember { arrayOfNulls<ThreadListModel>(1) }
  Spacer(
    Modifier.size(1.dp).graphicsLayer().drawBehind {
      if (drawn[0] !== model) {
        drawn[0] = model
        PerfMarks.listDrawn(frames, model)
      }
    }
  )
}

/** One list item, with its composition and its measure as sections of the system trace. */
@Composable
internal inline fun PerfMarksItem(kind: () -> Int, crossinline content: @Composable () -> Unit) {
  if (!BuildConfig.BENCH_BUILD) {
    content()
  } else {
    val shownKind = kind()
    Layout({
      PerfMarks.begin("item_compose $shownKind")
      content()
      PerfMarks.end()
    }) { roots, constraints ->
      PerfMarks.begin("item_measure $shownKind")
      val placed = roots.map { it.measure(constraints) }
      PerfMarks.end()
      layout(placed.maxOfOrNull { it.width } ?: 0, placed.sumOf { it.height }) {
        var y = 0
        for (root in placed) {
          root.place(0, y)
          y += root.height
        }
      }
    }
  }
}

private class PerfMarksSockets(private val delegate: WireSocketFactory) : WireSocketFactory {
  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
    PerfMarks.mark { "socket_dial" }
    val streams = ConcurrentHashMap<String, String>()
    val answered = ConcurrentHashMap.newKeySet<String>()
    val socket =
      delegate.open(
        url,
        headers,
        object : WireListener {
          override fun onOpen() {
            PerfMarks.mark { "socket_open" }
            listener.onOpen()
          }

          override fun onMessage(text: String) {
            received(text, streams, answered)
            listener.onMessage(text)
          }

          override fun onClosed(failure: Throwable?, httpCode: Int?) {
            PerfMarks.mark { "socket_closed" }
            listener.onClosed(failure, httpCode)
          }
        },
      )
    return object : WireSocket by socket {
      override fun send(text: String): Boolean = socket.send(text).also { sent -> if (sent) sent(text, streams) }
    }
  }

  private fun sent(frame: String, streams: MutableMap<String, String>) {
    if ("\"Ping\"" in frame) return PerfMarks.mark { "probe_start" }
    val stream =
      when {
        "\"orchestration.subscribeThread\"" in frame -> "thread=${THREAD.find(frame)?.groupValues?.get(1) ?: return}"
        "\"orchestration.subscribeShell\"" in frame -> "list"
        "\"subscribeServerConfig\"" in frame || "\"server.getConfig\"" in frame -> CONFIG
        else -> return
      }
    REQUEST.find(frame)?.let { streams[it.groupValues[1]] = stream }
    PerfMarks.mark { "subscribe_sent $stream" }
  }

  private fun received(frame: String, streams: Map<String, String>, answered: MutableSet<String>) {
    if (frame.length < PONG_CHARS && "\"Pong\"" in frame) return PerfMarks.mark { "probe_end" }
    val request = ANSWERED.find(frame)?.groupValues?.get(1) ?: return
    val stream = streams[request] ?: return
    if (answered.add(request)) PerfMarks.mark { if (stream == CONFIG) "config_in" else "first_answer $stream chars=${frame.length}" }
    if ("\"synchronized\"" in frame) PerfMarks.mark { "marker_in $stream" }
  }

  private companion object {
    const val CONFIG = "config"
    const val PONG_CHARS = 64
    val THREAD = Regex("\"threadId\"\\s*:\\s*\"([^\"]+)\"")
    val REQUEST = Regex("\"id\"\\s*:\\s*\"?([^\",}]+)")
    val ANSWERED = Regex("\"requestId\"\\s*:\\s*\"?([^\",}]+)")
  }
}
