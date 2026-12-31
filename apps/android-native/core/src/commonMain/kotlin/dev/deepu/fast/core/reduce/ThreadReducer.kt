package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.DedupedBodies
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.EventMeta
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageOrigin
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadActivity
import dev.deepu.fast.core.domain.ThreadDeps
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility

/** Why a value was refused. A refused value never advances the cursor; the engine reports it and bounds how many it tolerates. */
sealed interface Rejection {
  /** The opt-in to disable for the session when this keeps happening, if the fault belongs to one. */
  val form: OptIn?
    get() = null

  data class WrongThread(val expected: ThreadId, val actual: ThreadId) : Rejection

  /** A value that needs a base arrived before any snapshot. */
  data object NoBase : Rejection

  /** A text delta whose record, kind, status or offset did not match what is held. */
  data class DeltaMismatch(val detail: String) : Rejection {
    override val form: OptIn
      get() = OptIn.TextDeltas
  }

  /** An item left out a body the host says a held record carries, and no such record is held. */
  data class MissingBody(val itemId: ItemId) : Rejection {
    override val form: OptIn
      get() = OptIn.DedupedBodies
  }

  /** The host used a form this build never asks for. */
  data class UnsupportedForm(override val form: OptIn) : Rejection

  /** A fill reply for a cursor that is no longer the one outstanding. */
  data class StaleFill(val cursor: String) : Rejection
}

sealed interface ThreadReduction {
  data class Applied(val state: ThreadState) : ThreadReduction

  /** Nothing to change: a completion marker, or a value at or below the applied sequence. */
  data object Unchanged : ThreadReduction

  data class Rejected(val reason: Rejection) : ThreadReduction
}

/**
 * Pure reduction of one thread. Rules follow the reference client (client-runtime threads.ts,
 * orchestrationV2Projection.ts and shared orchestrationV2Timeline.ts). An event of another thread is
 * consumed without effect, as the reference projection ignores it, and is checked before deletion so
 * a foreign `thread.deleted` never ends this one. Once the thread is deleted, every value only
 * advances the sequence.
 */
object ThreadReducer {
  fun reduce(state: ThreadState?, value: ThreadStreamValue, threadId: ThreadId): ThreadReduction =
    when (value) {
      is ThreadStreamValue.Snapshot ->
        when {
          value.state.meta.id != threadId -> ThreadReduction.Rejected(Rejection.WrongThread(threadId, value.state.meta.id))
          value.gapCursor != null -> ThreadReduction.Rejected(Rejection.UnsupportedForm(OptIn.HistoryGap))
          else -> ThreadReduction.Applied(value.state)
        }
      is ThreadStreamValue.Synchronized -> ThreadReduction.Unchanged
      is ThreadStreamValue.Event ->
        when {
          state == null -> ThreadReduction.Rejected(Rejection.NoBase)
          value.sequence <= state.cursor -> ThreadReduction.Unchanged
          value.event.meta.threadId != state.meta.id || state.isDeleted -> consumed(state, value.sequence)
          else -> Draft(state).event(value.event, value.sequence)
        }
      is ThreadStreamValue.UnknownEvent ->
        when {
          state == null -> ThreadReduction.Rejected(Rejection.NoBase)
          value.sequence <= state.cursor -> ThreadReduction.Unchanged
          else -> consumed(state, value.sequence)
        }
      is ThreadStreamValue.TextDelta ->
        when {
          state == null -> ThreadReduction.Rejected(Rejection.NoBase)
          value.sequence <= state.cursor -> ThreadReduction.Unchanged
          state.isDeleted -> consumed(state, value.sequence)
          else -> reduceTextDelta(state, value)
        }
    }

  private fun reduceTextDelta(state: ThreadState, delta: ThreadStreamValue.TextDelta): ThreadReduction =
    when (delta.target) {
      DeltaTarget.Message -> messageDelta(state, delta)
      DeltaTarget.TurnItem -> itemDelta(state, delta)
      DeltaTarget.Plan -> planDelta(state, delta)
    }

