package t3.perf.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Keeps the per-row store in step with one environment: the shell (thread list) always, and the
 * threads the UI has open. Everything runs on one background thread; the UI only gets row
 * changes through [Listener] and never parses JSON.
 */
class T3Sync(
  private val http: OkHttpClient,
  private val session: Session,
  private val store: RowStore,
  private val listener: Listener,
  private val log: (String) -> Unit = {},
  private val frameTap: ((String) -> Unit)? = null,
  /**
   * Ask for the server's bounded thread snapshot (newest window, like client-runtime's
   * acceptBoundedSnapshot + acceptPrunedOffWindowMessages) instead of the whole thread. The spike
   * has no history paging, so older rows past that window are never fetched in this mode.
   */
  private val boundedSnapshots: Boolean = false,
) {
  interface Listener {
    fun onConnection(state: String) {}
    /** Home rows after a change, newest first, archived threads left out. */
    fun onThreads(rows: List<ThreadRow>) {}
    fun onShellSynchronized() {}
    fun onTimelineReplaced(threadId: String, rows: List<ItemRow>) {}
    /** An item was added or changed; for streaming text, [row] carries the whole text so far. */
    fun onItem(row: ItemRow, appended: String?) {}
    fun onThreadSynchronized(threadId: String) {}
  }

  private val executor: ScheduledExecutorService = object : java.util.concurrent.ScheduledThreadPoolExecutor(1, { r ->
    Thread(r, "t3-sync").apply { isDaemon = true }
  }) {
    override fun execute(command: Runnable) = super.execute {
      try { command.run() } catch (t: Throwable) { log("sync task failed: $t\n${t.stackTraceToString().take(2000)}") }
    }
  }
  private var socket: RpcSocket? = null
  private var shellRequest: String? = null
  private val shell = LinkedHashMap<String, ThreadRow>()
  private var shellLoaded = false
  private val open = HashMap<String, OpenThread>()
  private var stopped = false
  private var reconnectDelayMs = 500L

  private class OpenThread(val id: String) {
    var request: String? = null
    val rows = LinkedHashMap<String, ItemRow>()
    var nextPosition = 0
    var loaded = false
  }

  fun start() = executor.execute {
    stopped = false
    connect()
    executor.scheduleWithFixedDelay({ keepAlive() }, 5, 5, TimeUnit.SECONDS)
  }

  fun stop() = executor.execute {
    stopped = true
    socket?.close()
    socket = null
  }

  fun openThread(threadId: String) = executor.execute {
    if (open.containsKey(threadId)) return@execute
    val state = OpenThread(threadId)
    open[threadId] = state
    subscribeThread(state)
  }

  fun closeThread(threadId: String) = executor.execute {
    val state = open.remove(threadId) ?: return@execute
    state.request?.let { socket?.interrupt(it) }
  }

  private fun connect() {
    if (stopped) return
    listener.onConnection("connecting")
    val s = RpcSocket(http, session, object : RpcSocket.Events {
      override fun onOpen() = executor.execute { onSocketOpen() }
      override fun onClosed(reason: String) = executor.execute { onSocketClosed(this@T3Sync.socket, reason) }
    }, frameTap)
    socket = s
    s.connect()
  }

  private fun onSocketOpen() {
    reconnectDelayMs = 500L
    listener.onConnection("open")
    subscribeShell()
    open.values.forEach { it.request = null; subscribeThread(it) }
  }

  private fun onSocketClosed(which: RpcSocket?, reason: String) {
    log("socket closed: $reason")
    if (which !== socket && which != null) return
    socket = null
    shellRequest = null
    listener.onConnection("closed")
    if (stopped) return
    executor.schedule({ connect() }, reconnectDelayMs, TimeUnit.MILLISECONDS)
    reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(8_000)
  }

  private fun keepAlive() {
    val s = socket ?: return
    val idle = s.idleNanos()
    if (idle > TimeUnit.SECONDS.toNanos(20)) {
      log("socket idle for ${idle / 1_000_000} ms, reconnecting")
      s.close()
      onSocketClosed(s, "idle")
    } else if (idle > TimeUnit.SECONDS.toNanos(5)) {
      s.ping()
    }
  }

  // ---- shell -------------------------------------------------------------------------------

  private fun subscribeShell() {
    val s = socket ?: return
    if (!shellLoaded) {
      shell.clear()
      store.readThreads().forEach { shell[it.id] = it }
      shellLoaded = true
    }
    val after = store.cursor(CursorKeys.SHELL)
    val payload = buildJsonObject {
      if (after != null && shell.isNotEmpty()) put("afterSequence", after)
      put("requestCompletionMarker", true)
    }
    shellRequest = s.request("orchestration.subscribeShell", payload, object : RpcSocket.Stream {
      override fun onChunk(values: JsonArray) = executor.execute { applyShell(values) }
      override fun onExit(exit: JsonElement) = executor.execute {
        log("shell stream exit: ${exit.toString().take(300)}")
      }
    })
  }

  private fun applyShell(values: JsonArray) {
    val batch = StoreBatch()
    var changed = false
    var synchronized = false
    for (item in values) {
      when (item["kind"].str()) {
        "snapshot" -> {
          // A snapshot that lists resolved repository roots only enriches project identities.
          if (item["resolvedRepositoryIdentityRoots"] != null) continue
          val snapshot = item["snapshot"]
          val rows = snapshot["threads"].arr().orEmpty().mapNotNull { RowMapping.thread(it) }
          shell.clear()
          rows.forEach { shell[it.id] = it }
          batch.replaceThreads = rows
          batch.upsertThreads.clear()
          batch.deleteThreads.clear()
          snapshot["snapshotSequence"].long()?.let { batch.cursors[CursorKeys.SHELL] = it }
          changed = true
        }
        "thread.updated" -> {
          val row = RowMapping.thread(item["thread"] ?: continue, item["location"].str() ?: "active") ?: continue
          if (row.archived) {
            shell.remove(row.id); batch.deleteThreads += row.id; batch.upsertThreads.remove(row.id)
          } else {
            shell[row.id] = row; batch.upsertThreads[row.id] = row; batch.deleteThreads.remove(row.id)
          }
          item["sequence"].long()?.let { batch.cursors[CursorKeys.SHELL] = it }
          changed = true
        }
        "thread.removed" -> {
          val id = item["threadId"].str() ?: continue
          shell.remove(id); batch.deleteThreads += id; batch.upsertThreads.remove(id)
          item["sequence"].long()?.let { batch.cursors[CursorKeys.SHELL] = it }
          changed = true
        }
        "project.updated", "project.removed", "cursor" ->
          item["sequence"].long()?.let { batch.cursors[CursorKeys.SHELL] = it }
        "synchronized" -> synchronized = true
        else -> Unit
      }
    }
    if (!batch.isEmpty) store.write(batch)
    if (changed) listener.onThreads(sortedShell())
    if (synchronized) listener.onShellSynchronized()
  }

  private fun sortedShell(): List<ThreadRow> = shell.values.filter { !it.archived }.sortedByDescending { it.updatedAt }

  // ---- thread ------------------------------------------------------------------------------

  private fun subscribeThread(state: OpenThread) {
    val s = socket ?: return
    if (!state.loaded) {
      store.readItems(state.id).forEach { state.rows[it.id] = it }
      state.nextPosition = (state.rows.values.maxOfOrNull { it.position } ?: -1) + 1
      state.loaded = true
      // The UI painted only the tail; hand it every cached row before live events arrive.
      if (state.rows.isNotEmpty()) listener.onTimelineReplaced(state.id, state.rows.values.toList())
    }
    val after = store.cursor(CursorKeys.thread(state.id))
    val payload = buildJsonObject {
      put("threadId", state.id)
      if (after != null && state.rows.isNotEmpty()) put("afterSequence", after)
      put("requestCompletionMarker", true)
      put("acceptTextDeltas", true)
      if (boundedSnapshots) { put("acceptBoundedSnapshot", true); put("acceptPrunedOffWindowMessages", true) }
    }
    state.request = s.request("orchestration.subscribeThread", payload, object : RpcSocket.Stream {
      override fun onChunk(values: JsonArray) = executor.execute { applyThread(state, values) }
      override fun onExit(exit: JsonElement) = executor.execute {
        log("thread ${state.id} stream exit: ${exit.toString().take(300)}")
      }
    })
  }

  private fun resync(state: OpenThread, why: String) {
    log("thread ${state.id} resync: $why")
    state.request?.let { socket?.interrupt(it) }
    state.rows.clear()
    state.nextPosition = 0
    val s = socket ?: return
    state.request = s.request("orchestration.subscribeThread", buildJsonObject {
      put("threadId", state.id); put("requestCompletionMarker", true); put("acceptTextDeltas", true)
      if (boundedSnapshots) { put("acceptBoundedSnapshot", true); put("acceptPrunedOffWindowMessages", true) }
    }, object : RpcSocket.Stream {
      override fun onChunk(values: JsonArray) = executor.execute { applyThread(state, values) }
      override fun onExit(exit: JsonElement) = Unit
    })
  }

  private fun applyThread(state: OpenThread, values: JsonArray) {
    if (open[state.id] !== state) return
    var batch = StoreBatch()
    val cursorKey = CursorKeys.thread(state.id)
    for (item in values) {
      when (item["kind"].str()) {
        "snapshot" -> {
          val projection = item["projection"]
          val visible = projection["visibleTurnItems"].arr()
          val rows = if (visible != null) {
            visible.mapIndexedNotNull { index, entry ->
              val position = entry["position"].long()?.toInt() ?: index
              RowMapping.item(state.id, entry["item"] ?: return@mapIndexedNotNull null, position)
            }
          } else {
            projection["turnItems"].arr().orEmpty().mapIndexedNotNull { i, it -> RowMapping.item(state.id, it, i) }
          }
          state.rows.clear()
          rows.forEach { state.rows[it.id] = it }
          state.nextPosition = (rows.maxOfOrNull { it.position } ?: -1) + 1
          batch.replaceItems[state.id] = rows
          batch.upsertItems.keys.removeAll { it.first == state.id }
          item["snapshotSequence"].long()?.let { batch.cursors[cursorKey] = it }
          listener.onTimelineReplaced(state.id, rows)
        }
        "event" -> {
          val event = item["event"]
          if (event["type"].str() == "turn-item.updated") {
            val payload = event["payload"] ?: continue
            val id = payload["id"].str() ?: continue
            val previous = state.rows[id]
            val row = RowMapping.item(state.id, payload, previous?.position ?: state.nextPosition++) ?: continue
            state.rows[id] = row
            batch.upsertItems[state.id to id] = row
            listener.onItem(row, null)
          }
          item["sequence"].long()?.let { batch.cursors[cursorKey] = it }
        }
        "text-delta" -> {
          val target = item["target"].str()
          val itemId = when (target) {
            "turn-item" -> item["id"].str()
            "message", "plan" -> item["mirrorItemId"].str()
            else -> null
          }
          item["sequence"].long()?.let { batch.cursors[cursorKey] = it }
          if (itemId == null) continue
          val previous = state.rows[itemId]
          val offset = item["offset"].long()?.toInt() ?: -1
          if (previous == null || previous.text.length != offset) {
            store.write(batch)
            resync(state, "delta for $itemId at $offset, have ${previous?.text?.length}")
            return
          }
          val chunk = item["chunk"].str().orEmpty()
          val done = item["done"].bool() == true
          val row = previous.copy(
            text = previous.text + chunk,
            streaming = if (done) false else previous.streaming,
            updatedAt = item["updatedAt"].str() ?: item["occurredAt"].str() ?: previous.updatedAt,
          )
          state.rows[itemId] = row
          batch.upsertItems[state.id to itemId] = row
          listener.onItem(row, chunk)
        }
        "synchronized" -> {
          if (!batch.isEmpty) store.write(batch)
          batch = StoreBatch()
          listener.onThreadSynchronized(state.id)
          continue
        }
        else -> Unit
      }
    }
    if (!batch.isEmpty) store.write(batch)
  }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
@Suppress("unused") private val emptyObject = JsonObject(emptyMap())
