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

internal object ThreadItemKeys : KeyTable() {
  val kind = key("kind")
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

internal object ProjectionKeys : KeyTable() {
  val thread = key("thread")
  val updatedAt = key("updatedAt")
  val runs = key("runs")
  val attempts = key("attempts")
  val subagents = key("subagents")
  val runtimeRequests = key("runtimeRequests")
  val messages = key("messages")
  val plans = key("plans")
  val turnItems = key("turnItems")
  val checkpoints = key("checkpoints")
  val visibleTurnItems = key("visibleTurnItems")

  init {
    skip(
      "checkpointScopes", "contextHandoffs", "contextTransfers", "nodes", "providerSessions", "providerThreads", "providerTurns",
    )
  }
}

internal object RowKeys : KeyTable() {
  val visibility = key("visibility")
  val sourceThreadId = key("sourceThreadId")
  val sourceItemId = key("sourceItemId")
  val item = key("item")

  init {
    skip("position")
  }
}

internal object EventKeys : KeyTable() {
  val type = key("type")
  val threadId = key("threadId")
  val occurredAt = key("occurredAt")
  val cleanup = key("cleanup")
  val payload = key("payload")

  init {
    skip("driver", "id", "nodeId", "providerInstanceId", "rawEventId", "runId")
  }
}

internal object VisitKeys : KeyTable() {
  val lastVisitedAt = key("lastVisitedAt")

  init {
    skip("opens")
  }
}

internal object HistoryPageKeys : KeyTable() {
  val items = key("items")
  val nextCursor = key("nextCursor")
  val hasMoreHistory = key("hasMoreHistory")
  val messages = key("messages")
  val subagents = key("subagents")
  val ids = key("ids")

  init {
    skip("deferredTurn", "detached", "hasEarlierUserMessage", "snapshotSequence")
  }
}

/** How the codec reduces each known domain event. Any other type is [ThreadEvent.Unknown]. */
internal enum class EventRule {
  ThreadOccurred,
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
      "thread.created", "thread.archived", "thread.unarchived", "thread.deleted", "thread.settled", "thread.unsettled",
      "thread.snoozed", "thread.unsnoozed", "thread.auto-settle-set", "thread.pinned", "thread.unpinned", "thread.pin-reordered",
      "thread.metadata-updated", "thread.runtime-mode-updated", "thread.interaction-mode-updated",
      "thread.model-selection-updated", "thread.provider-switched", "thread.guest-share-updated",
    )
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
  private val records = RecordReader(reader)
  private val items = TurnItemReader(records)
  private val members = IntArray(ThreadItemKeys.read.size)
  private val eventMembers = IntArray(EventKeys.read.size)
  private val pageMembers = IntArray(HistoryPageKeys.read.size)

  /** Decodes the stream value in `text[start, end)`. Throws [WireFault] when a known record is malformed. */
  fun decode(text: String, start: Int = 0, end: Int = text.length): ThreadStreamValue {
    reader.reset(text, start, end)
    val value = value()
    reader.expectEnd()
    return value
  }

  /**
   * Decodes each element of the chunk `values` array in `text[start, end)` and hands it to [emit] in
   * order. Values before a malformed one are emitted before the [WireFault] is thrown.
   */
  fun decodeValues(text: String, start: Int, end: Int, emit: (ThreadStreamValue) -> Unit) {
    val r = reader
    r.reset(text, start, end)
    r.beginArray()
    while (r.nextElement()) emit(value())
    r.expectEnd()
  }

  private fun value(): ThreadStreamValue {
    val r = reader
    r.indexMembers(ThreadItemKeys, members)
    val resume = r.pos
    val value =
      when (kind()) {
        ThreadItemKinds.snapshot -> snapshot()
        ThreadItemKinds.event -> event()
        ThreadItemKinds.textDelta -> textDelta()
        ThreadItemKinds.synchronized -> ThreadStreamValue.Synchronized
        else -> throw WireFault("unknown thread stream kind")
      }
    r.pos = resume
    return value
  }