  private fun messageDelta(state: ThreadState, delta: ThreadStreamValue.TextDelta): ThreadReduction {
    val message = state.messages[delta.id] ?: return ThreadReduction.Rejected(Rejection.DeltaMismatch("no message ${delta.id}"))
    if (message.complete || message.text.length != delta.offset) {
      return ThreadReduction.Rejected(Rejection.DeltaMismatch("message ${delta.id} at ${message.text.length} not ${delta.offset}"))
    }
    val mirrorId = delta.mirrorItemId
    val mirror = mirrorId?.let { state.items[it.value] }
    if (mirrorId != null) {
      itemDeltaMismatch(state.items, mirrorId.value, delta.target, delta.id, delta.offset)?.let {
        return ThreadReduction.Rejected(Rejection.DeltaMismatch(it))
      }
    }
    val updatedAt = delta.updatedAt.orElse(delta.occurredAt)
    val appended = message.text.append(delta.chunk).let { if (delta.done) it.joined() else it }
    val nextMessages = state.messages.put(delta.id, message.copy(text = appended, updatedAt = updatedAt, complete = delta.done))
    var nextItems = state.items
    var nextItem: TurnItem? = null
    if (mirror != null) {
      val shared = if (streamingText(mirror)?.sameText(message.text) == true) appended else null
      nextItem = updatedItemForDelta(mirror, delta.chunk, delta.mirrorUpdatedAt.orElse(updatedAt), delta.done, shared)
      if (nextItem != null) nextItems = nextItems.put(mirror.header.id.value, nextItem)
    }
    val next = state.copy(activityAt = delta.occurredAt, messages = nextMessages, items = nextItems, cursor = delta.sequence)
    return ensureDeltaVisible(next, nextItem)
  }

  private fun itemDelta(state: ThreadState, delta: ThreadStreamValue.TextDelta): ThreadReduction {
    itemDeltaMismatch(state.items, delta.id, delta.target, null, delta.offset)?.let {
      return ThreadReduction.Rejected(Rejection.DeltaMismatch(it))
    }
    val item = state.items[delta.id] ?: return ThreadReduction.Rejected(Rejection.DeltaMismatch("no item ${delta.id}"))
    val nextItem = updatedItemForDelta(item, delta.chunk, delta.updatedAt.orElse(delta.occurredAt), delta.done, null)
    val nextItems = if (nextItem != null) state.items.put(item.header.id.value, nextItem) else state.items
    val next = state.copy(activityAt = delta.occurredAt, items = nextItems, cursor = delta.sequence)
    return ensureDeltaVisible(next, nextItem)
  }

  private fun planDelta(state: ThreadState, delta: ThreadStreamValue.TextDelta): ThreadReduction {
    val plan = state.deps.plans[delta.id] ?: return ThreadReduction.Rejected(Rejection.DeltaMismatch("no plan ${delta.id}"))
    if (!plan.acceptsDeltas || plan.markdown.length != delta.offset) {
      return ThreadReduction.Rejected(Rejection.DeltaMismatch("plan ${delta.id} at ${plan.markdown.length} not ${delta.offset}"))
    }
    val mirrorId = delta.mirrorItemId
    val mirror = mirrorId?.let { state.items[it.value] }
    if (mirrorId != null) {
      itemDeltaMismatch(state.items, mirrorId.value, delta.target, delta.id, delta.offset)?.let {
        return ThreadReduction.Rejected(Rejection.DeltaMismatch(it))
      }
    }
    val appended = plan.markdown.append(delta.chunk)
    val nextDeps = state.deps.copy(plans = state.deps.plans.put(delta.id, plan.copy(markdown = appended)))
    var nextItems = state.items
    var nextItem: TurnItem? = null
    if (mirror != null) {
      val shared = if (streamingText(mirror)?.sameText(plan.markdown) == true) appended else null
      nextItem = updatedItemForDelta(mirror, delta.chunk, delta.mirrorUpdatedAt.orElse(delta.occurredAt), done = false, shared)
      if (nextItem != null) nextItems = nextItems.put(mirror.header.id.value, nextItem)
    }
    val next = state.copy(activityAt = delta.occurredAt, items = nextItems, deps = nextDeps, cursor = delta.sequence)
    return ensureDeltaVisible(next, nextItem)
  }

