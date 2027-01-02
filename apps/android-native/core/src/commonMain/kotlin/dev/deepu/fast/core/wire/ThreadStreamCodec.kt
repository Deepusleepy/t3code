package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.Checkpoint
import dev.deepu.fast.core.domain.DedupedBodies
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.EventMeta
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.Plan
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.ThreadActivity
import dev.deepu.fast.core.domain.ThreadDeps
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadMeta
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility

internal object ThreadItemKeys : KeyTable("thread stream value") {
  val kind = required("kind")
  val sequence = key("sequence")
  val eventLogId = key("eventLogId")
  val snapshotSequence = key("snapshotSequence")
  val projection = key("projection")
  val historyCursor = key("historyCursor")
  val hasMoreHistory = key("hasMoreHistory")
  val latestLocalTurnOrdinal = key("latestLocalTurnOrdinal")
  val historyGapCursor = key("historyGapCursor")
  val turnItemsOmitLocalVisible = key("turnItemsOmitLocalVisible")
  val ids = key("ids")
  val event = key("event")
  val target = key("target")
  val id = key("id")
  val mirrorItemId = key("mirrorItemId")
  val offset = key("offset")
  val chunk = key("chunk")
  val occurredAt = key("occurredAt")
  val updatedAt = key("updatedAt")
  val mirrorUpdatedAt = key("mirrorUpdatedAt")
  val done = key("done")

  init {
    skip("snapshotHash")
  }
}

internal object ThreadItemKinds : KeyTable() {
  val snapshot = key("snapshot")
  val event = key("event")
  val textDelta = key("text-delta")
  val synchronized = key("synchronized")
}

internal object ProjectionKeys : KeyTable("projection") {
  val thread = required("thread")
  val updatedAt = time("updatedAt")
  val runs = required("runs")
  val attempts = required("attempts")
  val subagents = required("subagents")
  val runtimeRequests = required("runtimeRequests")
  val messages = required("messages")
  val plans = required("plans")
  val turnItems = required("turnItems")
  val checkpoints = required("checkpoints")
  val visibleTurnItems = required("visibleTurnItems")

  init {
    skip(
      "checkpointScopes", "contextHandoffs", "contextTransfers", "nodes", "providerSessions", "providerThreads", "providerTurns",
    )
  }
}

internal object RowKeys : KeyTable("row") {
  val visibility = required("visibility")
  val sourceThreadId = required("sourceThreadId")
  val sourceItemId = required("sourceItemId")
  val item = required("item")

  init {
    skip("position")
  }
}

internal object EventKeys : KeyTable("event") {
  val type = required("type")
  val threadId = required("threadId")
  val occurredAt = required("occurredAt")
  val cleanup = key("cleanup")
  val payload = required("payload")

  init {
    skip("driver", "id", "nodeId", "providerInstanceId", "rawEventId", "runId")
  }
}

internal object TouchKeys : KeyTable("touch") {
  val threadId = key("threadId")
}

internal object VisitKeys : KeyTable("visit") {
  val lastVisitedAt = key("lastVisitedAt")

  init {
    skip("opens")
  }
}

internal object HistoryPageKeys : KeyTable("history") {
  val items = required("items")
  val nextCursor = required("nextCursor")
  val hasMoreHistory = required("hasMoreHistory")
  val messages = key("messages")
  val subagents = key("subagents")
  val ids = key("ids")

  init {
    skip("deferredTurn", "detached", "hasEarlierUserMessage", "snapshotSequence")
  }
}

internal enum class EventRule {
  ThreadOccurred,
  Deleted,
  ThreadOwnUpdatedAt,
  ThreadSilent,
  Visit,
  Run,
  Attempt,
  ProviderThread,
  Subagent,
  Request,
  Message,
  Plan,
  Checkpoint,
  Item,
  Touch,
  Ignore,
}

internal object EventTypes : KeyTable() {
  private val rules = ArrayList<EventRule>()

