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
  indexRemainingMembers(keys, offsets)
}

/** Finds where each remaining known member of an already-open object starts, without reading any of them. */
internal fun JsonReader.indexRemainingMembers(keys: KeyTable, offsets: IntArray) {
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

/** Finds start and end bounds of each known member of the object at the reader in a single pass. */
internal fun JsonReader.indexMembers(keys: KeyTable, offsets: IntArray, ends: IntArray) {
  offsets.fill(ABSENT)
  beginObject()
  while (true) {
    val key = nextKey(keys)
    if (key == JsonReader.END) return
    if (key >= 0) {
      peek()
      offsets[key] = pos
      skipValue()
      ends[key] = pos
    } else skipValue()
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
    r.peek()
    val start = r.pos
    r.beginObject()
    val first = r.nextKey(ThreadItemKeys)
    if (first == ThreadItemKeys.kind) {
      return when (r.readToken(ThreadItemKinds)) {
        ThreadItemKinds.textDelta -> textDeltaStream()
        ThreadItemKinds.event -> eventEnvelopeStream()
        ThreadItemKinds.synchronized -> synchronizedStream()
        ThreadItemKinds.snapshot -> snapshotAfterKind()
        else -> throw WireFault("unknown thread stream kind")
      }
    }
    r.pos = start
    return indexedValue()
  }

  private fun indexedValue(): ThreadStreamValue {
    val r = reader
    r.indexMembers(ThreadItemKeys, members)
    val resume = r.pos
    if (!seek(ThreadItemKeys.kind)) throw WireFault("stream value without kind")
    val value =
      when (r.readToken(ThreadItemKinds)) {
        ThreadItemKinds.snapshot -> snapshot()
        ThreadItemKinds.event -> eventIndexed()
        ThreadItemKinds.textDelta -> textDeltaIndexed()
        ThreadItemKinds.synchronized -> ThreadStreamValue.Synchronized
        else -> throw WireFault("unknown thread stream kind")
      }
    r.pos = resume
    return value
  }

  private fun snapshotAfterKind(): ThreadStreamValue.Snapshot {
    val r = reader
    members.fill(ABSENT)
    r.indexRemainingMembers(ThreadItemKeys, members)
    val resume = r.pos
    val value = snapshot()
    r.pos = resume
    return value
  }

  private fun synchronizedStream(): ThreadStreamValue.Synchronized {
    val r = reader
    while (r.nextKey(ThreadItemKeys) != JsonReader.END) r.skipValue()
    return ThreadStreamValue.Synchronized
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
    var runs: LinkedHashMap<String, Run>? = null
    var attempts: LinkedHashMap<String, Attempt>? = null
    var subagents: LinkedHashMap<String, Subagent>? = null
    var requests: LinkedHashMap<String, RuntimeRequest>? = null
    var messages: LinkedHashMap<String, Message>? = null
    var plans: LinkedHashMap<String, Plan>? = null
    var checkpoints: LinkedHashMap<String, Checkpoint>? = null
    val local = LinkedHashMap<String, TurnItem>()
    var inherited: LinkedHashMap<String, TurnItem>? = null
    var unlisted: ArrayList<TurnItem>? = null
    var refs: ArrayList<ItemRef>? = null
    var restores: ArrayList<PendingRestore>? = null
    r.readMembers(ProjectionKeys) { key ->
      when (key) {
        ProjectionKeys.thread -> meta = records.threadMeta()
        ProjectionKeys.updatedAt -> activityAt = r.readTimestamp()
        ProjectionKeys.runs -> each { records.run().let { (runs ?: LinkedHashMap<String, Run>().also { map -> runs = map })[it.id.value] = it } }
        ProjectionKeys.attempts -> each { records.attempt().let { (attempts ?: LinkedHashMap<String, Attempt>().also { map -> attempts = map })[it.id] = it } }
        ProjectionKeys.subagents -> each { records.subagent().let { (subagents ?: LinkedHashMap<String, Subagent>().also { map -> subagents = map })[it.id] = it } }
        ProjectionKeys.runtimeRequests -> each { records.request().let { (requests ?: LinkedHashMap<String, RuntimeRequest>().also { map -> requests = map })[it.id.value] = it } }
        ProjectionKeys.messages -> each { records.message().let { (messages ?: LinkedHashMap<String, Message>().also { map -> messages = map })[it.id.value] = it } }
        ProjectionKeys.plans -> each { records.plan().let { (plans ?: LinkedHashMap<String, Plan>().also { map -> plans = map })[it.id] = it } }
        ProjectionKeys.checkpoints -> each { records.checkpoint().let { (checkpoints ?: LinkedHashMap<String, Checkpoint>().also { map -> checkpoints = map })[it.id] = it } }
        ProjectionKeys.turnItems ->
          each {
            val read = items.read() ?: return@each
            val id = read.item.header.id.value
            if (!read.omission.isNone) (restores ?: ArrayList<PendingRestore>().also { restores = it }).add(PendingRestore(id, read))
            if (omitsLocalVisible) (unlisted ?: ArrayList<TurnItem>().also { unlisted = it }).add(read.item) else local[id] = read.item
          }
        ProjectionKeys.visibleTurnItems ->
          each {
            val rowRefs = refs ?: ArrayList<ItemRef>().also { refs = it }
            row(
              envelope = envelope,
              local = local,
              inherited = { inherited ?: LinkedHashMap<String, TurnItem>().also { inherited = it } },
              refs = rowRefs,
              restores = { restores ?: ArrayList<PendingRestore>().also { restores = it } },
              adoptOwnRows = omitsLocalVisible,
            )
          }
      }
    }
    unlisted?.forEach { local[it.header.id.value] = it }
    restores?.forEach { restore ->
      val item = restore.read.item
      val restored =
        DedupedBodies.restore(item, restore.read.omission, { messages?.get(it)?.text }, { checkpoints?.get(it) }, { subagents?.get(it) })
          ?: throw WireFault("item ${restore.id} omits a text its message does not carry", OptIn.DedupedBodies)
      if (local[restore.id] === item) local[restore.id] = restored
      val inheritedMap = inherited
      if (inheritedMap != null && inheritedMap[restore.id] === item) inheritedMap[restore.id] = restored
    }
    val heldRefs = refs
    return ThreadState(
      meta = meta,
      activityAt = activityAt,
      runs = runs?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
      messages = messages?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
      requests = requests?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
      items = RecordMap.owning(local),
      deps =
        ThreadDeps(
          attempts = attempts?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
          subagents = subagents?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
          plans = plans?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
          checkpoints = checkpoints?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
          inherited = inherited?.let { RecordMap.owning(it) } ?: RecordMap.empty(),
        ),
      timeline = Timeline(olderCursor, LoadState.Idle, if (heldRefs == null || heldRefs.isEmpty()) emptyList() else listOf(Page(null, heldRefs)), null),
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
  private inline fun row(
    envelope: Records,
    local: MutableMap<String, TurnItem>,
    inherited: () -> MutableMap<String, TurnItem>,
    refs: MutableList<ItemRef>,
    restores: () -> MutableList<PendingRestore>,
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
        inherited()[itemId] = item
        if (adoptOwnRows && (own || visibility == Visibility.Local) && itemId !in local) local[itemId] = item
      }
      if (!fresh.omission.isNone) restores().add(PendingRestore(itemId, fresh))
    }
    refs.add(ItemRef(ThreadId(source), ItemId(itemId), visibility, item.header.ordinal))
  }

  private fun eventEnvelopeStream(): ThreadStreamValue {
    val r = reader
    var sequence = Seq.None
    var decodedEvent: ThreadEvent? = null
    var unknownEventType: String? = null
    var hasEvent = false
    while (true) {
      when (r.nextKey(ThreadItemKeys)) {
        JsonReader.END -> break
        ThreadItemKeys.sequence -> sequence = Seq(r.readCount())
        ThreadItemKeys.event -> {
          hasEvent = true
          when (val result = readEventStream()) {
            is ThreadEvent -> decodedEvent = result
            is String -> unknownEventType = result
          }
        }
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("stream value without sequence")
    if (!hasEvent) throw WireFault("stream value without event")
    val unknown = unknownEventType
    if (unknown != null) return ThreadStreamValue.UnknownEvent(sequence, unknown)
    return ThreadStreamValue.Event(sequence, decodedEvent!!)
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
      EventRule.Touch, EventRule.Ignore -> IgnoredPayload.also { reader.skipValue() }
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
    return ProviderThreadPayload(id, appThreadId?.let(::ThreadId), notLoaded && !bound)
  }

  private fun readEventStream(): Any {
    val r = reader
    val records = plain.records
    r.beginObject()
    var seen = 0L
    var type = -1
    var unknownType: String? = null
    var eventThread = ""
    var occurredAt = Timestamp.None
    var cleanup = false
    var payloadStart = ABSENT
    var payload: Any? = null
    while (true) {
      val key = r.nextKey(EventKeys)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      seen = seen or (1L shl key)
      when (key) {
        EventKeys.type -> {
          r.peek()
          val typeStart = r.pos
          type = r.readToken(EventTypes)
          if (type < 0) {
            r.pos = typeStart
            unknownType = r.readString()
          }
        }
        EventKeys.threadId -> if (unknownType != null) r.skipValue() else eventThread = records.id()
        EventKeys.occurredAt -> if (unknownType != null) r.skipValue() else occurredAt = r.readTimestamp()
        EventKeys.cleanup -> if (unknownType != null) r.skipValue() else cleanup = !r.readNull() && r.readBoolean()
        EventKeys.payload ->
          if (unknownType != null) {
            r.skipValue()
          } else if (type >= 0) {
            payload = readEventPayload(EventTypes.ruleOf(type), records)
          } else {
            r.peek()
            payloadStart = r.pos
            r.skipValue()
          }
      }
    }
    val unknown = unknownType
    if (unknown != null) return unknown
    if (type < 0) throw WireFault("missing event.type")
    EventKeys.checkRequired(seen)
    val rule = EventTypes.ruleOf(type)
    if (payloadStart != ABSENT) {
      val resume = r.pos
      r.pos = payloadStart
      payload = readEventPayload(rule, records)
      r.pos = resume
    }
    if (payload === HeadlessItem) return EventTypes.nameOf(type)
    val meta = EventMeta(ThreadId(eventThread), occurredAt, cleanup)
    return when (rule) {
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
  }

  private fun eventIndexed(): ThreadStreamValue {
    val r = reader
    require(ThreadItemKeys.sequence)
    val sequence = Seq(r.readCount())
    require(ThreadItemKeys.event)
    return when (val result = readEventStream()) {
      is ThreadEvent -> ThreadStreamValue.Event(sequence, result)
      else -> ThreadStreamValue.UnknownEvent(sequence, result as String)
    }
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

  private fun textDeltaStream(): ThreadStreamValue.TextDelta {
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

  private fun textDeltaIndexed(): ThreadStreamValue.TextDelta {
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
      each { row(envelope, local, { inherited }, refs, { restores }, adoptOwnRows = false) }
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
