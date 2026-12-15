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
import dev.deepu.fast.core.domain.Omission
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

/** How the codec reduces each known domain event. Any other type is a [ThreadStreamValue.UnknownEvent]. */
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

/** Finds where each known member of the object at the reader starts, without reading any of them. */
internal fun JsonReader.indexMembers(keys: KeyTable, offsets: IntArray) {
  offsets.fill(ABSENT)
  beginObject()
  while (true) {
    val key = nextKey(keys)
    if (key == JsonReader.END) return
    if (key >= 0) {
      peek()
      offsets[key] = pos
    }
    skipValue()
  }
}

internal const val ABSENT = -1

/**
 * Decodes one `subscribeThread` stream, one value at a time, straight into typed records. One codec
 * serves one subscription; it is not safe to share between threads.
 */
class ThreadStreamCodec(private val threadId: ThreadId) {
  private val reader = JsonReader()
  private val pool = StringPool(1024)
  private val plain = Records(RecordReader(reader, pool, null))
  private val members = IntArray(ThreadItemKeys.read.size)
  private val eventMembers = IntArray(EventKeys.read.size)
  private val pageMembers = IntArray(HistoryPageKeys.read.size)

  /** The readers of one envelope: the shared plain pair, or a pair bound to the envelope's id table. */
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

  private fun value(): ThreadStreamValue {
    val r = reader
    r.indexMembers(ThreadItemKeys, members)
    val resume = r.pos
    if (!seek(ThreadItemKeys.kind)) throw WireFault("stream value without kind")
    val value =
      when (r.readToken(ThreadItemKinds)) {
        ThreadItemKinds.snapshot -> snapshot()
        ThreadItemKinds.event -> event()
        ThreadItemKinds.textDelta -> textDelta()
        ThreadItemKinds.synchronized -> ThreadStreamValue.Synchronized
        else -> throw WireFault("unknown thread stream kind")
      }
    r.pos = resume
    return value
  }

  private fun seek(key: Int): Boolean {
    val offset = members[key]
    if (offset == ABSENT) return false
    reader.pos = offset
    return true
  }

  private fun require(key: Int) {
    if (!seek(key)) throw WireFault("stream value without ${ThreadItemKeys.nameOf(key)}")
  }

  /** The readers for this envelope: bound to its `ids` table when it carries one. */
  private fun envelope(hasTable: Boolean): Records =
    if (hasTable && reader.isArray()) Records(RecordReader(reader, pool, RecordReader.idTable(reader))) else plain

  private fun snapshot(): ThreadStreamValue.Snapshot {
    val r = reader
    require(ThreadItemKeys.snapshotSequence)
    val sequence = Seq(r.readCount())
    val historyCursor = if (seek(ThreadItemKeys.historyCursor)) r.readStringOrNull() else null
    val hasMoreHistory = seek(ThreadItemKeys.hasMoreHistory) && r.readBoolean()
    val watermark = if (seek(ThreadItemKeys.latestLocalTurnOrdinal) && !r.readNull()) r.readCount() else ThreadState.NO_WATERMARK
    val gapCursor = if (seek(ThreadItemKeys.historyGapCursor)) r.readStringOrNull() else null
    val omitsLocalVisible = seek(ThreadItemKeys.turnItemsOmitLocalVisible) && r.readBoolean()
    if (hasMoreHistory && historyCursor == null) throw WireFault("snapshot has more history but no cursor")
    val records = envelope(seek(ThreadItemKeys.ids))
    require(ThreadItemKeys.projection)
    return ThreadStreamValue.Snapshot(projection(records, sequence, historyCursor, watermark, omitsLocalVisible), gapCursor)
  }

  /** An item that arrived without bodies, and the map that holds it until the records that carry them are read. */
  private class PendingRestore(val id: String, val read: ItemRead)