  private fun kind(): Int {
    if (!seek(ThreadItemKeys.kind)) throw WireFault("stream value without kind")
    return reader.readToken(ThreadItemKinds)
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

  private fun snapshot(): ThreadStreamValue.Snapshot {
    val r = reader
    require(ThreadItemKeys.snapshotSequence)
    val sequence = Seq(r.readLong())
    val historyCursor = if (seek(ThreadItemKeys.historyCursor)) r.readStringOrNull() else null
    val hasMoreHistory = seek(ThreadItemKeys.hasMoreHistory) && r.readBoolean()
    val watermark = if (seek(ThreadItemKeys.latestLocalTurnOrdinal) && !r.readNull()) r.readLong() else ThreadState.NO_WATERMARK
    val gapCursor = if (seek(ThreadItemKeys.historyGapCursor)) r.readStringOrNull() else null
    val omitsLocalVisible = seek(ThreadItemKeys.turnItemsOmitLocalVisible) && r.readBoolean()
    if (hasMoreHistory && historyCursor == null) throw WireFault("snapshot has more history but no cursor")
    records.ids = if (seek(ThreadItemKeys.ids) && r.isArray()) records.idTable() else null
    try {
      require(ThreadItemKeys.projection)
      return ThreadStreamValue.Snapshot(projection(sequence, if (hasMoreHistory) historyCursor else null, watermark, omitsLocalVisible), gapCursor)
    } finally {
      records.ids = null
    }
  }

  private fun projection(sequence: Seq, olderCursor: String?, watermark: Long, omitsLocalVisible: Boolean): ThreadState {
    val r = reader
    var meta: ThreadMeta? = null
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
    r.beginObject()
    while (true) {
      when (r.nextKey(ProjectionKeys)) {
        JsonReader.END -> break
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
            val item = items.read()
            if (items.omitted != 0) restores.add(PendingRestore(item.header.id.value, items.omitted))
            if (omitsLocalVisible) unlisted.add(item) else local[item.header.id.value] = item
          }
        ProjectionKeys.visibleTurnItems -> each { row(local, inherited, refs, restores, omitsLocalVisible) }
        else -> r.skipValue()
      }
    }
    for (item in unlisted) local[item.header.id.value] = item
    for (restore in restores) {
      val item = local[restore.itemId] ?: continue
      local[restore.itemId] =
        DedupedBodies.restore(item, Omission(restore.bits), { messages[it]?.text }, { checkpoints[it] }, { subagents[it] })
          ?: throw WireFault("item ${restore.itemId} omits a text its message does not carry", OptIn.DedupedBodies)
    }
    return ThreadState(
      meta = meta ?: throw WireFault("projection without thread"),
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

  private class PendingRestore(val itemId: String, val bits: Int)

  private inline fun each(element: () -> Unit) {
    reader.beginArray()
    while (reader.nextElement()) element()
  }

  private fun row(
    local: MutableMap<String, TurnItem>,
    inherited: MutableMap<String, TurnItem>,
    refs: MutableList<ItemRef>,
    restores: MutableList<PendingRestore>?,
    adoptOwnRows: Boolean,
  ) {
    val r = reader
    var visibility = Visibility.Unknown
    var source: String? = null
    var itemId: String? = null
    var item: TurnItem? = null
    var omitted = 0
    r.beginObject()
    while (true) {
      when (r.nextKey(RowKeys)) {
        JsonReader.END -> break
        RowKeys.visibility -> visibility = visibilities.read(r)
        RowKeys.sourceThreadId -> source = records.id()
        RowKeys.sourceItemId -> itemId = records.id()
        RowKeys.item ->
          if (visibility == Visibility.Local && source == threadId.value && itemId != null && local.containsKey(itemId)) r.skipValue()
          else {
            item = items.read()
            omitted = items.omitted
          }
        else -> r.skipValue()
      }
    }
    val sourceThread = source ?: records.missing("row.sourceThreadId")
    val id = itemId ?: records.missing("row.sourceItemId")
    val own = sourceThread == threadId.value
    val held =
      if (visibility == Visibility.Local && own) {
        local[id] ?: (item ?: records.missing("row.item")).also {
          local[id] = it
          if (omitted != 0) restores?.add(PendingRestore(id, omitted))
        }
      } else {
        val foreign = item ?: records.missing("row.item")
        inherited[id] = foreign
        if (adoptOwnRows && (own || visibility == Visibility.Local) && !local.containsKey(id)) local[id] = foreign
        foreign
      }
    refs.add(ItemRef(ThreadId(sourceThread), ItemId(id), visibility, held.header.ordinal))
  }

  private fun event(): ThreadStreamValue.Event {
    val r = reader
    require(ThreadItemKeys.sequence)
    val sequence = Seq(r.readLong())
    require(ThreadItemKeys.event)
    r.indexMembers(EventKeys, eventMembers)
    fun at(key: Int): Boolean {
      val offset = eventMembers[key]
      if (offset == ABSENT) return false
      r.pos = offset
      return true
    }
    if (!at(EventKeys.threadId)) records.missing("event.threadId")
    val eventThread = ThreadId(records.pooled())
    if (!at(EventKeys.occurredAt)) records.missing("event.occurredAt")
    val meta = EventMeta(eventThread, r.readTimestamp(), at(EventKeys.cleanup) && r.readBoolean())
    if (!at(EventKeys.type)) records.missing("event.type")
    val typeStart = r.pos
    val type = r.readToken(EventTypes)
    if (type < 0) {
      r.pos = typeStart
      return ThreadStreamValue.Event(sequence, ThreadEvent.Unknown(meta, r.readString()))
    }
    val rule = EventTypes.ruleOf(type)
    if (rule == EventRule.Touch || rule == EventRule.Ignore) {
      return ThreadStreamValue.Event(sequence, ThreadEvent.Unreduced(meta, EventTypes.nameOf(type), rule == EventRule.Touch))
    }
    if (!at(EventKeys.payload)) records.missing("event.payload")
    val event =
      when (rule) {
        EventRule.ThreadOccurred -> ThreadEvent.ThreadReplaced(meta, records.threadMeta(), ThreadActivity.Occurred)
        EventRule.ThreadOwnUpdatedAt -> ThreadEvent.ThreadReplaced(meta, records.threadMeta(), ThreadActivity.OwnUpdatedAt)
        EventRule.ThreadSilent -> ThreadEvent.ThreadReplaced(meta, records.threadMeta(), ThreadActivity.Silent)
        EventRule.Visit -> ThreadEvent.VisitRecorded(meta, visit())
        EventRule.Run -> ThreadEvent.RunUpdated(meta, records.run())
        EventRule.Attempt -> ThreadEvent.AttemptUpdated(meta, records.attempt())
        EventRule.ProviderThread -> providerThread(meta)
        EventRule.Subagent -> records.subagent().let { ThreadEvent.SubagentUpdated(meta, it, Omission(records.omitted)) }
        EventRule.Request -> ThreadEvent.RequestUpdated(meta, records.request())
        EventRule.Message -> ThreadEvent.MessageUpdated(meta, records.message())
        EventRule.Plan -> ThreadEvent.PlanUpdated(meta, records.plan())
        EventRule.Checkpoint -> ThreadEvent.CheckpointCaptured(meta, records.checkpoint())
        EventRule.Item -> items.read().let { ThreadEvent.ItemUpdated(meta, it, Omission(items.omitted)) }
        EventRule.Touch, EventRule.Ignore -> throw WireFault("unreachable event rule")
      }
    return ThreadStreamValue.Event(sequence, event)
  }

  private fun visit(): Timestamp {
    val r = reader
    var lastVisitedAt = Timestamp.None
    var present = false
    r.beginObject()
    while (true) {
      when (r.nextKey(VisitKeys)) {
        JsonReader.END -> break
        VisitKeys.lastVisitedAt -> {
          lastVisitedAt = r.readTimestamp()
          present = true
        }
        else -> r.skipValue()
      }
    }
    if (!present) records.missing("visit.lastVisitedAt")
    return lastVisitedAt
  }

  private fun providerThread(meta: EventMeta): ThreadEvent.ProviderThreadUpdated {
    val r = reader
    var id: String? = null
    var appThreadId: String? = null
    var notLoaded = false
    var bound = false
    r.beginObject()
    while (true) {
      when (r.nextKey(ProviderThreadKeys)) {
        JsonReader.END -> break
        ProviderThreadKeys.id -> id = records.id()
        ProviderThreadKeys.appThreadId -> appThreadId = records.idOrNull()
        ProviderThreadKeys.status -> notLoaded = records.pooledOrNull() == "not_loaded"
        ProviderThreadKeys.firstRunOrdinal, ProviderThreadKeys.nativeThreadRef, ProviderThreadKeys.providerSessionId ->
          if (!r.readNull()) {
            bound = true
            r.skipValue()
          }
        else -> r.skipValue()
      }
    }
    return ThreadEvent.ProviderThreadUpdated(meta, id ?: records.missing("providerThread.id"), appThreadId?.let(::ThreadId), notLoaded && !bound)
  }

  private fun textDelta(): ThreadStreamValue.TextDelta {
    val r = reader
    require(ThreadItemKeys.sequence)
    val sequence = Seq(r.readLong())
    require(ThreadItemKeys.target)
    val target = deltaTargets.read(r) ?: throw WireFault("unknown text delta target", OptIn.TextDeltas)
    require(ThreadItemKeys.id)
    val id = records.pooled()
    require(ThreadItemKeys.offset)
    val offset = r.readInt()
    require(ThreadItemKeys.chunk)
    val chunk = r.readString()
    require(ThreadItemKeys.occurredAt)
    val occurredAt = r.readTimestamp()
    return ThreadStreamValue.TextDelta(
      sequence = sequence,
      target = target,
      id = id,
      mirrorItemId = if (seek(ThreadItemKeys.mirrorItemId)) records.pooledOrNull()?.let(::ItemId) else null,
      offset = offset,
      chunk = chunk,
      occurredAt = occurredAt,
      updatedAt = if (seek(ThreadItemKeys.updatedAt)) r.readTimestamp() else Timestamp.None,
      mirrorUpdatedAt = if (seek(ThreadItemKeys.mirrorUpdatedAt)) r.readTimestamp() else Timestamp.None,
      done = seek(ThreadItemKeys.done) && r.readBoolean(),
    )
  }

  /** Decodes one `getThreadHistoryPage` reply. Bodies it deduplicated are restored from the page's own records. */
  fun decodeHistoryPage(text: String, start: Int = 0, end: Int = text.length): HistoryPage {
    val r = reader
    r.reset(text, start, end)
    r.indexMembers(HistoryPageKeys, pageMembers)
    val resume = r.pos
    fun at(key: Int): Boolean {
      val offset = pageMembers[key]
      if (offset == ABSENT) return false
      r.pos = offset
      return true
    }
    records.ids = if (at(HistoryPageKeys.ids) && r.isArray()) records.idTable() else null
    try {
      val messages = ArrayList<Message>()
      if (at(HistoryPageKeys.messages) && r.isArray()) each { messages.add(records.message()) }
      val subagents = ArrayList<Subagent>()
      if (at(HistoryPageKeys.subagents) && r.isArray()) each { subagents.add(records.subagent()) }
      val local = LinkedHashMap<String, TurnItem>()
      val inherited = LinkedHashMap<String, TurnItem>()
      val refs = ArrayList<ItemRef>()
      val restores = ArrayList<PendingRestore>()
      if (!at(HistoryPageKeys.items)) records.missing("history.items")
      each { row(local, inherited, refs, restores, adoptOwnRows = false) }
      for (restore in restores) {
        val item = local.getValue(restore.itemId)
        local[restore.itemId] =
          DedupedBodies.restore(
            item,
            Omission(restore.bits),
            { id -> messages.firstOrNull { it.id.value == id }?.text },
            { null },
            { id -> subagents.firstOrNull { it.id == id } },
          ) ?: throw WireFault("item ${restore.itemId} omits a text the page does not carry", OptIn.DedupedBodies)
      }
      val nextCursor = if (at(HistoryPageKeys.nextCursor)) r.readStringOrNull() else null
      val hasMore = at(HistoryPageKeys.hasMoreHistory) && r.readBoolean()
      r.pos = resume
      r.expectEnd()
      return HistoryPage(refs, local, inherited, messages, subagents, if (hasMore) nextCursor else null)
    } finally {
      records.ids = null
    }
  }
}
