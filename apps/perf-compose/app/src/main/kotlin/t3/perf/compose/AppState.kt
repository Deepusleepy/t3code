package t3.perf.compose

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.commonmark.node.Node
import t3.perf.core.ItemRow
import t3.perf.core.PairingLink
import t3.perf.core.RpcSocket
import t3.perf.core.Session
import t3.perf.core.StreamingMarkdown
import t3.perf.core.T3Auth
import t3.perf.core.environmentId
import t3.perf.core.T3Sync
import t3.perf.core.ThreadRow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** One parsed markdown block. Immutable so Compose skips unchanged blocks while a reply streams. */
@Immutable
class MdBlock(val node: Node, val key: Int) {
  override fun equals(other: Any?) = other is MdBlock && other.node === node && other.key == key
  override fun hashCode() = System.identityHashCode(node) * 31 + key
}

@Immutable
class MdDoc(val blocks: List<MdBlock>)

/** UI state of one timeline row. Text changes in place while it streams. */
class ItemUi(row: ItemRow) {
  val id: String = row.id
  var row by mutableStateOf(row)
  /** Set only for streaming rows, parsed off the main thread (stable prefix + re-parsed tail). */
  var streamDoc by mutableStateOf<MdDoc?>(null)
}

sealed interface Screen {
  data object Home : Screen
  data class Thread(val id: String) : Screen
}

/**
 * Process-wide state. The UI paints from SQLite synchronously; the network sync runs on its own
 * thread and posts row changes here.
 */
class AppState(private val context: Context) {
  val store = SqliteRowStore(context)
  private val main = Handler(Looper.getMainLooper())
  private val io = Executors.newSingleThreadExecutor { Thread(it, "t3-io").apply { isDaemon = true } }
  private val prefs = context.getSharedPreferences("perf-compose", Context.MODE_PRIVATE)

  var screen by mutableStateOf<Screen>(Screen.Home)
  var threads by mutableStateOf<List<ThreadRow>>(emptyList())
  var connection by mutableStateOf("offline")
  val timeline = mutableStateListOf<ItemUi>()
  private val timelineIndex = HashMap<String, ItemUi>()
  var timelineThreadId: String? = null
    private set

  private var sync: T3Sync? = null
  private val streaming = ConcurrentHashMap<String, StreamingMarkdown>()
  private val pendingItems = ConcurrentHashMap<String, Pair<ItemRow, MdDoc?>>()
  @Volatile private var flushPosted = false

  // ---- cold start ---------------------------------------------------------------------------

  /** Reads home rows from SQLite on the calling (main) thread, before any network or JS. */
  fun loadHomeFromStore() {
    val t0 = SystemClock.elapsedRealtimeNanos()
    threads = store.readThreads()
    Perf.info("store home rows=${threads.size} readMs=${ms(t0)}")
  }

  fun lastThreadId(): String? = prefs.getString("lastThread", null)

  // ---- navigation ---------------------------------------------------------------------------

  fun openThread(id: String) {
    val t0 = SystemClock.elapsedRealtimeNanos()
    closeTimeline()
    timelineThreadId = id
    // Paint the tail from SQLite now; T3Sync then reads the whole thread on its own thread and
    // replaces the timeline before applying live events.
    val rows = store.readItems(id, FIRST_PAINT_ROWS)
    replaceTimeline(rows)
    Perf.info("store thread=$id rows=${rows.size} readMs=${ms(t0)}")
    Perf.threadOpening(id, prefs.getString("environmentId", null) ?: "-")
    screen = Screen.Thread(id)
    prefs.edit().putString("lastThread", id).apply()
    sync?.openThread(id)
  }

  fun goHome() {
    closeTimeline()
    screen = Screen.Home
  }

  private fun closeTimeline() {
    timelineThreadId?.let { sync?.closeThread(it) }
    timelineThreadId = null
    timeline.clear()
    timelineIndex.clear()
  }

  private fun replaceTimeline(rows: List<ItemRow>) {
    timeline.clear()
    timelineIndex.clear()
    val uis = rows.map { ItemUi(it) }
    uis.forEach { timelineIndex[it.id] = it }
    timeline.addAll(uis)
  }

  // ---- sync ---------------------------------------------------------------------------------