  private fun ensureDeltaVisible(state: ThreadState, item: TurnItem?): ThreadReduction.Applied {
    if (item == null || isListedFromTail(state, item)) return ThreadReduction.Applied(state)
    return Draft(state).ensureVisible(item, state.cursor)
  }

  private fun streamingText(item: TurnItem): TextChunks? =
    when (item) {
      is TurnItem.AssistantMessage -> item.text
      is TurnItem.Reasoning -> item.text
      is TurnItem.ProposedPlan -> item.markdown
      else -> null
    }

  private fun itemDeltaMismatch(items: RecordMap<TurnItem>, itemId: String, target: DeltaTarget, recordId: String?, offset: Int): String? {
    val item = items[itemId] ?: return "no item $itemId"
    val streaming =
      when (item) {
        is TurnItem.AssistantMessage -> {
          if (target == DeltaTarget.Plan) return "item $itemId is not a proposed plan"
          if (target == DeltaTarget.Message && item.messageId.value != recordId) return "item $itemId mirrors another message"
          item.streaming
        }
        is TurnItem.ProposedPlan -> {
          if (target == DeltaTarget.Message) return "item $itemId is not an assistant message"
          if (target == DeltaTarget.Plan && item.planId != recordId) return "item $itemId mirrors another plan"
          item.streaming
        }
        is TurnItem.Reasoning -> {
          if (target != DeltaTarget.TurnItem) return "item $itemId is reasoning"
          item.streaming
        }
        else -> return "item $itemId carries no streaming text"
      }
    if (!streaming || item.header.status != ItemStatus.Running) return "item $itemId is not streaming"
    val length = streamingText(item)?.length ?: 0
    return if (length != offset) "item $itemId at $length not $offset" else null
  }

  private fun updatedItemForDelta(item: TurnItem, chunk: String, updatedAt: Timestamp, done: Boolean, shared: TextChunks?): TurnItem? {
    val text = shared ?: streamingText(item)?.append(chunk)?.let { if (done) it.joined() else it } ?: return null
    val header =
      when {
        done -> item.header.copy(updatedAt = updatedAt, status = ItemStatus.Completed, completedAt = updatedAt)
        item.header.updatedAt == updatedAt -> item.header
        else -> item.header.copy(updatedAt = updatedAt)
      }
    return when (item) {
      is TurnItem.AssistantMessage -> item.copy(header = header, text = text, streaming = item.streaming && !done)
      is TurnItem.Reasoning -> item.copy(header = header, text = text, streaming = item.streaming && !done)
      is TurnItem.ProposedPlan -> item.copy(header = header, markdown = text, streaming = item.streaming && !done)
      else -> null
    }
  }

  private fun isListedFromTail(state: ThreadState, item: TurnItem): Boolean {
    val id = item.header.id.value
    val ordinal = item.header.ordinal
    val own = state.meta.id.value
    val pages = state.timeline.pages
    for (pageIndex in pages.size - 1 downTo 0) {
      val page = pages[pageIndex]
      for (index in page.size - 1 downTo 0) {
        if (!page.isLocalAt(index)) continue
        if (page.ordinalAt(index) < ordinal) return false
        if (page.itemIdAt(index) == id && page.sourceAt(index) == own) return true
      }
    }
    return false
  }

  private fun consumed(state: ThreadState, sequence: Seq) = ThreadReduction.Applied(state.copy(cursor = sequence))

  /** Merges the reply to the page request made with [cursor]. Held rows and records win, and the live sequence does not move. */
  fun mergeHistory(state: ThreadState, page: HistoryPage, cursor: String): ThreadReduction {
    if (state.timeline.olderCursor != cursor) return ThreadReduction.Rejected(Rejection.StaleFill(cursor))
    return Draft(state).history(page, cursor)
  }

