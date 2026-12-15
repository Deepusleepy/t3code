package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.commands.CommandPayloads
import dev.deepu.fast.core.commands.DISPATCH_COMMAND
import dev.deepu.fast.core.commands.DISPATCH_KIND
import dev.deepu.fast.core.commands.Ids
import dev.deepu.fast.core.commands.OutboxEntry
import dev.deepu.fast.core.commands.OutboxState
import dev.deepu.fast.core.feed.FeedOutput
import dev.deepu.fast.core.isoInstant
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ComposerState
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.RunControl
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.model.ThreadScreenState
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.RpcStream
import dev.deepu.fast.core.net.StreamEvent
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.isNullOrAbsent
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.CachedThread
import dev.deepu.fast.core.store.FeedRowLedger
import dev.deepu.fast.core.store.ScreenCache
import dev.deepu.fast.core.store.StoredThreadCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val SUBSCRIBE_THREAD = "orchestration.subscribeThread"
const val GET_TURN_ITEM = "orchestration.getTurnItem"

private sealed interface StreamEnd {
  data object Lost : StreamEnd

  data object Resync : StreamEnd

  data class Ended(val result: ExitResult) : StreamEnd
}

/**
 * Keeps one thread's projection live while open or speculatively warming. Subscribes immediately
 * using the in-memory cursor index without eagerly reading cached records from SQLite, loads
 * stored records lazily only when a replay/delta needs them, coalesces buffered chunks, and keeps
 * speculative prefetch strictly side-effect-free until a real viewer attaches.
 */