  private fun rule(rule: EventRule, vararg types: String) {
    for (type in types) {
      key(type)
      rules.add(rule)
    }
  }

  fun ruleOf(type: Int): EventRule = rules[type]

  init {
    rule(
      EventRule.ThreadOccurred,
      "thread.created", "thread.archived", "thread.unarchived", "thread.settled", "thread.unsettled",
      "thread.snoozed", "thread.unsnoozed", "thread.auto-settle-set", "thread.pinned", "thread.unpinned", "thread.pin-reordered",
      "thread.metadata-updated", "thread.runtime-mode-updated", "thread.interaction-mode-updated",
      "thread.model-selection-updated", "thread.provider-switched", "thread.guest-share-updated",
    )
    rule(EventRule.Deleted, "thread.deleted")
    rule(EventRule.ThreadOwnUpdatedAt, "thread.active-reordered", "thread.pull-request-synced", "thread.issue-synced")
    rule(EventRule.ThreadSilent, "thread.visited", "thread.tags-updated", "thread.tool-overrides-updated", "thread.marked-unread")
    rule(EventRule.Visit, "thread.visit-recorded")
    rule(EventRule.Run, "run.created", "run.updated")
    rule(EventRule.Attempt, "run-attempt.created", "run-attempt.updated")
    rule(EventRule.ProviderThread, "provider-thread.updated")
    rule(EventRule.Subagent, "subagent.updated")
    rule(EventRule.Request, "runtime-request.updated")
    rule(EventRule.Message, "message.updated")
    rule(EventRule.Plan, "plan.updated")
    rule(EventRule.Checkpoint, "checkpoint.captured")
    rule(EventRule.Item, "turn-item.updated")
    rule(
      EventRule.Touch,
      "run.background-work-cancelled", "run.output-submitted", "provider-turn.updated", "checkpoint.rollback-requested", "node.updated",
      "checkpoint-scope.created", "context-handoff.updated", "context-transfer.created", "context-transfer.updated",
    )
    rule(
      EventRule.Ignore,
      "thread.pull-request-link-updated", "provider-session.attached", "provider-session.updated", "provider-session.detached",
    )
  }
}

internal val visibilities =
  Tokens(Visibility.Unknown, "local" to Visibility.Local, "inherited" to Visibility.Inherited, "synthetic" to Visibility.Synthetic)

internal val deltaTargets = Tokens<DeltaTarget?>(null, "message" to DeltaTarget.Message, "turn-item" to DeltaTarget.TurnItem, "plan" to DeltaTarget.Plan)

internal const val ABSENT = -1

internal object KindKey : KeyTable("stream value") {
  init {
    key("kind")
  }
}

private object EventTypeKey : KeyTable("event") {
  init {
    key("type")
  }
}

private object IdsKey : KeyTable("history") {
  init {
    key("ids")
  }
}

/**
 * Decodes one `subscribeThread` stream, one value at a time, straight into typed records. One codec
 * serves one subscription; it is not safe to share between threads.
 */
class ThreadStreamCodec(private val threadId: ThreadId) {
  private val reader = JsonReader()
  private val pool = StringPool(1024)
  private val plain = Records(RecordReader(reader, pool, null))

  private class Records(val records: RecordReader) {
    val items = TurnItemReader(records)
  }

  /** Decodes the stream value in `text[start, end)`. Throws [WireFault] when a known record is malformed. */
  fun decode(text: String, start: Int = 0, end: Int = text.length): ThreadStreamValue {
    val r = reader
    r.reset(text, start, end)
    try {
      val value = value()
      r.expectEnd()
      return value
    } finally {
      r.release()
    }
  }

  /**
   * Decodes each element of the chunk `values` array in `text[start, end)` and hands it to [emit] in
   * order. Values before a malformed one are emitted before the [WireFault] is thrown.
   */
  fun decodeValues(text: String, start: Int, end: Int, emit: (ThreadStreamValue) -> Unit) {
    val r = reader
    r.reset(text, start, end)
    try {
      r.beginArray()
      while (r.nextElement()) emit(value())
      r.expectEnd()
    } finally {
      r.release()
    }
  }

