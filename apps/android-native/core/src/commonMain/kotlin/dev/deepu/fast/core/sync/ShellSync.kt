package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.RpcStream
import dev.deepu.fast.core.net.StreamEvent
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.Database
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val SUBSCRIBE_SHELL = "orchestration.subscribeShell"
const val GET_OLDER_SETTLED = "orchestration.getOlderSettledThreads"

/**
 * Keeps one environment's thread list live: resumes from the committed shell sequence, applies
 * deltas on the writer, re-derives only the rows a batch touched, and persists the shell rows,
 * derived list rows and cursor in one transaction.
 */
class ShellSync(
  private val environmentId: EnvironmentId,
  private val environmentLabel: () -> String?,
  private val supports: (String) -> Boolean = { false },
  private val db: Database,
  private val scope: CoroutineScope,
  private val link: EnvironmentLink,
  private val backoff: Backoff,
  private val nowMs: () -> Long,
  private val monotonicMs: () -> Long,
  private val reportError: (String, Throwable) -> Unit = { _, _ -> },
) {
  private val state = ShellState()
  private val rowCache = HashMap<String, ThreadListRow>()
  private val rowsDirty = HashSet<String>()
  private var allRowsDirty = false
  private val rowsToWrite = HashSet<String>()
  private val persistedRowIds = HashSet<String>()
  private val _rows = MutableStateFlow<List<ThreadListRow>>(emptyList())
  val rows: StateFlow<List<ThreadListRow>> = _rows.asStateFlow()
  private val _sync = MutableStateFlow(SyncState.Cached)
  val sync: StateFlow<SyncState> = _sync.asStateFlow()
  private val _omittedOlderSettled = MutableStateFlow(0)
  val omittedOlderSettled: StateFlow<Int> = _omittedOlderSettled.asStateFlow()
  private var olderSettledJob: Job? = null
  private var job: Job? = null
  private var flushJob: Job? = null
  private var loaded = false
  private var syncedAtMs: Long? = null
  private var flushFailureReported = false

  val sequence: Long?
    get() = state.sequence

  fun projectTitle(projectId: String?): String? = projectId?.let { state.projects[it]?.string("title") }

  fun rowStatus(threadId: String): RowStatus? = rowCache[threadId]?.status

  /** Cached rows read at cold start, before the writer has loaded the full shell. */
  fun seed(rows: List<ThreadListRow>) {
    if (_rows.value.isEmpty()) _rows.value = rows
  }

  fun start() {
    if (job?.isActive == true) return
    job = scope.launch(db.writer) { run() }
  }

  fun stop() {
    job?.cancel()
    job = null
  }

  /** Re-derives every row, for foreground and clock changes (snooze wake, relative states). */
  fun refreshTime() {
    scope.launch(db.writer) {
      allRowsDirty = true
      deriveRows()
    }
  }

  private fun load() {
    if (loaded) return
    loaded = true
    db.readOnWriter {
      state.sequence = queryOne("SELECT sequence FROM shell_state WHERE env = ?", environmentId.value) { it.getLong(0) }
      query("SELECT id, json FROM shell_projects WHERE env = ?", environmentId.value) {
        state.projects[it.getText(0)] = WireJson.parseToJsonElement(it.getText(1)) as JsonObject
      }
      query("SELECT id, location, json FROM shell_threads WHERE env = ?", environmentId.value) {
        val target = if (it.getText(1) == "archive") state.archived else state.threads
        target[it.getText(0)] = WireJson.parseToJsonElement(it.getText(2)) as JsonObject
      }
      val rowSerializer = ThreadListRow.serializer()
      query("SELECT thread, row FROM list_rows WHERE env = ?", environmentId.value) {
        val id = it.getText(0)
        persistedRowIds.add(id)
        val row =
          try {
            WireJson.decodeFromString(rowSerializer, it.getText(1))
          } catch (unreadable: IllegalArgumentException) {
            null
          }
        if (row != null) rowCache[id] = row else rowsToWrite.add(id)
      }
    }
    allRowsDirty = true
    deriveRows()
  }

  private suspend fun run() {
    load()
    var attempt = 0
    var restarts = 0
    while (true) {
      val session = link.awaitSession()
      _sync.value = if (state.sequence == null) SyncState.Connecting else SyncState.CatchingUp
      val resumeFrom = state.sequence
      val payload =
        JsonObject(
          buildMap {
            put("requestCompletionMarker", JsonPrimitive(true))
            put("acceptShellDeltas", JsonPrimitive(true))
            put("compactShell", JsonPrimitive(true))
            put("compactIds", JsonPrimitive(true))
            if (supports("shellThreadFamilies")) put("omitIdleSubagents", JsonPrimitive(true))
            if (supports("shellOlderSettled")) put("omitOlderSettled", JsonPrimitive(true))
            if (resumeFrom != null) put("afterSequence", JsonPrimitive(resumeFrom))
          }
        )
      val stream =
        try {
          session.stream(SUBSCRIBE_SHELL, payload)
        } catch (lost: ConnectionLost) {
          delay(backoff.delayFor(attempt++))
          continue
        }
      syncedAtMs = null
      val end =
        try {
          consume(stream, resumedFromRetained = resumeFrom != null)
        } catch (cancelled: CancellationException) {
          withContext(NonCancellable) { stream.cancel() }
          throw cancelled
        }
      when (end) {
        ShellEnd.Lost -> {
          _sync.value = SyncState.Cached
          attempt = 0
        }
        ShellEnd.Restart -> {
          stream.cancel()
          state.sequence = null
          flush()
          if (restarts++ > 0) delay(backoff.delayFor(restarts - 2))
        }
        is ShellEnd.Ended -> {
          if (isForbidden(end.result)) {
            _sync.value = SyncState.Failed
            return
          }
          delay(backoff.delayFor(attempt++))
        }
      }
      if (backoff.isHealthy(syncedAtMs, monotonicMs(), resynced = end == ShellEnd.Restart)) {
        attempt = 0
        restarts = 0
      }
    }
  }

  private fun isForbidden(result: ExitResult): Boolean =
    (result as? ExitResult.Failure)?.causes.orEmpty().any { ((it as? FailureCause.Fail)?.error as? JsonObject)?.string("_tag") == "EnvironmentAuthorizationError" }

  private sealed interface ShellEnd {
    data object Lost : ShellEnd

    data object Restart : ShellEnd

    data class Ended(val result: ExitResult) : ShellEnd
  }

  private suspend fun consume(stream: RpcStream, resumedFromRetained: Boolean): ShellEnd {
    var withoutSnapshot = resumedFromRetained
    while (true) {
      when (val event = stream.next()) {
        is StreamEvent.Lost -> return ShellEnd.Lost
        is StreamEvent.Ended -> return ShellEnd.Ended(event.result)
        is StreamEvent.Values -> {
          var synchronizedNow = false
          for (value in event.values) {
            val outcome =
              try {
                ShellReducer.apply(state, value as? JsonObject ?: throw MalformedWire("shell value"))
              } catch (error: Exception) {
                if (!isMalformed(error)) throw error
                ShellOutcome.SnapshotRequired
              }
            when (outcome) {
              ShellOutcome.Applied, ShellOutcome.Ignored -> Unit
              is ShellOutcome.Synchronized -> {
                val through = outcome.throughSequence
                val current = state.sequence
                if (withoutSnapshot && through != null && (current == null || through > current)) state.sequence = through
                synchronizedNow = true
              }
              ShellOutcome.SnapshotRequired -> {
                collectDirty()
                deriveRows()
                return ShellEnd.Restart
              }
            }
            if (state.replaced) withoutSnapshot = false
          }
          collectDirty()
          deriveRows()
          if (synchronizedNow) {
            if (syncedAtMs == null) syncedAtMs = monotonicMs()
            _sync.value = SyncState.Live
            flush()
          } else scheduleFlush()
        }
      }
    }
  }

  private val pendingThreadWrites = HashSet<String>()
  private val pendingProjectWrites = HashSet<String>()
  private var pendingReplace = false

  private fun collectDirty() {
    if (state.replaced) {
      pendingReplace = true
      allRowsDirty = true
    }
    pendingThreadWrites.addAll(state.dirtyThreads)
    pendingProjectWrites.addAll(state.dirtyProjects)
    rowsDirty.addAll(state.dirtyThreads)
    if (state.dirtyProjects.isNotEmpty()) {
      for ((id, thread) in state.threads) if (thread.string("projectId") in state.dirtyProjects) rowsDirty.add(id)
    }
    state.clearChanges()
  }

  private fun deriveRows() {
    val now = nowMs()
    val label = environmentLabel()
    val ids = if (allRowsDirty) state.threads.keys.toList() + rowCache.keys.filter { it !in state.threads } else rowsDirty.toList()
    allRowsDirty = false
    rowsDirty.clear()
    var changed = false
    for (id in ids) {
      val thread = state.threads[id]
      if (thread == null || !ThreadListDeriver.isListed(thread)) {
        if (rowCache.remove(id) != null) changed = true
        if (id in persistedRowIds) rowsToWrite.add(id)
        continue
      }
      val row = ThreadListDeriver.row(environmentId, label, thread, state.projects[thread.string("projectId")], now)
      if (rowCache.put(id, row) != row) {
        changed = true
        rowsToWrite.add(id)
      }
    }
    if (changed || _rows.value.size != rowCache.size || _rows.value.isEmpty() != rowCache.isEmpty()) {
      _rows.value = rowCache.values.sortedWith(compareBy({ it.section.ordinal }, { it.sortKey }))
    }
    _omittedOlderSettled.value = state.remainingOlderSettledCount
  }

  /** Fetches the next page of server-omitted older settled threads and merges them into the list. */
  fun loadOlderSettled(limit: Int = 25) {
    if (olderSettledJob?.isActive == true) return
    olderSettledJob =
      scope.launch(db.writer) {
        if (state.remainingOlderSettledCount <= 0) return@launch
        val session = link.session.value?.takeIf { it.isOpen } ?: return@launch
        val payload =
          JsonObject(
            mapOf(
              "offset" to JsonPrimitive(state.olderSettledLoadedCount),
              "limit" to JsonPrimitive(limit),
              "compactShell" to JsonPrimitive(true),
              "compactIds" to JsonPrimitive(true),
            )
          )
        val raw =
          try {
            session.call(GET_OLDER_SETTLED, payload) as? JsonObject ?: return@launch
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            return@launch
          }
        val expanded =
          try {
            WireCompaction.expandShellStreamItem(raw)
          } catch (_: Exception) {
            return@launch
          }
        val threads = (expanded["threads"] as? kotlinx.serialization.json.JsonArray).orEmpty()
        var added = 0
        for (el in threads) {
          val thread = el as? JsonObject ?: continue
          val id = thread.string("id") ?: continue
          if (id !in state.threads) {
            state.threads[id] = thread
            state.dirtyThreads.add(id)
            added++
          }
        }
        state.olderSettledLoadedCount += threads.size
        if (expanded["hasMore"] == JsonPrimitive(false)) {
          state.olderSettledTotalCount = state.olderSettledLoadedCount
        }
        if (added > 0) {
          collectDirty()
          deriveRows()
          scheduleFlush()
        } else {
          _omittedOlderSettled.value = state.remainingOlderSettledCount
        }
      }
  }

  suspend fun flushNow() = withContext(db.writer) { if (loaded) flush() }

  private fun scheduleFlush() {
    if (flushJob?.isActive == true) return
    flushJob = scope.launch(db.writer) {
      delay(ThreadSync.FLUSH_MS)
      flush()
    }
  }

  private fun flush() {
    flushJob?.cancel()
    flushJob = null
    val env = environmentId.value
    val rowSerializer = ThreadListRow.serializer()
    val written = HashSet<String>()
    val deleted = HashSet<String>()
    try {
      db.writeBlocking {
        if (pendingReplace) {
          execute("DELETE FROM shell_projects WHERE env = ?", env)
          execute("DELETE FROM shell_threads WHERE env = ?", env)
          for ((id, project) in state.projects) execute("INSERT INTO shell_projects(env, id, json) VALUES (?, ?, ?)", env, id, project.toString())
          for ((id, thread) in state.threads) execute("INSERT INTO shell_threads(env, id, location, json) VALUES (?, ?, 'active', ?)", env, id, thread.toString())
          for ((id, thread) in state.archived) execute("INSERT INTO shell_threads(env, id, location, json) VALUES (?, ?, 'archive', ?)", env, id, thread.toString())
        } else {
          for (id in pendingProjectWrites) {
            val project = state.projects[id]
            if (project == null) execute("DELETE FROM shell_projects WHERE env = ? AND id = ?", env, id)
            else execute("INSERT OR REPLACE INTO shell_projects(env, id, json) VALUES (?, ?, ?)", env, id, project.toString())
          }
          for (id in pendingThreadWrites) {
            val active = state.threads[id]
            val archived = state.archived[id]
            when {
              active != null -> execute("INSERT OR REPLACE INTO shell_threads(env, id, location, json) VALUES (?, ?, 'active', ?)", env, id, active.toString())
              archived != null -> execute("INSERT OR REPLACE INTO shell_threads(env, id, location, json) VALUES (?, ?, 'archive', ?)", env, id, archived.toString())
              else -> execute("DELETE FROM shell_threads WHERE env = ? AND id = ?", env, id)
            }
          }
        }
        for (id in rowsToWrite) {
          val row = rowCache[id]
          if (row == null) {
            if (id in persistedRowIds) {
              execute("DELETE FROM list_rows WHERE env = ? AND thread = ?", env, id)
              deleted.add(id)
            }
          } else {
            execute("INSERT OR REPLACE INTO list_rows(env, thread, row) VALUES (?, ?, ?)", env, id, WireJson.encodeToString(rowSerializer, row))
            written.add(id)
          }
        }
        val sequence = state.sequence
        if (sequence == null) execute("DELETE FROM shell_state WHERE env = ?", env)
        else execute("INSERT OR REPLACE INTO shell_state(env, sequence) VALUES (?, ?)", env, sequence)
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      if (!flushFailureReported) {
        flushFailureReported = true
        reportError("Saving the thread list failed; it stays in memory and saving retries", error)
      }
      return
    }
    flushFailureReported = false
    persistedRowIds.removeAll(deleted)
    persistedRowIds.addAll(written)
    pendingReplace = false
    pendingThreadWrites.clear()
    pendingProjectWrites.clear()
    rowsToWrite.clear()
  }

  internal fun threadJson(threadId: String): JsonObject? = state.threads[threadId] ?: state.archived[threadId]

  internal fun threadIds(): Set<String> = state.threads.keys
}