  private class Draft(private val base: ThreadState) {
    var meta = base.meta
    var activityAt = base.activityAt
    var runs = base.runs
    var messages = base.messages
    var requests = base.requests
    var items = base.items
    var attempts = base.deps.attempts
    var subagents = base.deps.subagents
    var plans = base.deps.plans
    var checkpoints = base.deps.checkpoints
    var inherited = base.deps.inherited
    var timeline = base.timeline
    var watermark = base.watermark
    var detailsRevision = base.detailsRevision

    fun applied(cursor: Seq): ThreadReduction.Applied {
      val deps =
        if (
          attempts === base.deps.attempts && subagents === base.deps.subagents && plans === base.deps.plans &&
            checkpoints === base.deps.checkpoints && inherited === base.deps.inherited
        ) base.deps
        else ThreadDeps(attempts, subagents, plans, checkpoints, inherited)
      return ThreadReduction.Applied(ThreadState(meta, activityAt, runs, messages, requests, items, deps, timeline, watermark, cursor, detailsRevision))
    }

    private fun touch(event: EventMeta) {
      if (!event.cleanup) activityAt = event.occurredAt
    }

    fun event(event: ThreadEvent, sequence: Seq): ThreadReduction {
      when (event) {
        is ThreadEvent.ThreadReplaced -> {
          if (meta.activeProviderThreadId != event.thread.activeProviderThreadId || meta.providerInstanceId != event.thread.providerInstanceId) detailsRevision = sequence
          meta = event.thread
          when (event.activity) {
            ThreadActivity.Occurred -> touch(event.meta)
            ThreadActivity.OwnUpdatedAt -> if (event.thread.updatedAt.isPresent) activityAt = event.thread.updatedAt
            ThreadActivity.Silent -> Unit
          }
        }
        is ThreadEvent.ThreadDeleted -> meta = event.thread.copy(deletedAt = event.thread.deletedAt.orElse(event.meta.occurredAt))
        is ThreadEvent.VisitRecorded -> meta = meta.copy(lastVisitedAt = event.lastVisitedAt)
        is ThreadEvent.RunUpdated -> {
          val id = event.run.id.value
          val known = runs[id]
          if (known?.status != event.run.status) detailsRevision = sequence
          touch(event.meta)
          runs = runs.put(id, event.run)
          val becameRolledBack = event.run.status == RunStatus.RolledBack && known?.status != RunStatus.RolledBack
          val becameUnstarted = event.run.neverStarted && known?.neverStarted != true
          if (becameRolledBack || becameUnstarted) recheckVisibility()
          if (known?.status == RunStatus.Queued && event.run.status != RunStatus.Queued) restoreQueuedUserItems(id)
        }
        is ThreadEvent.AttemptUpdated -> {
          touch(event.meta)
          attempts = attempts.put(event.attempt.id, event.attempt)
          if (event.attempt.status == AttemptStatus.Superseded) recheckVisibility()
        }
        is ThreadEvent.ProviderThreadUpdated -> {
          detailsRevision = sequence
          touch(event.meta)
          if (event.appThreadId == meta.id && !event.queuedPlaceholder) meta = meta.copy(activeProviderThreadId = event.id)
        }
        is ThreadEvent.SubagentUpdated -> {
          touch(event.meta)
          val id = event.subagent.id
          subagents = subagents.put(id, DedupedBodies.restore(event.subagent, subagents[id]))
        }
        is ThreadEvent.RequestUpdated -> {
          touch(event.meta)
          requests = requests.put(event.request.id.value, event.request)
        }
        is ThreadEvent.MessageUpdated -> {
          touch(event.meta)
          messages = messages.put(event.message.id.value, event.message)
        }
        is ThreadEvent.PlanUpdated -> {
          detailsRevision = sequence
          touch(event.meta)
          plans = plans.put(event.plan.id, event.plan)
        }
        is ThreadEvent.CheckpointCaptured -> {
          touch(event.meta)
          checkpoints = checkpoints.put(event.checkpoint.id, event.checkpoint)
        }
        is ThreadEvent.ItemUpdated -> {
          val restored =
            DedupedBodies.restore(event.item, event.omission, { messages[it]?.text }, { checkpoints[it] }, { subagents[it] })
              ?: return ThreadReduction.Rejected(Rejection.MissingBody(event.item.header.id))
          val shared =
            when (restored) {
              is TurnItem.UserMessage -> {
                val raw = messages[restored.messageId.value]?.rawString()
                if (raw != null && raw !== restored.text && raw == restored.text) restored.copy(text = raw) else restored
              }
              is TurnItem.AssistantMessage -> {
                val msg = messages[restored.messageId.value]
                if (msg != null && msg.holdsTextChunks && msg.text !== restored.text && msg.textMatchesChunks(restored.text)) restored.copy(text = msg.text) else restored
              }
              else -> restored
            }
          turnItem(shared, event.meta)
          val ordinal = shared.header.ordinal
          if (timeline.isPartial && (watermark == ThreadState.NO_WATERMARK || ordinal > watermark)) watermark = ordinal
        }
        is ThreadEvent.Unreduced -> if (event.touches) touch(event.meta)
      }
      return applied(sequence)
    }