class ThreadSync(
  val ref: ThreadRef,
  private val env: EnvironmentRuntime,
  initialCursor: StoredThreadCursor? = null,
  private var preopened: Pair<RpcSession, RpcStream>? = null,
) {
  private val _state = MutableStateFlow(ThreadScreenState.empty(ref))
  val state: StateFlow<ThreadScreenState> = _state.asStateFlow()

  private var projection: ThreadProjection? = null
  private var generation = 0
  private var sequence: Long? = initialCursor?.takeIf { it.canResume }?.sequence
  private var resumable = initialCursor?.canResume == true
  private var hasStoredBase = initialCursor?.canResume == true
  private var storedUpdatedAtMs: Long = initialCursor?.updatedAtMs ?: 0L
  private var replaceOnFlush = false
  private var output: FeedOutput? = null
  private val ledger = FeedRowLedger(ref)
  private var ledgerLoaded = false
  private val inputs = FeedInputBuilder()
  private var sync = SyncState.Cached
  private var history = HistoryState.Complete
  private var cachedRows: List<FeedRow> = emptyList()
  private var cachedScreen: ScreenCache? = null
  private var mismatches = 0
  private var textDeltas = true
  private var stopRequestedRun: String? = null
  private var stopFailedRun: String? = null
  private var streamSession: RpcSession? = null
  private var liveSession: RpcSession? = null
  private var syncedAtMs: Long? = null
  private var flushFailureReported = false
  private var job: Job? = null
  private var watchers: List<Job> = emptyList()
  private var historyJob: Job? = null
  private var confirmJob: Job? = null
  private var credentialUsable = true
  private var flushJob: Job? = null
  private var dirty = false
  private var outbox: List<OutboxEntry> = emptyList()
  private var visited = false
  private var lastActiveRun: String? = null

  /** Sessions currently showing this thread. Owned by the client, on the writer. */
  var viewers = 0

  /** Observed by tests and benchmarks: the number of stream values applied so far. */
  var appliedValues = 0L
    private set

  val isLive: Boolean
    get() = sync == SyncState.Live

  val isSyncing: Boolean
    get() = sync == SyncState.Connecting || sync == SyncState.CatchingUp

  companion object {
    const val FLUSH_MS = 500L
    const val INITIAL_FLUSH_MS = 120L
    const val PROJECTION_ERROR_LIMIT = 3
    private val executingStatuses = setOf("preparing", "starting", "running", "waiting")
    private val activeStatuses = executingStatuses + "queued"

    fun buildSubscribePayload(threadId: String, afterSequence: Long?, textDeltas: Boolean = true): JsonObject {
      val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
        "threadId" to JsonPrimitive(threadId),
        "requestCompletionMarker" to JsonPrimitive(true),
        "acceptBoundedSnapshot" to JsonPrimitive(true),
        "acceptPrunedOffWindowMessages" to JsonPrimitive(true),
        "acceptDeferredWork" to JsonPrimitive(true),
        "acceptDeferredTurns" to JsonPrimitive(true),
        "acceptCompactTurnItems" to JsonPrimitive(true),
        "acceptCompactIds" to JsonPrimitive(true),
        "acceptDedupedBodies" to JsonPrimitive(true),
        "acceptCompactItemBodies" to JsonPrimitive(true),
      )
      if (textDeltas) fields["acceptTextDeltas"] = JsonPrimitive(true)
      if (afterSequence != null) fields["afterSequence"] = JsonPrimitive(afterSequence)
      return JsonObject(fields)
    }
  }

  fun start(cached: CachedThread?) {
    if (cached != null && projection == null && cachedRows.isEmpty()) {
      cachedRows = cached.rows
      cachedScreen = cached.screen
      cached.screen?.let { history = it.history }
      _state.value = render(cached.screen)
    }
    if (job?.isActive == true) return
    job = env.scope.launch(env.db.writer) { run() }
    if (watchers.isNotEmpty()) return
    watchers =
      listOf(
        env.scope.launch(env.db.writer) {
          env.outbox.entries.collect { entries ->
            val next = entries.filter { it.threadId == ref.threadId }
            if (next == outbox) return@collect
            outbox = next
            reconcileOutbox()
            scheduleConfirmation()
            publish()
          }
        },
        env.scope.launch(env.db.writer) {
          env.link.status.collect { status ->
            val usable = status != ConnectionStatus.AuthExpired
            if (usable == credentialUsable) return@collect
            credentialUsable = usable
            publish()
          }
        },
      )
  }

  /** Called when a real UI viewer attaches; dispatches the deferred visit if already live. */
  fun onViewerAttached() {
    if (viewers > 0 && sync == SyncState.Live && !visited) {
      visited = true
      visit()
    }
  }

  /** Ends all work for this thread and persists what is pending. Runs to completion even if the caller is cancelled. */
  suspend fun stop() =
    withContext(env.db.writer + NonCancellable) {
      for (watcher in watchers) watcher.cancel()
      watchers = emptyList()
      historyJob?.cancel()
      historyJob = null
      confirmJob?.cancel()
      confirmJob = null
      job?.cancelAndJoin()
      job = null
      flush()
    }

  private suspend fun run() {
    if (sequence == null && !hasStoredBase && projection == null) {
      env.cursorFor(ref.threadId)?.let { cursor ->
        if (cursor.canResume) {
          sequence = cursor.sequence
          resumable = true
          hasStoredBase = true
          storedUpdatedAtMs = cursor.updatedAtMs
        }
      }
    }
    var attempt = 0
    var resyncs = 0
    var projectionErrors = 0
    while (true) {
      val hasBase = projection != null || hasStoredBase || cachedRows.isNotEmpty()
      val handed = preopened
      preopened = null
      val session: RpcSession
      val stream: RpcStream
      if (handed != null && handed.first.isOpen) {
        session = handed.first
        stream = handed.second
      } else {
        handed?.second?.cancel()
        setSync(if (!hasBase) SyncState.Connecting else if (sync == SyncState.Live) SyncState.CatchingUp else sync)
        session = env.link.awaitSession()
        stream =
          try {
            session.stream(SUBSCRIBE_THREAD, subscribePayload())
          } catch (lost: ConnectionLost) {
            delay(env.backoff.delayFor(attempt++))
            continue
          }
      }
      setSync(SyncState.CatchingUp)
      streamSession = session
      syncedAtMs = null
      val end =
        try {
          consume(stream)
        } catch (cancelled: CancellationException) {
          withContext(NonCancellable) { stream.cancel() }
          throw cancelled
        } finally {
          streamSession = null
          liveSession = null
        }
      when (end) {
        StreamEnd.Lost -> {
          setSync(if (projection == null && cachedRows.isEmpty()) SyncState.Offline else SyncState.Cached)
          attempt = 0
        }
        StreamEnd.Resync -> {
          stream.cancel()
          resumable = false
          hasStoredBase = false
          sequence = null
          env.clearThreadCursor(ref.threadId)
          if (projection != null) flush()
          else env.db.writeBlocking { env.threadStore.invalidateResumeBase(this, ref) }
          if (resyncs++ > 0) delay(env.backoff.delayFor(resyncs - 2))
        }
        is StreamEnd.Ended -> {
          when (classify(end.result)) {
            EndKind.Forbidden -> return fail()
            EndKind.ProjectionError -> if (++projectionErrors >= PROJECTION_ERROR_LIMIT) return fail()
            EndKind.Other -> Unit
          }
          if (isDeleted()) return
          delay(env.backoff.delayFor(attempt++))
        }
      }
      if (env.backoff.isHealthy(syncedAtMs, env.monotonicMs(), resynced = end == StreamEnd.Resync)) {
        attempt = 0
        resyncs = 0
        projectionErrors = 0
      }
    }
  }

  private enum class EndKind { Forbidden, ProjectionError, Other }

  private fun classify(result: ExitResult): EndKind {
    val failure = result as? ExitResult.Failure ?: return EndKind.Other
    val tags = failure.causes.mapNotNull { ((it as? FailureCause.Fail)?.error as? JsonObject)?.string("_tag") }
    return when {
      "EnvironmentAuthorizationError" in tags -> EndKind.Forbidden
      "OrchestrationV2GetThreadProjectionError" in tags -> EndKind.ProjectionError
      else -> EndKind.Other
    }
  }

  private fun fail() {
    setSync(SyncState.Failed)
    flush()
  }

  private fun isDeleted(): Boolean = projection?.thread?.isNullOrAbsent("deletedAt") == false

  private fun subscribePayload(): JsonObject {
    val base = sequence
    val current = projection
    val safeToResume =
      resumable &&
        base != null &&
        (hasStoredBase || (current != null && !current.hasActiveSubagent() && !current.hasPendingQuestionWithoutCard()))
    return buildSubscribePayload(ref.threadId.value, if (safeToResume) base else null, textDeltas)
  }

  private fun ensureProjectionLoaded(): Boolean {
    if (projection != null) return true
    val stored =
      try {
        env.db.readOnWriter { env.threadStore.loadProjection(this, ref) }
      } catch (malformed: Exception) {
        if (!isMalformed(malformed)) throw malformed
        null
      } ?: run {
        hasStoredBase = false
        return false
      }
    env.db.readOnWriter { ledger.load(this) }
    ledgerLoaded = true
    adopt(stored.projection)
    if (sequence == null) sequence = stored.sequence
    resumable = stored.sequence != null
    hasStoredBase = false
    storedUpdatedAtMs = Timestamps.parseMs(stored.projection.updatedAt) ?: storedUpdatedAtMs
    if (cachedRows.isNotEmpty() && output == null) {
      output = FeedOutput(cachedRows, cachedScreen?.pending ?: _state.value.pending)
    }
    return true
  }

  private fun adopt(next: ThreadProjection) {
    historyJob?.cancel()
    historyJob = null
    projection = next
    hasStoredBase = false
    generation++
    history = if (next.hasMoreHistory) HistoryState.HasOlder else HistoryState.Complete
  }

  private suspend fun consume(stream: RpcStream): StreamEnd {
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
      var flushImmediate = false
      var hadData = false
      var resync = false
      var terminal: StreamEnd? = null

      for (event in batch) {
        when (event) {
          is StreamEvent.Lost -> {
            terminal = StreamEnd.Lost
            break
          }
          is StreamEvent.Ended -> {
            terminal = StreamEnd.Ended(event.result)
            break
          }
          is StreamEvent.Values -> {
            for (value in event.values) {
              val outcome =
                try {
                  applyValue(value as? JsonObject ?: throw MalformedWire("stream value is not an object"))
                } catch (mismatch: DeltaMismatch) {
                  mismatches += 1
                  if (mismatches >= 2) textDeltas = false
                  ValueOutcome.Resync
                } catch (error: Exception) {
                  if (!isMalformed(error)) throw error
                  ValueOutcome.Resync
                }
              when (outcome) {
                ValueOutcome.Applied -> {
                  appliedValues++
                  hadData = true
                }
                ValueOutcome.Done -> {
                  appliedValues++
                  hadData = true
                  flushImmediate = true
                }
                ValueOutcome.Synchronized -> synchronizedNow = true
                ValueOutcome.Resync -> {
                  resync = true
                  break
                }
              }
            }
            if (resync) break
          }
        }
      }

      if (resync) {
        if (hadData) derive()
        return StreamEnd.Resync
      }

      if (synchronizedNow) {
        sync = SyncState.Live
        if (syncedAtMs == null) syncedAtMs = env.monotonicMs()
        liveSession = streamSession
        mismatches = 0
      }

      if (hadData) {
        derive()
        updateCursorIndex()
      } else if (synchronizedNow) {
        if (projection == null && cachedRows.isEmpty() && hasStoredBase) {
          if (ensureProjectionLoaded()) derive() else publish()
        } else {
          publish()
        }
      }

      if (synchronizedNow && viewers > 0 && !visited) {
        visited = true
        visit()
      }

      if (hadData) {
        if (flushImmediate) flush()
        else scheduleFlush(if (synchronizedNow || replaceOnFlush) INITIAL_FLUSH_MS else FLUSH_MS)
      }

      if (terminal != null) return terminal
    }
  }

  private fun updateCursorIndex() {
    val current = projection ?: return
    val seq = if (resumable) sequence else null
    val flags =
      (if (current.hasActiveSubagent()) 1 else 0) or
        (if (current.hasPendingQuestionWithoutCard()) 2 else 0)
    val updatedMs = Timestamps.parseMs(current.updatedAt) ?: env.wallClockMs()
    storedUpdatedAtMs = updatedMs
    env.recordThreadCursor(ref.threadId, StoredThreadCursor(seq, flags, updatedMs))
  }

  private enum class ValueOutcome { Applied, Done, Synchronized, Resync }

  private fun applyValue(value: JsonObject): ValueOutcome {
    when (value.requireString("kind")) {
      "snapshot" -> {
        val next = ThreadReducer.snapshot(value)
        val snapshotSequence = value.long("snapshotSequence") ?: throw MalformedWire("snapshot without sequence")
        adopt(next)
        sequence = snapshotSequence
        resumable = true
        replaceOnFlush = true
        return ValueOutcome.Applied
      }
      "event" -> {
        if (projection == null && hasStoredBase) ensureProjectionLoaded()
        val current = projection ?: return ValueOutcome.Resync
        val seq = value.long("sequence") ?: throw MalformedWire("event without sequence")
        if (isDuplicate(seq)) return ValueOutcome.Applied
        ThreadReducer.apply(current, value.obj("event") ?: throw MalformedWire("event without body"))
        sequence = seq
        if (!current.thread.isNullOrAbsent("deletedAt")) return ValueOutcome.Done
        return ValueOutcome.Applied
      }
      "text-delta" -> {
        if (projection == null && hasStoredBase) ensureProjectionLoaded()
        val current = projection ?: return ValueOutcome.Resync
        val seq = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isDuplicate(seq)) return ValueOutcome.Applied
        ThreadReducer.applyTextDelta(current, value)
        sequence = seq
        return if (value.bool("done") == true) ValueOutcome.Done else ValueOutcome.Applied
      }
      "synchronized" -> return ValueOutcome.Synchronized
      else -> return ValueOutcome.Resync
    }
  }

  private fun isDuplicate(seq: Long): Boolean {
    val applied = sequence ?: return false
    return seq <= applied
  }

  private fun derive() {
    val current = projection ?: return
    output = env.deriver.derive(inputs.build(current), output)
    dirty = true
    reconcileOutbox()
    noticeRunEnd(current)
    publish()
  }

  private fun reconcileOutbox() {
    val current = projection ?: return
    if (outbox.none { it.kind == DISPATCH_KIND }) return
    val rendered = HashSet<String>()
    for (row in output?.rows.orEmpty()) if (row is UserMessageRow) rendered.add(row.messageId.value)
    env.outbox.reconcile(ref.threadId, { id -> current.messages[id] != null || isUserItemPresent(current, id) }, { id -> id in rendered })
  }

  private fun scheduleConfirmation() {
    val waiting = outbox.mapNotNull { if (it.kind == DISPATCH_KIND && it.state in awaitingConfirmation) it.firstSentAtMs else null }.minOrNull()
    confirmJob?.cancel()
    confirmJob = null
    if (waiting == null) return
    val dueIn = waiting + dev.deepu.fast.core.commands.Outbox.CONFIRMATION_MS - env.wallClockMs()
    confirmJob =
      env.scope.launch(env.db.writer) {
        delay(dueIn.coerceAtLeast(0) + 1)
        reconcileOutbox()
      }
  }

  private val awaitingConfirmation = setOf(OutboxState.Sending, OutboxState.Uncertain)

  private fun isUserItemPresent(current: ThreadProjection, messageId: String): Boolean =
    current.visible.any { it.item.string("messageId") == messageId && it.item.string("type") == "user_message" }

  private fun noticeRunEnd(current: ThreadProjection) {
    val active = activeRun(current)?.string("id")
    val ended = lastActiveRun != null && active == null
    lastActiveRun = active
    if (ended && visited && viewers > 0) visit()
  }

  /** Marks the thread seen up to now. Not durable: a visit that misses the connection is simply skipped. */
  private fun visit() {
    if (viewers <= 0) return
    val current = projection
    val updatedMs = current?.let { Timestamps.parseMs(it.updatedAt) } ?: storedUpdatedAtMs
    val watermark = maxOf(env.wallClockMs(), updatedMs)
    val payload = CommandPayloads.visit(Ids.uuid(), ref.threadId, isoInstant(watermark))
    env.scope.launch {
      try {
        env.callLive(DISPATCH_COMMAND, payload)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
      }
    }
  }

  private fun setSync(next: SyncState) {
    if (sync == next) return
    sync = next
    publish()
  }

  private fun setHistory(next: HistoryState) {
    history = next
    publish()
  }

  private fun publish() {
    val next = render(null)
    if (_state.value != next) _state.value = next
  }

  private fun render(screen: ScreenCache?): ThreadScreenState {
    val current = projection
    val derived = output
    val rows = derived?.rows ?: cachedRows
    val pendingCards = derived?.pending ?: screen?.pending ?: cachedScreen?.pending ?: _state.value.pending
    val header = if (current != null) header(current) else screen?.header ?: cachedScreen?.header ?: _state.value.header
    val optimistic = optimisticRows(rows)
    return ThreadScreenState(
      ref = ref,
      header = header,
      rows = if (optimistic.isEmpty()) rows else rows + optimistic,
      history = history,
      sync = sync,
      composer = composer(current, screen ?: cachedScreen),
      pending = markInFlight(pendingCards),
    )
  }

  private fun optimisticRows(rows: List<FeedRow>): List<FeedRow> {
    if (outbox.none { it.kind == DISPATCH_KIND }) return emptyList()
    val shown = HashSet<String>()
    for (row in rows) if (row is UserMessageRow) shown.add(row.messageId.value)
    return outbox
      .filter { it.kind == DISPATCH_KIND && it.messageId != null && it.messageId !in shown }
      .map {
        UserMessageRow(
          key = "pending:${it.messageId}",
          foldKey = null,
          revision = it.state.ordinal.toLong(),
          messageId = MessageId(it.messageId!!),
          text = it.text.orEmpty(),
          attachments = emptyList(),
          sentAtEpochMs = it.createdAtMs,
          delivery = delivery(it.state),
        )
      }
  }

  private fun delivery(state: OutboxState): Delivery =
    when (state) {
      OutboxState.Queued -> if (sync == SyncState.Live) Delivery.Pending else Delivery.Queued
      OutboxState.Sending, OutboxState.Uncertain -> Delivery.Pending
      OutboxState.Accepted, OutboxState.Delivered -> Delivery.Sent
      OutboxState.Failed, OutboxState.Rejected -> Delivery.Failed
    }

  private fun markInFlight(cards: List<PendingCard>): List<PendingCard> {
    val inFlight = outbox.filter { it.state != OutboxState.Failed && it.state != OutboxState.Rejected }.mapNotNullTo(HashSet()) { it.requestId }
    if (inFlight.isEmpty()) return cards
    return cards.map { card ->
      if (card.requestId.value !in inFlight) card
      else when (card) {
        is ApprovalCard -> card.copy(inFlight = true)
        is QuestionCard -> card.copy(inFlight = true)
      }
    }
  }

  private fun header(current: ThreadProjection): ThreadHeader {
    val thread = current.thread
    val subtitle = env.shell.projectTitle(thread.string("projectId"))
    val status = env.shell.rowStatus(ref.threadId.value) ?: if (activeRun(current) != null) RowStatus.Working else RowStatus.Idle
    return ThreadHeader(title = thread.string("title").orEmpty(), subtitle = subtitle, status = status)
  }

  private fun activeRun(current: ThreadProjection): JsonObject? = current.runs.values.lastOrNull { it.string("status") in activeStatuses }

  private fun executingRun(current: ThreadProjection): JsonObject? = current.runs.values.lastOrNull { it.string("status") in executingStatuses }

  private fun composer(current: ThreadProjection?, screen: ScreenCache?): ComposerState {
    val usable = credentialUsable && sync != SyncState.Failed
    if (current == null) return ComposerState(RunControl.Idle, screen?.modelLabel, canSend = usable)
    val run = executingRun(current)
    val runId = run?.requireString("id")
    val control =
      when {
        run == null || runId == null -> RunControl.Idle
        stopRequestedRun == runId || run.bool("stopRequested") == true -> RunControl.Stopping(RunId(runId))
        else -> RunControl.Running(RunId(runId), Timestamps.parseMs(run.string("startedAt")))
      }
    return ComposerState(
      control,
      current.thread.obj("modelSelection")?.string("model"),
      canSend = usable && !isDeleted(),
      stopFailed = runId != null && stopFailedRun == runId,
    )
  }

  /**
   * Interrupts [target], the run the composer showed when the user tapped Stop, on the session
   * that synchronized this thread. A tap for a run that is no longer executing is stale and sends
   * nothing. Never queued or replayed.
   */
  fun requestStop(target: RunId) {
    if (projection == null && hasStoredBase) ensureProjectionLoaded()
    val current = projection ?: return
    val runId = executingRun(current)?.string("id")
    if (runId != target.value) return
    val session = liveSession?.takeIf { it.isOpen }
    if (session == null || sync != SyncState.Live) {
      stopFailedRun = runId
      publish()
      return
    }
    val payload = CommandPayloads.interruptRun(Ids.uuid(), ref.threadId, target)
    stopRequestedRun = runId
    stopFailedRun = null
    publish()
    env.scope.launch(env.db.writer) {
      val failed =
        try {
          session.call(DISPATCH_COMMAND, payload)
          false
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          true
        }
      if (failed && stopRequestedRun == runId) {
        stopRequestedRun = null
        stopFailedRun = runId
        publish()
      }
    }
  }

  suspend fun flushNow() = withContext(env.db.writer) { flush() }

  private fun scheduleFlush(delayMs: Long = FLUSH_MS) {
    if (flushJob?.isActive == true) return
    flushJob = env.scope.launch(env.db.writer) {
      delay(delayMs)
      flush()
    }
  }

  private fun flush() {
    flushJob?.cancel()
    flushJob = null
    val current = projection ?: return
    if (!dirty && !replaceOnFlush) return
    val rows = output?.rows ?: return
    val screen = ScreenCache(header(current), output?.pending.orEmpty(), history, current.thread.obj("modelSelection")?.string("model"))
    val replace = replaceOnFlush
    val nowMs = env.wallClockMs()
    val saved =
      try {
        env.db.writeBlocking {
          if (!ledgerLoaded) ledger.load(this)
          env.threadStore.saveProjection(this, ref, current, if (resumable) sequence else null, replace, screen, accessedAtMs = nowMs)
          val savedLedger = ledger.save(this, rows)
          if (replace) env.threadStore.evictOldThreads(this, ref.environmentId.value, MAX_DISK_THREADS, env.threads.keys)
          savedLedger
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        if (!flushFailureReported) {
          flushFailureReported = true
          env.reportError("Saving thread ${ref.threadId.value} failed; it stays in memory and saving retries", error)
        }
        return
      }
    flushFailureReported = false
    ledger.commit(saved)
    current.clearChanges()
    ledgerLoaded = true
    replaceOnFlush = false
    dirty = false
    updateCursorIndex()
  }

  /** Fetches and merges one older page, at most one at a time. Live processing continues meanwhile. */
  fun loadOlder() {
    if (historyJob?.isActive == true) return
    if (projection == null && hasStoredBase) ensureProjectionLoaded()
    val current = projection ?: return
    val cursor = current.historyCursor ?: return
    val startedIn = generation
    setHistory(HistoryState.LoadingOlder)
    historyJob =
      env.scope.launch(env.db.writer) {
        val page =
          try {
            withContext(Dispatchers.IO) { env.fetchHistory(ref.threadId.value, cursor) }
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            if (generation == startedIn) setHistory(HistoryState.OlderFailed)
            return@launch
          }
        if (generation != startedIn || projection !== current || current.historyCursor != cursor) return@launch
        try {
          HistoryMerge.apply(current, page)
        } catch (error: Exception) {
          if (!isMalformed(error)) throw error
          setHistory(HistoryState.OlderFailed)
          return@launch
        }
        history = if (current.hasMoreHistory) HistoryState.HasOlder else HistoryState.Complete
        derive()
        scheduleFlush(INITIAL_FLUSH_MS)
      }
  }

  /** Expands one deferred-work anchor in place via `history?view=work`. */
  fun expandDeferredWork(anchorItemId: String, cursor: String) {
    if (projection == null && hasStoredBase) ensureProjectionLoaded()
    val current = projection ?: return
    val startedIn = generation
    env.scope.launch(env.db.writer) {
      val page =
        try {
          withContext(Dispatchers.IO) { env.fetchHistory(ref.threadId.value, cursor, view = "work") }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          return@launch
        }
      if (generation != startedIn || projection !== current) return@launch
      val added =
        try {
          HistoryMerge.applyWork(current, anchorItemId, page)
        } catch (error: Exception) {
          if (!isMalformed(error)) throw error
          0
        }
      if (added > 0 || current.visibleDirty) {
        derive()
        scheduleFlush(INITIAL_FLUSH_MS)
      }
    }
  }

  /** Fetches the full uncompacted turn item from the server when a preview-only item is expanded. */
  fun hydrateItem(itemId: String) {
    if (projection == null && hasStoredBase) ensureProjectionLoaded()
    val current = projection ?: return
    val startedIn = generation
    env.scope.launch(env.db.writer) {
      val payload =
        JsonObject(
          mapOf(
            "threadId" to JsonPrimitive(ref.threadId.value),
            "itemId" to JsonPrimitive(itemId),
          )
        )
      val response =
        try {
          env.callLive(GET_TURN_ITEM, payload) as? JsonObject ?: return@launch
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          return@launch
        }
      if (generation != startedIn || projection !== current) return@launch
      val item = response.obj("item") ?: return@launch
      val id = item.string("id") ?: return@launch
      current.turnItems.put(id, item)
      val idx = current.visibleIndexOf(id)
      if (idx >= 0) {
        current.visible[idx] = current.visible[idx].withItem(item)
        current.visibleDirty = true
      }
      derive()
      scheduleFlush(INITIAL_FLUSH_MS)
    }
  }

  internal fun encodeForTest(): String = WireJson.encodeToString(ThreadScreenState.serializer(), _state.value)
}

private const val MAX_DISK_THREADS = 60

/** Wire data the reducers could not read: always a resync or a skipped page, never a crash. */
internal fun isMalformed(error: Throwable): Boolean =
  error is MalformedWire || error is IllegalArgumentException || error is ClassCastException || error is IllegalStateException || error is IndexOutOfBoundsException