  /** Pairs if a pairing link is given (or reuses the saved session), then starts the sync. */
  fun startSync(pairingLink: String?) = io.execute {
    try {
      val http = RpcSocket.defaultHttp()
      val saved = prefs.getString("httpBase", null)?.let { base ->
        prefs.getString("token", null)?.let { Session(base, it) }
      }
      val session = if (pairingLink != null) {
        val link = PairingLink.parse(pairingLink)
        if (saved != null && saved.httpBase == link.httpBase && prefs.getString("pairedWith", null) == link.credential) {
          saved
        } else {
          val t0 = SystemClock.elapsedRealtimeNanos()
          T3Auth.pair(http, link).also {
            val environmentId = T3Auth.environmentId(http, it.httpBase)
            prefs.edit().putString("httpBase", it.httpBase).putString("token", it.accessToken)
              .putString("pairedWith", link.credential).putString("environmentId", environmentId).apply()
            Perf.info("paired ${it.httpBase} in ${ms(t0)} ms")
          }
        }
      } else saved
      if (session == null) {
        Perf.info("no session: launch with --es pairingUrl <link>")
        return@execute
      }
      main.post { startWith(http, session) }
    } catch (t: Throwable) {
      Log.e(Perf.TAG, "pairing failed", t)
      main.post { connection = "pairing failed" }
    }
  }

  private fun startWith(http: okhttp3.OkHttpClient, session: Session) {
    if (sync != null) return
    val tap: ((String) -> Unit)? = if (HermesSpike.enabled) HermesSpike::onFrame else null
    val bounded = prefs.getBoolean("bounded", false)
    Perf.info("sync mode: ${if (bounded) "bounded thread snapshots" else "whole-thread snapshots"}")
    val s = T3Sync(http, session, store, SyncListener(), log = { Perf.info("sync: $it") }, frameTap = tap, boundedSnapshots = bounded)
    sync = s
    s.start()
    timelineThreadId?.let { s.openThread(it) }
  }

  /** Runs on the sync thread. */
  private inner class SyncListener : T3Sync.Listener {
    override fun onConnection(state: String) {
      main.post { connection = state }
    }

    override fun onThreads(rows: List<ThreadRow>) {
      main.post { threads = rows }
    }

    override fun onShellSynchronized() { Perf.info("shell synchronized") }

    override fun onTimelineReplaced(threadId: String, rows: List<ItemRow>) {
      rows.filter { it.streaming }.forEach { streamDoc(it) }
      main.post {
        if (timelineThreadId != threadId) return@post
        replaceTimeline(rows)
        rows.forEach { row -> if (row.streaming) streaming[row.id]?.let { timelineIndex[row.id]?.streamDoc = it.toDoc() } }
      }
    }

    override fun onItem(row: ItemRow, appended: String?) {
      if (row.threadId != timelineThreadId) return
      val doc = if (row.streaming || appended != null) streamDoc(row) else { streaming.remove(row.id); null }
      pendingItems[row.id] = row to doc
      if (!flushPosted) {
        flushPosted = true
        // One main-thread pass per burst of deltas; Compose then redraws once per frame.
        main.post { flushItems() }
      }
    }

    override fun onThreadSynchronized(threadId: String) { Perf.info("thread synchronized $threadId") }
  }

  private fun streamDoc(row: ItemRow): MdDoc {
    val md = streaming.getOrPut(row.id) { StreamingMarkdown() }
    md.update(row.text)
    return md.toDoc()
  }

  private fun StreamingMarkdown.toDoc(): MdDoc {
    val stable = stableBlocks
    val out = ArrayList<MdBlock>(stable.size + tail.size)
    stable.forEachIndexed { i, node -> out += MdBlock(node, i) }
    tail.forEachIndexed { i, node -> out += MdBlock(node, stable.size + i) }
    return MdDoc(out)
  }

  private fun flushItems() {
    flushPosted = false
    val batch = HashMap(pendingItems)
    // Remove only what we copied, so an update written meanwhile stays queued.
    batch.forEach { (id, update) -> pendingItems.remove(id, update) }
    for ((id, update) in batch) {
      val (row, doc) = update
      if (row.threadId != timelineThreadId) continue
      val existing = timelineIndex[id]
      if (existing == null) {
        val ui = ItemUi(row)
        ui.streamDoc = doc
        timelineIndex[id] = ui
        // Keep position order; new rows almost always land at the end.
        var index = timeline.size
        while (index > 0 && timeline[index - 1].row.position > row.position) index--
        timeline.add(index, ui)
        if (!row.streaming && doc != null) Perf.streamDone(row)
      } else {
        val wasStreaming = existing.row.streaming || existing.streamDoc != null
        existing.row = row
        existing.streamDoc = if (row.streaming) doc else null
        if (wasStreaming && !row.streaming) Perf.streamDone(row)
      }
    }
  }

  companion object {
    const val FIRST_PAINT_ROWS = 60
    fun ms(t0: Long) = String.format(java.util.Locale.US, "%.1f", (SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
  }
}
