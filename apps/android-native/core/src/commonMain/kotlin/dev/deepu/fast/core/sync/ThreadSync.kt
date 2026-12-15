package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.commands.OutboxEntry
import dev.deepu.fast.core.commands.OutboxState
import dev.deepu.fast.core.feed.FeedOutput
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
import dev.deepu.fast.core.net.MalformedWire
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
import kotlinx.coroutines.CancellationException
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

const val SUBSCRIBE_THREAD = "orchestration.subscribeThread"

private enum class StreamEnd { Lost, Ended, Resync }

/**
 * Keeps one thread's projection live while it is open. Everything here runs on the environment's
 * writer, in order: apply a chunk, derive feed rows, publish, and persist at most every
 * [ThreadSync.FLUSH_MS] with the cursor in the same transaction as the records it covers.
 */
class ThreadSync(val ref: ThreadRef, private val env: EnvironmentRuntime) {
  private val _state = MutableStateFlow(ThreadScreenState.empty(ref))
  val state: StateFlow<ThreadScreenState> = _state.asStateFlow()

  private var projection: ThreadProjection? = null
  private var sequence: Long? = null
  private var resumable = false
  private var replaceOnFlush = false
  private var output: FeedOutput? = null
  private val ledger = FeedRowLedger(ref)
  private var ledgerLoaded = false
  private val inputs = FeedInputBuilder()
  private var sync = SyncState.Cached
  private var history = HistoryState.Complete
  private var cachedRows: List<FeedRow> = emptyList()
  private var mismatches = 0
  private var textDeltas = true
  private var stopRequestedRun: String? = null
  private var job: Job? = null
  private var watchers: List<Job> = emptyList()
  private var credentialUsable = true
  private var flushJob: Job? = null
  private var dirty = false
  private var outbox: List<OutboxEntry> = emptyList()

  /** Observed by tests and benchmarks: the number of stream values applied so far. */
  var appliedValues = 0L
    private set

  companion object {
    const val FLUSH_MS = 500L
  }

  fun start(cached: CachedThread?) {
    if (cached != null) {
      cachedRows = cached.rows
      cached.screen?.let { history = it.history }
      _state.value = render(cached.screen)
    }
    if (job != null) return
    job = env.scope.launch(env.db.writer) { run() }
    watchers =
      listOf(
        env.scope.launch(env.db.writer) {
          env.outbox.entries.collect { entries ->
            outbox = entries.filter { it.threadId == ref.threadId }
            publish()
          }
        },
        env.scope.launch(env.db.writer) {
          env.link.status.collect { status ->
            credentialUsable = status != ConnectionStatus.AuthExpired
            publish()
          }
        },
      )
  }

  suspend fun stop() {
    for (watcher in watchers) watcher.cancel()
    watchers = emptyList()
    job?.cancel()
    job?.join()
    job = null
    withContext(env.db.writer + NonCancellable) { flush() }
  }

  private suspend fun run() {
    loadFromStore()
    var attempt = 0
    while (true) {
      setSync(if (projection == null) SyncState.Connecting else if (sync == SyncState.Live) SyncState.CatchingUp else sync)
      val session = env.link.awaitSession()
      val payload = subscribePayload()
      val stream =
        try {
          session.stream(SUBSCRIBE_THREAD, payload)
        } catch (lost: ConnectionLost) {
          continue
        }
      setSync(SyncState.CatchingUp)
      val end =
        try {
          consume(stream)
        } catch (cancelled: CancellationException) {
          withContext(NonCancellable) { stream.cancel() }
          throw cancelled
        }
      when (end) {
        StreamEnd.Lost -> setSync(if (projection == null) SyncState.Offline else SyncState.Cached)
        StreamEnd.Resync -> {
          stream.cancel()
          resumable = false
          flush()
        }
        StreamEnd.Ended -> {
          delay(env.backoff.delayFor(attempt++))
          continue
        }
      }
      attempt = 0
    }
  }