    private fun turnItem(incoming: TurnItem, event: EventMeta) {
      val id = incoming.header.id.value
      val previous = items[id]
      var item = incoming
      val heldDeferral = previous?.header?.deferred
      if (heldDeferral != null) item = item.withHeader(item.header.copy(deferred = heldDeferral))
      if (item is TurnItem.Reasoning && item.detail != Detail.Full && previous is TurnItem.Reasoning && previous.detail == Detail.Full) {
        if (previous.text.length > item.text.length && previewMatches(item.text.toString(), previous.text.toString())) {
          item = item.copy(text = previous.text)
        }
      }
      if (timeline.isPartial && previous == null && shouldDropMissingPartialItem(item)) return
      items = items.put(id, item)
      touch(event)
      if (item is TurnItem.RunInterruptRequest || previous is TurnItem.RunInterruptRequest) recheckVisibility()
      if (isVisible(item)) upsertVisible(item, timeline.isPartial, isNew = previous == null) else removeVisible(id)
    }

    private fun previewMatches(preview: String, text: String): Boolean =
      collapse(text).startsWith(collapse(if (preview.endsWith("…")) preview.dropLast(1) else preview))

    private fun collapse(value: String): String = value.replace(WHITESPACE, " ").trim()

    private fun isVisible(item: TurnItem): Boolean {
      val run = item.header.runId?.let { runs[it.value] }
      if (run?.status == RunStatus.RolledBack) return false
      if (item is TurnItem.UserMessage && item.isQueuedTurn && run != null && run.neverStarted) return false
      return !isSupersededInterrupt(item)
    }

    private fun isSupersededInterrupt(item: TurnItem): Boolean {
      if (item !is TurnItem.RunInterruptResult) return false
      val runId = item.header.runId ?: return false
      val nodeId = item.header.nodeId ?: return false
      if (!attempts.any { it.runId == runId && it.rootNodeId == nodeId && it.status == AttemptStatus.Superseded }) return false
      return !items.any { it is TurnItem.RunInterruptRequest && it.header.status != ItemStatus.Cancelled && it.header.runId == runId }
    }

    private fun rowItem(ref: ItemRef): TurnItem? = if (isOwn(ref)) items[ref.item.value] else inherited[ref.item.value]

    private fun isOwn(ref: ItemRef): Boolean = ref.isLocal && ref.source == meta.id

    private fun recheckVisibility() {
      if (!timeline.anyRef { it.isLocal && !rowVisible(it) }) return
      timeline = timeline.copy(pages = timeline.pages.map { page -> page.copy(refs = page.refs.filter { !it.isLocal || rowVisible(it) }) })
    }

    private fun rowVisible(ref: ItemRef): Boolean = rowItem(ref)?.let(::isVisible) ?: true