  private fun projection(envelope: Records, sequence: Seq, olderCursor: String?, watermark: Long, omitsLocalVisible: Boolean): ThreadState {
    val r = reader
    val records = envelope.records
    val items = envelope.items
    lateinit var meta: ThreadMeta
    var activityAt = Timestamp.None
    val runs = LinkedHashMap<String, Run>()
    val attempts = LinkedHashMap<String, Attempt>()
    val subagents = LinkedHashMap<String, Subagent>()
    val requests = LinkedHashMap<String, RuntimeRequest>()
    val messages = LinkedHashMap<String, Message>()
    val plans = LinkedHashMap<String, Plan>()
    val checkpoints = LinkedHashMap<String, Checkpoint>()
    val local = LinkedHashMap<String, TurnItem>()
    val inherited = LinkedHashMap<String, TurnItem>()
    val unlisted = ArrayList<TurnItem>()
    val refs = ArrayList<ItemRef>()
    val restores = ArrayList<PendingRestore>()
    r.readMembers(ProjectionKeys) { key ->
      when (key) {
        ProjectionKeys.thread -> meta = records.threadMeta()
        ProjectionKeys.updatedAt -> activityAt = r.readTimestamp()
        ProjectionKeys.runs -> each { records.run().let { runs[it.id.value] = it } }
        ProjectionKeys.attempts -> each { records.attempt().let { attempts[it.id] = it } }
        ProjectionKeys.subagents -> each { records.subagent().let { subagents[it.id] = it } }
        ProjectionKeys.runtimeRequests -> each { records.request().let { requests[it.id.value] = it } }
        ProjectionKeys.messages -> each { records.message().let { messages[it.id.value] = it } }
        ProjectionKeys.plans -> each { records.plan().let { plans[it.id] = it } }
        ProjectionKeys.checkpoints -> each { records.checkpoint().let { checkpoints[it.id] = it } }
        ProjectionKeys.turnItems ->
          each {
            val read = items.read() ?: return@each
            val id = read.item.header.id.value
            if (!read.omission.isNone) restores.add(PendingRestore(id, read))
            if (omitsLocalVisible) unlisted.add(read.item) else local[id] = read.item
          }
        ProjectionKeys.visibleTurnItems -> each { row(envelope, local, inherited, refs, restores, omitsLocalVisible) }
      }
    }
    for (item in unlisted) local[item.header.id.value] = item
    for (restore in restores) {
      val item = restore.read.item
      val restored =
        DedupedBodies.restore(item, restore.read.omission, { messages[it]?.text }, { checkpoints[it] }, { subagents[it] })
          ?: throw WireFault("item ${restore.id} omits a text its message does not carry", OptIn.DedupedBodies)
      if (local[restore.id] === item) local[restore.id] = restored
      if (inherited[restore.id] === item) inherited[restore.id] = restored
    }
    return ThreadState(
      meta = meta,
      activityAt = activityAt,
      runs = RecordMap.owning(runs),
      messages = RecordMap.owning(messages),
      requests = RecordMap.owning(requests),
      items = RecordMap.owning(local),
      deps = ThreadDeps(RecordMap.owning(attempts), RecordMap.owning(subagents), RecordMap.owning(plans), RecordMap.owning(checkpoints), RecordMap.owning(inherited)),
      timeline = Timeline(olderCursor, LoadState.Idle, if (refs.isEmpty()) emptyList() else listOf(Page(null, refs)), null),
      watermark = watermark,
      cursor = sequence,
    )
  }

  private inline fun each(element: () -> Unit) {
    reader.beginArray()
    while (reader.nextElement()) element()
  }