  /** Decodes a standalone `OrchestrationV2ThreadProjection` (such as from `orchestration.launchThread`). */
  fun decodeProjection(text: String, start: Int = 0, end: Int = text.length, sequence: Seq = Seq.None): ThreadState {
    val r = reader
    r.reset(text, start, end)
    try {
      return projection(envelope(null, StringPool(256, grow = true)), sequence, olderCursor = null, watermark = ThreadState.NO_WATERMARK, omitsLocalVisible = false)
    } finally {
      r.release()
    }
  }

  private fun value(): ThreadStreamValue {
    val r = reader
    var kind = ABSENT
    r.prescan(KindKey) {
      kind = r.readToken(ThreadItemKinds)
      true
    }
    return when (kind) {
      ThreadItemKinds.textDelta -> textDelta()
      ThreadItemKinds.event -> eventEnvelope()
      ThreadItemKinds.synchronized -> synchronized()
      ThreadItemKinds.snapshot -> snapshot()
      ABSENT -> throw WireFault("stream value without kind")
      else -> throw WireFault("unknown thread stream kind")
    }
  }

  private fun synchronized(): ThreadStreamValue.Synchronized {
    val r = reader
    r.beginObject()
    var log: String? = null
    while (true) {
      when (r.nextKey(ThreadItemKeys)) {
        JsonReader.END -> break
        ThreadItemKeys.eventLogId -> log = r.readStringOrNull()
        else -> r.skipValue()
      }
    }
    return ThreadStreamValue.Synchronized(log)
  }

  private fun envelope(ids: Array<String?>?, snapshotPool: StringPool? = null): Records =
    if (ids != null || snapshotPool != null) Records(RecordReader(reader, snapshotPool ?: pool, ids)) else plain