    private fun restoreQueuedUserItems(runId: String) {
      val queued = ArrayList<TurnItem>()
      items.forEach { if (it is TurnItem.UserMessage && it.isQueuedTurn && it.header.runId?.value == runId) queued.add(it) }
      for (item in queued) if (isVisible(item)) upsertVisible(item, partial = false)
    }

    private fun isBelowPartialWindow(ordinal: Long): Boolean {
      if (watermark != ThreadState.NO_WATERMARK && ordinal <= watermark) return true
      var oldest = Long.MAX_VALUE
      timeline.forEachRef { if (it.isLocal && it.ordinal < oldest) oldest = it.ordinal }
      return oldest != Long.MAX_VALUE && ordinal < oldest
    }

    private fun shouldDropMissingPartialItem(item: TurnItem): Boolean {
      val id = item.header.id
      if (timeline.anyRef { isOwn(it) && it.item == id }) return false
      val ordinal = item.header.ordinal
      val runId = item.header.runId ?: return isBelowPartialWindow(ordinal)
      if (runs[runId.value]?.status?.isActive == true) return false
      if (timeline.anyRef { it.isLocal && it.ordinal <= ordinal && rowItem(it)?.header?.runId == runId }) return false
      return isBelowPartialWindow(ordinal)
    }

    private fun upsertVisible(item: TurnItem, partial: Boolean, isNew: Boolean = false) {
      val id = item.header.id
      val ordinal = item.header.ordinal
      val pages = timeline.pages
      if (isNew && pages.all { it.maxLocalOrdinal < ordinal }) {
        appendRow(ItemRef(meta.id, id, Visibility.Local, ordinal))
        return
      }
      var foundPage = -1
      var foundIndex = -1
      var canAppend = true
      search@ for (pageIndex in pages.size - 1 downTo 0) {
        val refs = pages[pageIndex].refs
        for (index in refs.size - 1 downTo 0) {
          val ref = refs[index]
          if (isOwn(ref) && ref.item == id) {
            foundPage = pageIndex
            foundIndex = index
            break@search
          }
          if (ref.isLocal && ref.ordinal >= ordinal) canAppend = false
        }
      }
      if (foundPage != -1) {
        val previous = pages[foundPage].refs[foundIndex]
        if (previous.ordinal == ordinal) return
      } else if (partial && !isNew && shouldDropMissingPartialItem(item)) return
      val next = ItemRef(meta.id, id, Visibility.Local, ordinal)
      if (foundPage == -1 && canAppend) {
        appendRow(next)
        return
      }
      val kept = if (foundPage == -1) pages else replaceAt(pages, foundPage, pages[foundPage].let { it.copy(refs = removeAt(it.refs, foundIndex)) })
      var placed = false
      val placedPages =
        kept.map { page ->
          if (placed) return@map page
          val at = page.refs.indexOfFirst { it.isLocal && (it.ordinal > ordinal || (it.ordinal == ordinal && it.item.value > id.value)) }
          if (at == -1) return@map page
          placed = true
          page.copy(refs = insertAt(page.refs, at, next))
        }
      timeline =
        timeline.copy(
          pages =
            when {
              placed -> placedPages
              kept.isEmpty() -> listOf(Page(null, listOf(next)))
              else -> replaceLast(kept, kept.last().appending(next))
            },
        )
    }

    private fun appendRow(next: ItemRef) {
      val pages = timeline.pages
      timeline = timeline.copy(pages = if (pages.isEmpty()) listOf(Page(null, listOf(next))) else replaceLast(pages, pages.last().appending(next)))
    }

    private fun replaceLast(pages: List<Page>, last: Page): List<Page> =
      if (pages.size == 1) listOf(last)
      else
        ArrayList<Page>(pages.size).apply {
          for (i in 0 until pages.size - 1) add(pages[i])
          add(last)
        }

