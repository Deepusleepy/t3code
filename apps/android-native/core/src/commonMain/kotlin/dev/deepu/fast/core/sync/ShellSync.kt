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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val SUBSCRIBE_SHELL = "orchestration.subscribeShell"
const val GET_OLDER_SETTLED = "orchestration.getOlderSettledThreads"

/**
 * Keeps one environment's thread list live: resumes from the committed shell sequence without
 * eagerly parsing cached shell JSON, hydrates raw shell records lazily only if a delta needs them,
 * drains buffered chunks in one pass, and persists changes off the critical paint path.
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
  private val onThreadRemoved: (String) -> Unit = {},
  private val onShellLive: () -> Unit = {},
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
  private var job: Job? = null
  private var flushJob: Job? = null
  private var olderSettledJob: Job? = null
  private var sequenceLoaded = false
  private var projectsLoaded = false
  private var threadsLoaded = false
  private var sequenceDirty = false
  private var syncedAtMs: Long? = null
  private var flushFailureReported = false

  val sequence: Long?
    get() = state.sequence

  fun projectTitle(projectId: String?): String? {
    if (projectId == null) return null
    state.projects[projectId]?.string("title")?.let { return it }
    for (row in rowCache.values) {
      if (row.projectId.value == projectId && row.projectTitle.isNotEmpty()) return row.projectTitle
    }
    return null
  }

  fun rowStatus(threadId: String): RowStatus? = rowCache[threadId]?.status

  /** Seeds cached list rows and stored sequence from startup's single read, avoiding double-decoding. */
  fun seed(rows: List<ThreadListRow>, storedSequence: Long? = null) {
    if (!sequenceLoaded && storedSequence != null) {
      state.sequence = storedSequence
      sequenceLoaded = true
    }
    if (rowCache.isEmpty() && rows.isNotEmpty()) {
      for (row in rows) {
        val id = row.ref.threadId.value
        rowCache[id] = row
        persistedRowIds.add(id)
      }
      _rows.value = rows
    } else if (_rows.value.isEmpty()) {
      _rows.value = rows
    }
  }

  fun start() {
    if (job?.isActive == true) return
    job = scope.launch(db.writer) { run() }
  }

  fun stop() {
    job?.cancel()
    job = null
  }

  /** Re-derives rows whose clock-dependent states (snooze wake) could have changed. */
  fun refreshTime() {
    scope.launch(db.writer) {
      val now = nowMs()
      val needsTimeRefresh = rowCache.values.any { it.snoozedUntilEpochMs != null && it.snoozedUntilEpochMs <= now }
      if (!needsTimeRefresh) return@launch
      ensureAllRawLoaded()
      allRowsDirty = true
      deriveRows()
    }
  }

  private fun ensureSequenceLoaded() {
    if (sequenceLoaded) return
    sequenceLoaded = true
    db.readOnWriter {
      state.sequence = queryOne("SELECT sequence FROM shell_state WHERE env = ?", environmentId.value) { it.getLong(0) }
    }
  }

  private fun ensureProjectsLoaded() {
    if (projectsLoaded) return
    projectsLoaded = true
    db.readOnWriter {
      query("SELECT id, json FROM shell_projects WHERE env = ?", environmentId.value) {
        val id = it.getText(0)
        if (id !in state.projects) state.projects[id] = WireJson.parseToJsonElement(it.getText(1)) as JsonObject
      }
    }
  }

  private fun ensureThreadLoaded(id: String) {
    if (threadsLoaded || id in state.threads || id in state.archived) return
    db.readOnWriter {
      queryOne("SELECT location, json FROM shell_threads WHERE env = ? AND id = ?", environmentId.value, id) {
        val loc = it.getText(0)
        val obj = WireJson.parseToJsonElement(it.getText(1)) as JsonObject
        if (loc == "archive") state.archived[id] = obj else state.threads[id] = obj
      }
    }
  }

  private fun ensureAllRawLoaded() {
    ensureSequenceLoaded()
    ensureProjectsLoaded()
    if (threadsLoaded) return
    threadsLoaded = true
    db.readOnWriter {
      query("SELECT id, location, json FROM shell_threads WHERE env = ?", environmentId.value) {
        val id = it.getText(0)
        if (id !in state.threads && id !in state.archived) {
          val target = if (it.getText(1) == "archive") state.archived else state.threads
          target[id] = WireJson.parseToJsonElement(it.getText(2)) as JsonObject
        }
      }
      if (persistedRowIds.isEmpty()) {
        query("SELECT thread FROM list_rows WHERE env = ?", environmentId.value) { persistedRowIds.add(it.getText(0)) }
      }
    }
  }

  private suspend fun run() {
    ensureSequenceLoaded()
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
          sequenceDirty = true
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
      val first = stream.next()
      val batch = ArrayList<StreamEvent>(4)
      batch.add(first)
      if (first is StreamEvent.Values) {
        while (true) {
          val buffered = stream.tryNext() ?: break
          batch.add(buffered)
          if (buffered !is StreamEvent.Values) break
        }
      }

      var synchronizedNow = false
      var terminal: ShellEnd? = null
      var restart = false
      val seqBefore = state.sequence

      for (event in batch) {
        when (event) {
          is StreamEvent.Lost -> {
            terminal = ShellEnd.Lost
            break
          }
          is StreamEvent.Ended -> {
            terminal = ShellEnd.Ended(event.result)
            break
          }
          is StreamEvent.Values -> {
            for (rawValue in event.values) {
              val value = rawValue as? JsonObject
              if (value == null) {
                restart = true
                break
              }
              val kind = value.string("kind")
              when (kind) {
                "snapshot" -> {
                  if (value.containsKey("resolvedRepositoryIdentityRoots")) ensureProjectsLoaded()
                }
                "thread.updated" -> ensureProjectsLoaded()
                "thread.patched" -> {
                  ensureProjectsLoaded()
                  value.string("threadId")?.let(::ensureThreadLoaded)
                }
                "project.updated", "project.removed" -> ensureAllRawLoaded()
                "thread.removed" -> {
                  value.string("threadId")?.let { removedId ->
                    if (value.string("location") != "archive") onThreadRemoved(removedId)
                  }
                }
              }
              val outcome =
                try {
                  ShellReducer.apply(state, value)
                } catch (error: Exception) {
                  if (!isMalformed(error)) throw error
                  ShellOutcome.SnapshotRequired
                }
              when (outcome) {
                ShellOutcome.Applied, ShellOutcome.Ignored -> Unit
                is ShellOutcome.Synchronized -> {
                  val through = outcome.throughSequence
                  val current = state.sequence
                  if (withoutSnapshot && through != null && (current == null || through > current)) {
                    state.sequence = through
                  }
                  synchronizedNow = true
                }
                ShellOutcome.SnapshotRequired -> {
                  restart = true
                  break
                }
              }
              if (state.replaced) {
                withoutSnapshot = false
                projectsLoaded = true
                threadsLoaded = true
              }
            }
            if (restart) break
          }
        }
      }

      if (state.sequence != seqBefore) sequenceDirty = true
      val hadChanges = state.replaced || state.dirtyThreads.isNotEmpty() || state.dirtyProjects.isNotEmpty()
      if (hadChanges) {
        collectDirty()
        deriveRows()
      }
      if (restart) return ShellEnd.Restart
      if (synchronizedNow) {
        if (syncedAtMs == null) syncedAtMs = monotonicMs()
        if (_sync.value != SyncState.Live) _sync.value = SyncState.Live
        onShellLive()
      }
      if (hasPendingWrites()) {
        scheduleFlush(if (synchronizedNow) INITIAL_FLUSH_MS else ThreadSync.FLUSH_MS)
      }
      if (terminal != null) return terminal
    }
  }

  private val pendingThreadWrites = HashSet<String>()
  private val pendingProjectWrites = HashSet<String>()
  private var pendingReplace = false

  private fun hasPendingWrites(): Boolean =
    pendingReplace || pendingThreadWrites.isNotEmpty() || pendingProjectWrites.isNotEmpty() || rowsToWrite.isNotEmpty() || sequenceDirty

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
        ensureProjectsLoaded()
        val threads = (expanded["threads"] as? JsonArray).orEmpty()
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
          scheduleFlush(ThreadSync.FLUSH_MS)
        } else {
          _omittedOlderSettled.value = state.remainingOlderSettledCount
        }
      }
  }

  suspend fun flushNow() = withContext(db.writer) { if (hasPendingWrites()) flush() }

  private fun scheduleFlush(delayMs: Long) {
    if (flushJob?.isActive == true) return
    flushJob = scope.launch(db.writer) {
      delay(delayMs)
      flush()
    }
  }

  private fun flush() {
    flushJob?.cancel()
    flushJob = null
    if (!hasPendingWrites()) return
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
        if (sequenceDirty || pendingReplace) {
          val sequence = state.sequence
          if (sequence == null) execute("DELETE FROM shell_state WHERE env = ?", env)
          else execute("INSERT OR REPLACE INTO shell_state(env, sequence) VALUES (?, ?)", env, sequence)
        }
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
    sequenceDirty = false
    pendingThreadWrites.clear()
    pendingProjectWrites.clear()
    rowsToWrite.clear()
  }

  internal fun threadJson(threadId: String): JsonObject? = state.threads[threadId] ?: state.archived[threadId]

  internal fun threadIds(): Set<String> = state.threads.keys

  private companion object {
    const val INITIAL_FLUSH_MS = 120L
  }
}