  private fun subscribePayload(): JsonObject {
    val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
      "threadId" to JsonPrimitive(ref.threadId.value),
      "requestCompletionMarker" to JsonPrimitive(true),
      "acceptBoundedSnapshot" to JsonPrimitive(true),
      "acceptPrunedOffWindowMessages" to JsonPrimitive(true),
    )
    if (textDeltas) fields["acceptTextDeltas"] = JsonPrimitive(true)
    val base = sequence
    if (resumable && projection != null && base != null) fields["afterSequence"] = JsonPrimitive(base)
    return JsonObject(fields)
  }

  private fun loadFromStore() {
    if (projection != null) return
    val stored = env.db.readOnWriter { env.threadStore.loadProjection(this, ref) } ?: return
    env.db.readOnWriter { ledger.load(this) }
    ledgerLoaded = true
    projection = stored.projection
    sequence = stored.sequence
    resumable = stored.sequence != null
    history = if (stored.projection.hasMoreHistory) HistoryState.HasOlder else HistoryState.Complete
    output = FeedOutput(cachedRows, _state.value.pending)
    derive()
  }

  private suspend fun consume(stream: RpcStream): StreamEnd {
    while (true) {
      when (val event = stream.next()) {
        is StreamEvent.Lost -> return StreamEnd.Lost
        is StreamEvent.Ended -> return StreamEnd.Ended
        is StreamEvent.Values -> {
          var synchronizedNow = false
          var flushNow = false
          for (value in event.values) {
            val outcome =
              try {
                applyValue(value as? JsonObject ?: throw MalformedWire("stream value is not an object"))
              } catch (malformed: MalformedWire) {
                ValueOutcome.Resync
              } catch (mismatch: DeltaMismatch) {
                mismatches += 1
                if (mismatches >= 2) textDeltas = false
                ValueOutcome.Resync
              }
            when (outcome) {
              ValueOutcome.Applied -> appliedValues++
              ValueOutcome.Done -> {
                appliedValues++
                flushNow = true
              }
              ValueOutcome.Synchronized -> synchronizedNow = true
              ValueOutcome.Resync -> {
                derive()
                return StreamEnd.Resync
              }
            }
          }
          if (synchronizedNow) {
            sync = SyncState.Live
            mismatches = 0
          }
          derive()
          if (synchronizedNow || flushNow || replaceOnFlush) flush() else scheduleFlush()
        }
      }
    }
  }

  private enum class ValueOutcome { Applied, Done, Synchronized, Resync }

  private fun applyValue(value: JsonObject): ValueOutcome {
    when (value.requireString("kind")) {
      "snapshot" -> {
        val next = ThreadReducer.snapshot(value)
        projection = next
        sequence = value.long("snapshotSequence") ?: throw MalformedWire("snapshot without sequence")
        resumable = true
        replaceOnFlush = true
        history = if (next.hasMoreHistory) HistoryState.HasOlder else HistoryState.Complete
        return ValueOutcome.Applied
      }
      "event" -> {
        val current = projection ?: return ValueOutcome.Resync
        val seq = value.long("sequence") ?: throw MalformedWire("event without sequence")
        if (isDuplicate(seq)) return ValueOutcome.Applied
        ThreadReducer.apply(current, value.obj("event") ?: throw MalformedWire("event without body"))
        sequence = seq
        if (!current.thread.isNullOrAbsent("deletedAt")) return ValueOutcome.Done
        return ValueOutcome.Applied
      }
      "text-delta" -> {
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
    val previous = output
    output = env.deriver.derive(inputs.build(current), previous)
    dirty = true
    publish()
    if (outbox.any { it.kind == "message.dispatch" }) {
      env.scope.launch(env.db.writer) { env.outbox.reconcile(ref.threadId) { id -> current.messages[id] != null || isUserItemPresent(current, id) } }
    }
  }

  private fun isUserItemPresent(current: ThreadProjection, messageId: String): Boolean =
    current.visible.any { it.item.string("messageId") == messageId && it.item.string("type") == "user_message" }

  private fun setSync(next: SyncState) {
    if (sync == next) return
    sync = next
    publish()
  }

  fun setHistory(next: HistoryState) {
    history = next
    publish()
  }

  private fun publish() {
    _state.value = render(null)
  }

  private fun render(screen: ScreenCache?): ThreadScreenState {
    val current = projection
    val derived = output
    val rows = derived?.rows ?: cachedRows
    val pendingCards = derived?.pending ?: screen?.pending ?: _state.value.pending
    val header = if (current != null) header(current) else screen?.header ?: _state.value.header
    val optimistic = optimisticRows(rows)
    return ThreadScreenState(
      ref = ref,
      header = header,
      rows = if (optimistic.isEmpty()) rows else rows + optimistic,
      history = history,
      sync = sync,
      composer = composer(current, screen),
      pending = markInFlight(pendingCards),
    )
  }

  private fun optimisticRows(rows: List<FeedRow>): List<FeedRow> {
    if (outbox.isEmpty()) return emptyList()
    val shown = HashSet<String>()
    for (row in rows) if (row is UserMessageRow) shown.add(row.messageId.value)
    return outbox
      .filter { it.kind == "message.dispatch" && it.messageId != null && it.messageId !in shown && projection?.messages?.get(it.messageId) == null }
      .map {
        UserMessageRow(
          key = "pending:${it.messageId}",
          foldKey = null,
          revision = it.state.ordinal.toLong(),
          messageId = MessageId(it.messageId!!),
          text = it.text.orEmpty(),
          attachments = emptyList(),
          sentAtEpochMs = it.createdAtMs,
          delivery = if (it.state == OutboxState.Failed) Delivery.Failed else Delivery.Pending,
        )
      }
  }

  private fun markInFlight(cards: List<PendingCard>): List<PendingCard> {
    val inFlight = outbox.filter { it.state != OutboxState.Failed }.mapNotNullTo(HashSet()) { it.requestId }
    if (inFlight.isEmpty()) return cards
    return cards.map { card ->
      if (card.requestId.value !in inFlight) card
      else when (card) {
        is ApprovalCard -> card.copy(inFlight = true)
        is QuestionCard -> card.copy(inFlight = true)
        else -> card
      }
    }
  }

  private fun header(current: ThreadProjection): ThreadHeader {
    val thread = current.thread
    val subtitle = env.shell.projectTitle(thread.string("projectId"))
    val status = env.shell.rowStatus(ref.threadId.value) ?: if (activeRun(current) != null) RowStatus.Working else RowStatus.Idle
    return ThreadHeader(title = thread.string("title").orEmpty(), subtitle = subtitle, status = status)
  }

  private fun activeRun(current: ThreadProjection): JsonObject? =
    current.runs.values.lastOrNull { it.string("status") in setOf("preparing", "queued", "starting", "running", "waiting") }

  private fun composer(current: ThreadProjection?, screen: ScreenCache?): ComposerState {
    if (current == null) return ComposerState(RunControl.Idle, screen?.modelLabel, canSend = credentialUsable)
    val run = activeRun(current)
    val control =
      when {
        run == null -> RunControl.Idle
        stopRequestedRun == run.requireString("id") || run.bool("stopRequested") == true -> RunControl.Stopping(RunId(run.requireString("id")))
        else -> RunControl.Running(RunId(run.requireString("id")), Timestamps.parseMs(run.string("startedAt")))
      }
    val deleted = !current.thread.isNullOrAbsent("deletedAt")
    return ComposerState(control, current.thread.obj("modelSelection")?.string("model"), canSend = !deleted && credentialUsable)
  }

  fun markStopRequested(runId: String?) {
    stopRequestedRun = runId
    publish()
  }

  fun activeRunId(): String? = projection?.let { activeRun(it)?.requireString("id") }

  suspend fun flushNow() = withContext(env.db.writer) { flush() }

  private fun scheduleFlush() {
    if (flushJob?.isActive == true) return
    flushJob = env.scope.launch(env.db.writer) {
      delay(FLUSH_MS)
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
    env.db.writeBlocking {
      if (!ledgerLoaded) ledger.load(this)
      env.threadStore.saveProjection(this, ref, current, if (resumable) sequence else null, replace, screen)
      ledger.save(this, rows)
    }
    ledgerLoaded = true
    replaceOnFlush = false
    dirty = false
  }

  /** Fetches and merges one older page. Live processing continues while the request is out. */
  suspend fun loadOlder() {
    val current = withContext(env.db.writer) { projection } ?: return
    val cursor = withContext(env.db.writer) { current.historyCursor } ?: return
    withContext(env.db.writer) { setHistory(HistoryState.LoadingOlder) }
    val page =
      try {
        env.fetchHistory(ref.threadId.value, cursor)
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        withContext(env.db.writer) { setHistory(HistoryState.OlderFailed) }
        return
      }
    withContext(env.db.writer) {
      if (projection !== current || current.historyCursor != cursor) return@withContext
      HistoryMerge.apply(current, page)
      history = if (current.hasMoreHistory) HistoryState.HasOlder else HistoryState.Complete
      derive()
      flush()
    }
  }

  internal fun encodeForTest(): String = WireJson.encodeToString(ThreadScreenState.serializer(), _state.value)
}