    private fun replaceAt(pages: List<Page>, index: Int, page: Page): List<Page> =
      if (pages.size == 1) listOf(page)
      else
        ArrayList<Page>(pages.size).apply {
          for (i in pages.indices) add(if (i == index) page else pages[i])
        }

    private fun removeAt(refs: List<ItemRef>, index: Int): List<ItemRef> =
      ArrayList<ItemRef>(refs.size - 1).apply {
        for (i in refs.indices) if (i != index) add(refs[i])
      }

    private fun insertAt(refs: List<ItemRef>, index: Int, next: ItemRef): List<ItemRef> =
      ArrayList<ItemRef>(refs.size + 1).apply {
        for (i in 0 until index) add(refs[i])
        add(next)
        for (i in index until refs.size) add(refs[i])
      }

    private fun removeVisible(itemId: String) {
      val pages = timeline.pages
      for (pageIndex in pages.indices) {
        val at = pages[pageIndex].refs.indexOfFirst { isOwn(it) && it.item.value == itemId }
        if (at == -1) continue
        timeline = timeline.copy(pages = replaceAt(pages, pageIndex, pages[pageIndex].let { it.copy(refs = removeAt(it.refs, at)) }))
        return
      }
    }

    fun ensureVisible(item: TurnItem, cursor: Seq): ThreadReduction.Applied {
      if (isVisible(item)) upsertVisible(item, timeline.isPartial)
      return applied(cursor)
    }

    private fun canPrepend(page: HistoryPage): Boolean {
      if (page.rows.isEmpty()) return true
      val ids = HashSet<String>(page.rows.size * 2)
      for (row in page.rows) ids.add(row.item.value)
      for (held in timeline.pages) {
        if (held.size == 0) return false
        for (index in 0 until held.size) {
          if (held.itemIdAt(index) in ids) return false
        }
      }
      return true
    }

    fun history(page: HistoryPage, cursor: String): ThreadReduction {
      val newSubagents = LinkedHashMap<String, Subagent>()
      for (subagent in page.subagents) {
        if (subagent.id !in subagents && subagent.id !in newSubagents) newSubagents[subagent.id] = subagent
      }
      subagents = subagents.putAll(newSubagents)
      val prepend = canPrepend(page)
      val current = if (prepend) emptyList() else timeline.refs()
      val heldAt: Map<ItemRefKey, Int> =
        if (prepend) emptyMap()
        else HashMap<ItemRefKey, Int>(current.size * 2).also { map -> current.forEachIndexed { index, ref -> map[ItemRefKey(ref.source, ref.item)] = index } }
      val pageKeys = HashSet<ItemRefKey>(page.rows.size * 2)
      val rows = ArrayList<ItemRef>(page.rows.size)
      val newItems = LinkedHashMap<String, TurnItem>(page.rows.size)
      val newInherited = LinkedHashMap<String, TurnItem>()
      var overlaps = false
      for (row in page.rows) {
        val key = ItemRefKey(row.source, row.item)
        if (key in pageKeys) continue
        val held = heldAt[key]
        var ref = row
        if (held != null) {
          ref = current[held]
          overlaps = true
        } else if (isOwn(row)) {
          val id = row.item.value
          val retained = items[id]
          if (retained != null && !(retained.isRetainedCard && isVisible(retained))) continue
          val item = retained ?: page.items[id] ?: continue
          if (isRolledBack(item.header.runId)) continue
          if (retained == null) newItems[id] = item
          ref = row.copy(ordinal = item.header.ordinal)
        } else {
          val id = row.item.value
          if (id !in inherited && id !in newInherited) page.inherited[id]?.let { newInherited[id] = it }
        }
        pageKeys.add(key)
        rows.add(ref)
      }
      items = items.putAll(newItems)
      inherited = inherited.putAll(newInherited)
      val newMessages = LinkedHashMap<String, Message>()
      for (message in page.messages) {
        val id = message.id.value
        if (id !in messages && id !in newMessages && !isRolledBack(message.runId)) newMessages[id] = message
      }
      for (row in page.rows) {
        if (!isOwn(row)) continue
        val item = page.items[row.item.value] ?: continue
        if (isRolledBack(item.header.runId)) continue
        val message = messageOf(item) ?: continue
        val id = message.id.value
        if (id !in messages && id !in newMessages) newMessages[id] = message
      }
      messages = messages.putAll(newMessages)
      val pages =
        when {
          rows.isEmpty() -> timeline.pages
          prepend -> listOf(Page(cursor, rows)) + timeline.pages
          overlaps -> repaged(interleave(current, rows, pageKeys, heldAt), heldAt, cursor)
          else -> repaged(rows + current, heldAt, cursor)
        }
      timeline = Timeline(page.nextCursor, LoadState.Idle, pages, timeline.gap)
      return applied(base.cursor)
    }