  /**
   * Reads one timeline row into [local] when it is this thread's own local item, otherwise into
   * [inherited]. A row whose future item has no usable header is dropped.
   */
  private fun row(
    envelope: Records,
    local: MutableMap<String, TurnItem>,
    inherited: MutableMap<String, TurnItem>,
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
      item = fresh.item
      if (visibility == Visibility.Local && own) {
        local[itemId] = item
      } else {
        inherited[itemId] = item
        if (adoptOwnRows && (own || visibility == Visibility.Local) && itemId !in local) local[itemId] = item
      }
      if (!fresh.omission.isNone) restores.add(PendingRestore(itemId, fresh))
    }
    refs.add(ItemRef(ThreadId(source), ItemId(itemId), visibility, item.header.ordinal))
  }

  private fun event(): ThreadStreamValue {
    val r = reader
    require(ThreadItemKeys.sequence)
    val sequence = Seq(r.readCount())
    val envelope = envelope(seek(ThreadItemKeys.ids))
    require(ThreadItemKeys.event)
    r.indexMembers(EventKeys, eventMembers)
    fun at(key: Int): Boolean {
      val offset = eventMembers[key]
      if (offset == ABSENT) return false
      r.pos = offset
      return true
    }
    if (!at(EventKeys.type)) throw WireFault("missing event.type")
    val typeStart = r.pos
    val type = r.readToken(EventTypes)
    if (type < 0) {
      r.pos = typeStart
      return ThreadStreamValue.UnknownEvent(sequence, r.readString())
    }
    EventKeys.checkIndexed(eventMembers)
    at(EventKeys.threadId)
    val eventThread = ThreadId(envelope.records.id())
    at(EventKeys.occurredAt)
    val meta = EventMeta(eventThread, r.readTimestamp(), at(EventKeys.cleanup) && !r.readNull() && r.readBoolean())
    at(EventKeys.payload)
    val records = envelope.records
    val event =
      when (EventTypes.ruleOf(type)) {
        EventRule.ThreadOccurred -> ThreadEvent.ThreadReplaced(meta, threadOf(meta, records), ThreadActivity.Occurred)
        EventRule.ThreadOwnUpdatedAt -> ThreadEvent.ThreadReplaced(meta, threadOf(meta, records), ThreadActivity.OwnUpdatedAt)
        EventRule.ThreadSilent -> ThreadEvent.ThreadReplaced(meta, threadOf(meta, records), ThreadActivity.Silent)
        EventRule.Deleted -> ThreadEvent.ThreadDeleted(meta, threadOf(meta, records))
        EventRule.Visit -> ThreadEvent.VisitRecorded(meta, visit())
        EventRule.Run -> ThreadEvent.RunUpdated(meta, records.run())
        EventRule.Attempt -> ThreadEvent.AttemptUpdated(meta, records.attempt())
        EventRule.ProviderThread -> providerThread(meta, records)
        EventRule.Subagent -> ThreadEvent.SubagentUpdated(meta, records.subagent())
        EventRule.Request -> ThreadEvent.RequestUpdated(meta, records.request())
        EventRule.Message -> ThreadEvent.MessageUpdated(meta, records.message())
        EventRule.Plan -> ThreadEvent.PlanUpdated(meta, records.plan())
        EventRule.Checkpoint -> ThreadEvent.CheckpointCaptured(meta, records.checkpoint())
        EventRule.Item -> {
          val read = envelope.items.read() ?: return ThreadStreamValue.UnknownEvent(sequence, EventTypes.nameOf(type))
          ThreadEvent.ItemUpdated(meta, read.item, read.omission)
        }
        EventRule.Touch -> ThreadEvent.Unreduced(meta, EventTypes.nameOf(type), touches = true)
        EventRule.Ignore -> ThreadEvent.Unreduced(meta, EventTypes.nameOf(type), touches = false)
      }
    return ThreadStreamValue.Event(sequence, event)
  }

  /** A thread record must name the thread its event names; anything else would swap the held thread's identity. */
  private fun threadOf(meta: EventMeta, records: RecordReader): ThreadMeta {
    val thread = records.threadMeta()
    if (thread.id != meta.threadId) throw WireFault("thread record ${thread.id.value} in an event of ${meta.threadId.value}")
    return thread
  }

  private fun visit(): Timestamp {
    var lastVisitedAt = Timestamp.None
    reader.readMembers(VisitKeys) { lastVisitedAt = reader.readTimestamp() }
    return lastVisitedAt
  }

  private fun providerThread(meta: EventMeta, records: RecordReader): ThreadEvent.ProviderThreadUpdated {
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
    return ThreadEvent.ProviderThreadUpdated(meta, id, appThreadId?.let(::ThreadId), notLoaded && !bound)
  }

  private fun textDelta(): ThreadStreamValue.TextDelta {
    val r = reader
    require(ThreadItemKeys.sequence)
    val sequence = Seq(r.readCount())
    require(ThreadItemKeys.target)
    val target = deltaTargets.readFrom(r) ?: throw WireFault("unknown text delta target", OptIn.TextDeltas)
    require(ThreadItemKeys.id)
    val id = r.readPooled(pool)
    require(ThreadItemKeys.offset)
    val offset = r.readIndex()
    require(ThreadItemKeys.chunk)
    val chunk = r.readString()
    require(ThreadItemKeys.occurredAt)
    val occurredAt = r.readTimestamp()
    return ThreadStreamValue.TextDelta(
      sequence = sequence,
      target = target,
      id = id,
      mirrorItemId = if (seek(ThreadItemKeys.mirrorItemId) && !r.readNull()) ItemId(r.readPooled(pool)) else null,
      offset = offset,
      chunk = chunk,
      occurredAt = occurredAt,
      updatedAt = if (seek(ThreadItemKeys.updatedAt)) r.readTimestamp() else Timestamp.None,
      mirrorUpdatedAt = if (seek(ThreadItemKeys.mirrorUpdatedAt)) r.readTimestamp() else Timestamp.None,
      done = seek(ThreadItemKeys.done) && r.readBoolean(),
    )
  }

  /**
   * Decodes one `getThreadHistoryPage` reply. Bodies it deduplicated are restored from the page's own
   * records, on every row the page carries. A page that says it has more but names no cursor has
   * reached the start, as the reference merge reads it.
   */
  fun decodeHistoryPage(text: String, start: Int = 0, end: Int = text.length): HistoryPage {
    val r = reader
    r.reset(text, start, end)
    try {
      r.indexMembers(HistoryPageKeys, pageMembers)
      val resume = r.pos
      fun at(key: Int): Boolean {
        val offset = pageMembers[key]
        if (offset == ABSENT) return false
        r.pos = offset
        return true
      }
      HistoryPageKeys.checkIndexed(pageMembers)
      val envelope = envelope(at(HistoryPageKeys.ids))
      val records = envelope.records
      val messages = LinkedHashMap<String, Message>()
      if (at(HistoryPageKeys.messages)) each { records.message().let { messages[it.id.value] = it } }
      val subagents = LinkedHashMap<String, Subagent>()
      if (at(HistoryPageKeys.subagents)) each { records.subagent().let { subagents[it.id] = it } }
      val local = LinkedHashMap<String, TurnItem>()
      val inherited = LinkedHashMap<String, TurnItem>()
      val refs = ArrayList<ItemRef>()
      val restores = ArrayList<PendingRestore>()
      at(HistoryPageKeys.items)
      each { row(envelope, local, inherited, refs, restores, adoptOwnRows = false) }
      for (restore in restores) {
        val item = restore.read.item
        val restored =
          DedupedBodies.restore(item, restore.read.omission, { messages[it]?.text }, { null }, { subagents[it] })
            ?: throw WireFault("item ${restore.id} omits a text the page does not carry", OptIn.DedupedBodies)
        if (local[restore.id] === item) local[restore.id] = restored
        if (inherited[restore.id] === item) inherited[restore.id] = restored
      }
      at(HistoryPageKeys.nextCursor)
      val nextCursor = r.readStringOrNull()
      at(HistoryPageKeys.hasMoreHistory)
      val hasMore = r.readBoolean()
      r.pos = resume
      r.expectEnd()
      return HistoryPage(refs, local, inherited, messages.values.toList(), subagents.values.toList(), if (hasMore) nextCursor else null)
    } finally {
      r.release()
    }
  }
}