  private fun snapshot(): ThreadStreamValue.Snapshot {
    val r = reader
    var sequence = Seq.None
    var historyCursor: String? = null
    var hasMoreHistory = false
    var watermark = ThreadState.NO_WATERMARK
    var log: String? = null
    var gapCursor: String? = null
    var omitsLocalVisible = false
    var ids: Array<String?>? = null
    var projectionStart = -1
    r.beginObject()
    while (true) {
      when (r.nextKey(ThreadItemKeys)) {
        JsonReader.END -> break
        ThreadItemKeys.eventLogId -> log = r.readStringOrNull()
        ThreadItemKeys.snapshotSequence -> sequence = Seq(r.readCount())
        ThreadItemKeys.historyCursor -> historyCursor = r.readStringOrNull()
        ThreadItemKeys.hasMoreHistory -> hasMoreHistory = r.readBoolean()
        ThreadItemKeys.latestLocalTurnOrdinal -> watermark = if (r.readNull()) ThreadState.NO_WATERMARK else r.readCount()
        ThreadItemKeys.historyGapCursor -> gapCursor = r.readStringOrNull()
        ThreadItemKeys.turnItemsOmitLocalVisible -> omitsLocalVisible = r.readBoolean()
        ThreadItemKeys.ids -> if (r.isArray()) ids = RecordReader.idTable(r) else r.skipValue()
        ThreadItemKeys.projection -> {
          r.peek()
          projectionStart = r.pos
          r.skipValue()
        }
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("stream value without snapshotSequence")
    if (hasMoreHistory && historyCursor == null) throw WireFault("snapshot has more history but no cursor")
    if (projectionStart < 0) throw WireFault("stream value without projection")
    val objectEnd = r.pos
    val records = envelope(ids, StringPool(1024, grow = true))
    r.pos = projectionStart
    val state = projection(records, sequence, historyCursor, watermark, omitsLocalVisible)
    r.pos = objectEnd
    return ThreadStreamValue.Snapshot(state, gapCursor, log)
  }

  private class PendingRestore(val id: String, val read: ItemRead)

  private fun projection(envelope: Records, sequence: Seq, olderCursor: String?, watermark: Long, omitsLocalVisible: Boolean): ThreadState {
    val r = reader
    val records = envelope.records
    val items = envelope.items
    lateinit var meta: ThreadMeta
    var activityAt = Timestamp.None
    val runs = RecordMap.Builder<Run>()
    val attempts = RecordMap.Builder<Attempt>()
    val subagents = RecordMap.Builder<Subagent>()
    val requests = RecordMap.Builder<RuntimeRequest>()
    val messages = RecordMap.Builder<Message>()
    val plans = RecordMap.Builder<Plan>()
    val checkpoints = RecordMap.Builder<Checkpoint>()
    val local = RecordMap.Builder<TurnItem>()
    val inherited = RecordMap.Builder<TurnItem>()
    val unlisted = ArrayList<TurnItem>()
    val refs = ArrayList<ItemRef>()
    val restores = ArrayList<PendingRestore>()
    var messagesSeen = false
    var itemsBeforeMessages = false
    r.readMembers(ProjectionKeys) { key ->
      when (key) {
        ProjectionKeys.thread -> meta = records.threadMeta()
        ProjectionKeys.updatedAt -> activityAt = r.readTimestamp()
        ProjectionKeys.runs -> each { records.run().let { runs.put(it.id.value, it) } }
        ProjectionKeys.attempts -> each { records.attempt().let { attempts.put(it.id, it) } }
        ProjectionKeys.subagents -> each { records.subagent().let { subagents.put(it.id, it) } }
        ProjectionKeys.runtimeRequests -> each { records.request().let { requests.put(it.id.value, it) } }
        ProjectionKeys.messages -> {
          messagesSeen = true
          each { records.message().let { messages.put(it.id.value, it) } }
        }
        ProjectionKeys.plans -> each { records.plan().let { plans.put(it.id, it) } }
        ProjectionKeys.checkpoints -> each { records.checkpoint().let { checkpoints.put(it.id, it) } }
        ProjectionKeys.turnItems -> {
          if (!messagesSeen) itemsBeforeMessages = true
          each {
            val read = items.read() ?: return@each
            val id = read.item.header.id.value
            val item = if (read.omission.isNone) shareMessageText(read.item, messages) else read.item
            if (!read.omission.isNone) restores.add(PendingRestore(id, read))
            if (omitsLocalVisible) unlisted.add(item) else local.put(id, item)
          }
        }
        ProjectionKeys.visibleTurnItems -> {
          if (!messagesSeen) itemsBeforeMessages = true
          each { row(envelope, local, inherited, messages, refs, restores, omitsLocalVisible) }
        }
      }
    }
    for (item in unlisted) local.put(item.header.id.value, shareMessageText(item, messages))
    restoreTexts(restores, local, inherited, messages, { checkpoints[it] }, { subagents[it] }, shareExisting = itemsBeforeMessages)
    return ThreadState(
      meta = meta,
      activityAt = activityAt,
      runs = runs.build(),
      messages = messages.build(),
      requests = requests.build(),
      items = local.build(),
      deps = ThreadDeps(attempts.build(), subagents.build(), plans.build(), checkpoints.build(), inherited.build()),
      timeline = Timeline(olderCursor, LoadState.Idle, if (refs.isEmpty()) emptyList() else listOf(Page(null, refs)), null),
      watermark = watermark,
      cursor = sequence,
      detailsRevision = sequence,
    )
  }

  private fun restoreTexts(
    restores: List<PendingRestore>,
    local: RecordMap.Builder<TurnItem>,
    inherited: RecordMap.Builder<TurnItem>,
    messages: RecordMap.Builder<Message>,
    checkpoint: (String) -> Checkpoint?,
    subagent: (String) -> Subagent?,
    shareExisting: Boolean = true,
  ) {
    for (restore in restores) {
      val item = restore.read.item
      val restored =
        DedupedBodies.restore(item, restore.read.omission, { messages[it]?.text }, checkpoint, subagent)
          ?: throw WireFault("item ${restore.id} omits a text that did not come with it", OptIn.DedupedBodies)
      val shared = shareMessageText(restored, messages)
      local.replaceValue(restore.id, item, shared)
      inherited.replaceValue(restore.id, item, shared)
    }
    if (!shareExisting || messages.size == 0) return
    local.forEachMutable { _, item -> shareMessageText(item, messages) }
    inherited.forEachMutable { _, item -> shareMessageText(item, messages) }
  }

  private fun shareMessageText(item: TurnItem, messages: RecordMap.Builder<Message>): TurnItem =
    when (item) {
      is TurnItem.UserMessage -> {
        val msg = messages[item.messageId.value]
        val raw = msg?.rawString()
        if (raw != null && raw !== item.text && raw == item.text) item.copy(text = raw) else item
      }
      is TurnItem.AssistantMessage -> {
        val msg = messages[item.messageId.value]
        if (msg != null && msg.holdsTextChunks && msg.text !== item.text && msg.textMatchesChunks(item.text)) item.copy(text = msg.text) else item
      }
      else -> item
    }

  private inline fun each(element: () -> Unit) {
    reader.beginArray()
    while (reader.nextElement()) element()
  }

  private fun row(
    envelope: Records,
    local: RecordMap.Builder<TurnItem>,
    inherited: RecordMap.Builder<TurnItem>,
    messages: RecordMap.Builder<Message>,
    refs: MutableList<ItemRef>,
    restores: MutableList<PendingRestore>,
    adoptOwnRows: Boolean,
  ) {
    val r = reader
    var visibility = Visibility.Unknown
    var source = ""
    var itemId = ""
    var read: ItemRead? = null
    var held: TurnItem? = null
    r.readMembers(RowKeys) { key ->
      when (key) {
        RowKeys.visibility -> visibility = visibilities.readFrom(r)
        RowKeys.sourceThreadId -> source = envelope.records.id()
        RowKeys.sourceItemId -> itemId = envelope.records.id()
        RowKeys.item -> {
          val known = if (visibility == Visibility.Local && source == threadId.value) local[itemId] else null
          if (known != null) {
            held = known
            r.skipValue()
          } else read = envelope.items.read()
        }
      }
    }
    val own = source == threadId.value
    val item: TurnItem
    val kept = held
    if (kept != null) {
      item = kept
    } else {
      val fresh = read ?: return
      item = if (fresh.omission.isNone) shareMessageText(fresh.item, messages) else fresh.item
      if (visibility == Visibility.Local && own) {
        local.put(itemId, item)
      } else {
        inherited.put(itemId, item)
        if (adoptOwnRows && (own || visibility == Visibility.Local) && itemId !in local) local.put(itemId, item)
      }
      if (!fresh.omission.isNone) restores.add(PendingRestore(itemId, fresh))
    }
    refs.add(ItemRef(ThreadId(source), ItemId(itemId), visibility, item.header.ordinal))
  }

  private fun eventEnvelope(): ThreadStreamValue {
    val r = reader
    var sequence = Seq.None
    var event: EventRead? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ThreadItemKeys)) {
        JsonReader.END -> break
        ThreadItemKeys.sequence -> sequence = Seq(r.readCount())
        ThreadItemKeys.event -> event = event()
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("stream value without sequence")
    return when (event) {
      null -> throw WireFault("stream value without event")
      is EventRead.Known -> ThreadStreamValue.Event(sequence, event.event)
      is EventRead.SequenceOnly -> ThreadStreamValue.UnknownEvent(sequence, event.type)
    }
  }

  private sealed interface EventRead {
    class Known(val event: ThreadEvent) : EventRead

    class SequenceOnly(val type: String) : EventRead
  }

  private data object HeadlessItem

  private data object IgnoredPayload

  private class ProviderThreadPayload(val id: String, val appThreadId: ThreadId?, val placeholder: Boolean)

  private fun readEventPayload(rule: EventRule, records: RecordReader): Any =
    when (rule) {
      EventRule.ThreadOccurred, EventRule.ThreadOwnUpdatedAt, EventRule.ThreadSilent, EventRule.Deleted -> records.threadMeta()
      EventRule.Visit -> visit()
      EventRule.Run -> records.run()
      EventRule.Attempt -> records.attempt()
      EventRule.ProviderThread -> readProviderThreadPayload(records)
      EventRule.Subagent -> records.subagent()
      EventRule.Request -> records.request()
      EventRule.Message -> records.message()
      EventRule.Plan -> records.plan()
      EventRule.Checkpoint -> records.checkpoint()
      EventRule.Item -> plain.items.read() ?: HeadlessItem
      EventRule.Touch -> IgnoredPayload.also { reader.readMembers(TouchKeys) { key -> if (key == TouchKeys.threadId) records.ownerOfLastRecord = records.id() } }
      EventRule.Ignore -> IgnoredPayload.also { reader.skipValue() }
    }

  private fun readProviderThreadPayload(records: RecordReader): ProviderThreadPayload {
    val r = reader
    var id = ""
    var appThreadId: String? = null
    var notLoaded = false
    var bound = false
    r.readMembers(ProviderThreadKeys) { key ->
      when (key) {
        ProviderThreadKeys.id -> id = records.id()
        ProviderThreadKeys.appThreadId -> appThreadId = records.idOrNull()
        ProviderThreadKeys.status -> notLoaded = WireTokens.notLoaded.readFrom(r)
        ProviderThreadKeys.firstRunOrdinal, ProviderThreadKeys.nativeThreadRef, ProviderThreadKeys.providerSessionId ->
          if (!r.readNull()) {
            bound = true
            r.skipValue()
          }
      }
    }
    records.ownerOfLastRecord = appThreadId
    return ProviderThreadPayload(id, appThreadId?.let(::ThreadId), notLoaded && !bound)
  }

  private enum class Shape {
    Absent,
    Usable,
    Numeric,
    Invalid,
  }

  private fun event(): EventRead {
    val r = reader
    var type = ABSENT
    var futureType: String? = null
    r.prescan(EventTypeKey) {
      val start = r.pos
      type = r.readToken(EventTypes)
      if (type < 0) {
        r.pos = start
        futureType = r.readString()
      }
      true
    }
    futureType?.let { name ->
      r.skipValue()
      return EventRead.SequenceOnly(name)
    }
    if (type == ABSENT) throw WireFault("missing event.type")
    val rule = EventTypes.ruleOf(type)
    var seen = 0L
    var thread = ""
    var threadShape = Shape.Absent
    var occurredAt = Timestamp.None
    var timeShape = Shape.Absent
    var cleanup = false
    var cleanupShape = Shape.Absent
    var payload: Any? = null
    plain.records.ownerOfLastRecord = null
    r.beginObject()
    while (true) {
      val key = r.nextKey(EventKeys)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      seen = seen or (1L shl key)
      when (key) {
        EventKeys.threadId ->
          threadShape =
            when {
              r.isString() -> {
                thread = r.readPooled(pool)
                if (thread.isBlank()) Shape.Invalid else Shape.Usable
              }
              r.isNumber() -> Shape.Numeric.also { r.skipValue() }
              else -> Shape.Invalid.also { r.skipValue() }
            }
        EventKeys.occurredAt ->
          timeShape =
            when {
              r.isString() -> Shape.Usable.also { occurredAt = r.readTimestamp() }
              else -> Shape.Invalid.also { r.skipValue() }
            }
        EventKeys.cleanup ->
          cleanupShape =
            when {
              r.readNull() -> Shape.Absent
              r.isBoolean() -> Shape.Usable.also { cleanup = r.readBoolean() }
              else -> Shape.Invalid.also { r.skipValue() }
            }
        EventKeys.payload -> payload = readEventPayload(rule, plain.records)
        else -> r.skipValue()
      }
    }
    val futureItem = payload === HeadlessItem || (payload is ItemRead && payload.item is TurnItem.Unknown)
    if (futureItem && (payload === HeadlessItem || threadShape != Shape.Usable || timeShape != Shape.Usable || cleanupShape == Shape.Invalid)) {
      return EventRead.SequenceOnly(EventTypes.nameOf(type))
    }
    EventKeys.checkRequired(seen)
    when (threadShape) {
      Shape.Numeric -> throw WireFault("id index without an id table", OptIn.ThreadCompactIds)
      Shape.Invalid -> throw WireFault("event.threadId is not an id")
      else -> Unit
    }
    if (timeShape == Shape.Invalid) throw WireFault("event.occurredAt is not a timestamp")
    if (cleanupShape == Shape.Invalid) throw WireFault("event.cleanup is not a boolean")
    val owner = plain.records.ownerOfLastRecord
    if (owner != null && owner != thread) return EventRead.SequenceOnly(EventTypes.nameOf(type))
    val meta = EventMeta(ThreadId(thread), occurredAt, cleanup)
    val event =
      when (rule) {
        EventRule.ThreadOccurred -> ThreadEvent.ThreadReplaced(meta, checkThreadOf(meta, payload as ThreadMeta), ThreadActivity.Occurred)
        EventRule.ThreadOwnUpdatedAt -> ThreadEvent.ThreadReplaced(meta, checkThreadOf(meta, payload as ThreadMeta), ThreadActivity.OwnUpdatedAt)
        EventRule.ThreadSilent -> ThreadEvent.ThreadReplaced(meta, checkThreadOf(meta, payload as ThreadMeta), ThreadActivity.Silent)
        EventRule.Deleted -> ThreadEvent.ThreadDeleted(meta, checkThreadOf(meta, payload as ThreadMeta))
        EventRule.Visit -> ThreadEvent.VisitRecorded(meta, payload as Timestamp)
        EventRule.Run -> ThreadEvent.RunUpdated(meta, payload as Run)
        EventRule.Attempt -> ThreadEvent.AttemptUpdated(meta, payload as Attempt)
        EventRule.ProviderThread -> {
          val pt = payload as ProviderThreadPayload
          ThreadEvent.ProviderThreadUpdated(meta, pt.id, pt.appThreadId, pt.placeholder)
        }
        EventRule.Subagent -> ThreadEvent.SubagentUpdated(meta, payload as Subagent)
        EventRule.Request -> ThreadEvent.RequestUpdated(meta, payload as RuntimeRequest)
        EventRule.Message -> ThreadEvent.MessageUpdated(meta, payload as Message)
        EventRule.Plan -> ThreadEvent.PlanUpdated(meta, payload as Plan)
        EventRule.Checkpoint -> ThreadEvent.CheckpointCaptured(meta, payload as Checkpoint)
        EventRule.Item -> {
          val read = payload as ItemRead
          ThreadEvent.ItemUpdated(meta, read.item, read.omission)
        }
        EventRule.Touch -> ThreadEvent.Unreduced(meta, EventTypes.nameOf(type), touches = true)
        EventRule.Ignore -> ThreadEvent.Unreduced(meta, EventTypes.nameOf(type), touches = false)
      }
    return EventRead.Known(event)
  }

  private fun checkThreadOf(meta: EventMeta, thread: ThreadMeta): ThreadMeta {
    if (thread.id != meta.threadId) throw WireFault("thread record ${thread.id.value} in an event of ${meta.threadId.value}")
    return thread
  }

  private fun visit(): Timestamp {
    var lastVisitedAt = Timestamp.None
    reader.readMembers(VisitKeys) { lastVisitedAt = reader.readTimestamp() }
    return lastVisitedAt
  }

  private fun textDelta(): ThreadStreamValue.TextDelta {
    val r = reader
    var seen = 0L
    var sequence = Seq.None
    var target: DeltaTarget? = null
    var id = ""
    var mirrorItemId: ItemId? = null
    var offset = 0
    var chunk = ""
    var occurredAt = Timestamp.None
    var updatedAt = Timestamp.None
    var mirrorUpdatedAt = Timestamp.None
    var done = false
    r.beginObject()
    while (true) {
      val key = r.nextKey(ThreadItemKeys)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      seen = seen or (1L shl key)
      when (key) {
        ThreadItemKeys.sequence -> sequence = Seq(r.readCount())
        ThreadItemKeys.target -> target = deltaTargets.readFrom(r) ?: throw WireFault("unknown text delta target", OptIn.TextDeltas)
        ThreadItemKeys.id -> id = r.readPooled(pool)
        ThreadItemKeys.mirrorItemId -> mirrorItemId = if (r.readNull()) null else ItemId(r.readPooled(pool))
        ThreadItemKeys.offset -> offset = r.readIndex()
        ThreadItemKeys.chunk -> chunk = r.readString()
        ThreadItemKeys.occurredAt -> occurredAt = r.readTimestamp()
        ThreadItemKeys.updatedAt -> updatedAt = r.readTimestamp()
        ThreadItemKeys.mirrorUpdatedAt -> mirrorUpdatedAt = r.readTimestamp()
        ThreadItemKeys.done -> done = r.readBoolean()
        else -> r.skipValue()
      }
    }
    if (seen and (1L shl ThreadItemKeys.sequence) == 0L) throw WireFault("stream value without sequence")
    if (seen and (1L shl ThreadItemKeys.target) == 0L) throw WireFault("stream value without target")
    if (seen and (1L shl ThreadItemKeys.id) == 0L) throw WireFault("stream value without id")
    if (seen and (1L shl ThreadItemKeys.offset) == 0L) throw WireFault("stream value without offset")
    if (seen and (1L shl ThreadItemKeys.chunk) == 0L) throw WireFault("stream value without chunk")
    if (seen and (1L shl ThreadItemKeys.occurredAt) == 0L) throw WireFault("stream value without occurredAt")
    return ThreadStreamValue.TextDelta(sequence, target!!, id, mirrorItemId, offset, chunk, occurredAt, updatedAt, mirrorUpdatedAt, done)
  }

  /**
   * Decodes one `getThreadHistoryPage` reply. Bodies it deduplicated are restored from the page's own
   * records, on every row the page carries. A page that says it has more but names no cursor has
   * reached the start, as the reference merge reads it.
   */
  fun decodeHistoryPage(text: String): HistoryPage {
    val r = reader
    r.reset(text)
    try {
      var ids: Array<String?>? = null
      r.prescan(IdsKey) {
        if (r.isArray()) ids = RecordReader.idTable(r)
        true
      }
      val envelope = envelope(ids, StringPool(256, grow = true))
      val records = envelope.records
      val messages = RecordMap.Builder<Message>()
      val subagents = LinkedHashMap<String, Subagent>()
      val local = RecordMap.Builder<TurnItem>()
      val inherited = RecordMap.Builder<TurnItem>()
      val refs = ArrayList<ItemRef>()
      val restores = ArrayList<PendingRestore>()
      var nextCursor: String? = null
      var hasMore = false
      r.readMembers(HistoryPageKeys) { key ->
        when (key) {
          HistoryPageKeys.items -> each { row(envelope, local, inherited, messages, refs, restores, adoptOwnRows = false) }
          HistoryPageKeys.messages -> each { records.message().let { messages.put(it.id.value, it) } }
          HistoryPageKeys.subagents -> each { records.subagent().let { subagents[it.id] = it } }
          HistoryPageKeys.nextCursor -> nextCursor = r.readStringOrNull()
          HistoryPageKeys.hasMoreHistory -> hasMore = r.readBoolean()
          else -> r.skipValue()
        }
      }
      restoreTexts(restores, local, inherited, messages, { null }, { subagents[it] })
      r.expectEnd()
      return HistoryPage(refs, local.build().toMap(), inherited.build().toMap(), messages.build().toMap().values.toList(), subagents.values.toList(), if (hasMore) nextCursor else null)
    } finally {
      r.release()
    }
  }
}