    private fun isRolledBack(runId: RunId?): Boolean = runId != null && runs[runId.value]?.status == RunStatus.RolledBack

    private fun messageOf(item: TurnItem): Message? =
      when (item) {
        is TurnItem.UserMessage ->
          Message(
            item.messageId, item.header.runId, MessageRole.User, TextChunks.of(item.text), complete = true, item.attachments,
            createdAt = item.header.startedAt.orElse(item.header.updatedAt), updatedAt = item.header.updatedAt,
            MessageOrigin.of(MessageRole.User, item.createdBy, item.creationSource, item.sender),
          )
        is TurnItem.AssistantMessage ->
          Message(
            item.messageId, item.header.runId, MessageRole.Assistant, item.text, complete = !item.streaming, emptyList(),
            createdAt = item.header.startedAt.orElse(item.header.updatedAt), updatedAt = item.header.updatedAt,
          )
        else -> null
      }

    private fun interleave(current: List<ItemRef>, rows: List<ItemRef>, pageKeys: Set<ItemRefKey>, heldAt: Map<ItemRefKey, Int>): List<ItemRef> {
      val merged = ArrayList<ItemRef>(current.size + rows.size)
      val pending = ArrayList<ItemRef>()
      var next = 0
      fun emitHeldThrough(end: Int) {
        while (next < end) {
          val ref = current[next]
          if (ItemRefKey(ref.source, ref.item) !in pageKeys) merged.add(ref)
          next += 1
        }
      }
      for (row in rows) {
        val at = heldAt[ItemRefKey(row.source, row.item)]
        if (at == null) {
          pending.add(row)
          continue
        }
        emitHeldThrough(at + 1)
        merged.addAll(pending)
        merged.add(row)
        pending.clear()
      }
      merged.addAll(pending)
      emitHeldThrough(current.size)
      return merged
    }

    private fun repaged(merged: List<ItemRef>, heldAt: Map<ItemRefKey, Int>, cursor: String): List<Page> {
      val lastNew = merged.indexOfLast { ItemRefKey(it.source, it.item) !in heldAt }
      if (lastNew == -1) return timeline.pages
      val origin = IntArray(heldAt.size)
      var position = 0
      timeline.pages.forEachIndexed { pageIndex, page -> repeat(page.refs.size) { origin[position++] = pageIndex } }
      val pages = ArrayList<Page>(timeline.pages.size + 1)
      pages.add(Page(cursor, merged.subList(0, lastNew + 1).toList()))
      var from = lastNew + 1
      while (from < merged.size) {
        val pageIndex = origin[heldAt.getValue(ItemRefKey(merged[from].source, merged[from].item))]
        var to = from + 1
        while (to < merged.size && origin[heldAt.getValue(ItemRefKey(merged[to].source, merged[to].item))] == pageIndex) to += 1
        pages.add(Page(timeline.pages[pageIndex].cursor, merged.subList(from, to).toList()))
        from = to
      }
      return pages
    }
  }

  private data class ItemRefKey(val source: ThreadId, val item: ItemId)

  private val TurnItem.isRetainedCard: Boolean
    get() = this is TurnItem.RunInterruptRequest || this is TurnItem.ApprovalRequest || this is TurnItem.UserInputRequest

  private val WHITESPACE = Regex("\\s+")
}
