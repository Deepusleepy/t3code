package dev.deepu.fast.core.present

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.domain.BackgroundKind
import dev.deepu.fast.core.domain.BackgroundTask
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.Changes
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.StaleReason
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.Activity
import dev.deepu.fast.core.present.derive.FeedDeriver
import dev.deepu.fast.core.present.derive.MessageAuthors
import dev.deepu.fast.core.present.derive.RequestCards
import dev.deepu.fast.core.present.derive.RowFactory
import dev.deepu.fast.core.present.derive.msOrNull

internal sealed interface PresentStep {
  class Publish(val model: ThreadModel) : PresentStep

  data object DeferToPool : PresentStep

  data object Unchanged : PresentStep
}

internal class ThreadPresenter(val owner: Any = Any(), private val unpresentedPatches: Int = 2, private val inlineOpenBlockChars: Int = 4_096, grant: Grant = Grant()) {
  private sealed interface ItemSlot {
    class Row(val index: Int) : ItemSlot

    class Entry(val row: Int, val entry: Int) : ItemSlot

    data object Folded : ItemSlot
  }

  private var deriver = FeedDeriver()
  private val cards = RequestCards(grant)
  val window = MarkdownWindow()
  private var rows: ChunkedList<FeedRow> = ChunkedList.empty()
  private var index = HashMap<String, Int>()
  private var keysFellBack = false
  private var last: ThreadModel? = null
  private val submitting = LinkedHashMap<OperationId, MessageShown>()
  private val submittingControls = LinkedHashMap<OperationId, ControlCommand>()
  private var runSummary: RunSummary? = null
  private var derivedTimeline: Timeline? = null
  private var itemSlots = HashMap<String, ItemSlot>()
  private var foldedMessages = HashSet<String>()
  private var foldedItems = HashSet<String>()
  private var segVisibleCounts = IntArray(0)
  private var segVisibleCount = 0
  private var totalSegmentVisible = 0
  private var segVisibleValid = false
  private var segFoldedMessages: HashMap<Int, ArrayList<String>>? = null
  private var segFoldedItems: HashMap<Int, ArrayList<String>>? = null
  private var toggled: Set<String> = emptySet()
  private var lastMessageTarget: String? = null
  private var lastMessageRow = UNSLOTTED_ROW
  private var lastItemTarget: String? = null
  private var lastItemSlot: ItemSlot? = null
  private var dirtyRows = IntArray(4)
  private var dirtyEntries = IntArray(4)
  private var dirtyItems = arrayOfNulls<String>(4)
  private var dirtyCount = 0
  private var unslotted = false
  private var unreported = LongArray(4)
  private var unreportedCount = 0
  private var needsDerive = false
  private var stale = false
  private var windowMoved = false
  private var windowTrimmed = false
  private var retained = false
  private var trimmed = false

  var lane: (LaneParse) -> Unit = {}

  var derives = 0L
    private set

  var patches = 0L
    private set

  val parsedRows: Int
    get() = window.parsedRows

  val published: ThreadModel?
    get() = last

  internal val lookupCount: Int
    get() = index.size + itemSlots.size + foldedMessages.size + foldedItems.size

  internal val rowCount: Int
    get() = rows.size

  internal fun foregroundCacheBytes(): Long {
    var total = deriver.heapBytes()
    if (index.isNotEmpty()) total += mapBytes(index.size, keyOwnedBytes = 0L, valueBytes = 16L)
    if (itemSlots.isNotEmpty()) total += mapBytes(itemSlots.size, keyOwnedBytes = 0L, valueBytes = 24L)
    if (foldedMessages.isNotEmpty()) total += mapBytes(foldedMessages.size, keyOwnedBytes = 0L, valueBytes = 0L)
    if (foldedItems.isNotEmpty()) total += mapBytes(foldedItems.size, keyOwnedBytes = 0L, valueBytes = 0L)
    return total
  }

  private fun mapBytes(size: Int, keyOwnedBytes: Long, valueBytes: Long): Long {
    var cap = 16L
    while (cap * 3 < size * 4) cap = cap shl 1
    return 48L + cap * 4L + size * (32L + keyOwnedBytes + valueBytes)
  }

  private val hasCredit: Boolean
    get() = unreportedCount < unpresentedPatches

  val isCreditBlocked: Boolean
    get() = dirtyCount > 0 && !hasCredit

  fun refillCredit() {
    if (unreportedCount >= unpresentedPatches) unreportedCount = (unpresentedPatches - 1).coerceAtLeast(0)
  }

  fun invalidate() {
    needsDerive = true
  }

  fun requestWindowApply() {
    windowMoved = true
  }

  fun note(delta: ThreadStreamValue.TextDelta, items: RecordMap<TurnItem>) {
    if (retained) {
      invalidate()
      return
    }
    ensureLookups(items)
    when (delta.target) {
      DeltaTarget.Message -> {
        val itemId = delta.mirrorItemId?.value ?: return unslot()
        noteMessage(delta.id, itemId, delta.chunk.length)
      }
      DeltaTarget.TurnItem -> {
        when (val item = items[delta.id]) {
          is TurnItem.AssistantMessage -> noteMessage(item.messageId.value, delta.id, delta.chunk.length)
          is TurnItem.Reasoning -> noteReasoning(delta.id)
          else -> unslot()
        }
      }
      DeltaTarget.Plan -> unslot()
    }
  }

  private fun noteMessage(messageId: String, itemId: String, chars: Int) {
    if (messageId != lastMessageTarget) {
      lastMessageTarget = messageId
      lastMessageRow = streamedRowOf(messageId)
    }
    when (val row = lastMessageRow) {
      UNSLOTTED_ROW -> unslot()
      FOLDED_ROW -> Unit
      else -> {
        markDirty(row, NO_ENTRY, itemId)
        window.grew(rows[row].key, chars)
      }
    }
  }

  private fun streamedRowOf(messageId: String): Int {
    var match: Int? = null
    if (!keysFellBack) {
      match = index[AssistantMessageRow.keyFor(messageId)]?.takeIf { rows[it] is AssistantMessageRow }
    } else {
      for (at in 0 until rows.size) {
        val row = rows[at]
        if (row is AssistantMessageRow && row.messageId.value == messageId) {
          if (match != null) return UNSLOTTED_ROW
          match = at
        }
      }
    }
    val folded = messageId in foldedMessages
    return when {
      match == null -> if (folded) FOLDED_ROW else UNSLOTTED_ROW
      folded -> UNSLOTTED_ROW
      else -> match
    }
  }

  private fun takeKey(row: FeedRow, position: Int, released: Map<String, FeedRow>? = null): FeedRow {
    if (index.putIfFree(row.key, position)) return row
    var attempt = 1
    var fallback = row.fallbackKey(attempt)
    while (index.containsKey(fallback)) fallback = row.fallbackKey(++attempt)
    index[fallback] = position
    keysFellBack = true
    return released?.get(fallback)?.takeIf { sameButBlocks(it, row, key = fallback) } ?: row.withKey(fallback)
  }

  private fun noteReasoning(itemId: String) {
    val slot =
      if (itemId == lastItemTarget) lastItemSlot
      else {
        (itemSlots[itemId] ?: if (itemId in foldedItems) ItemSlot.Folded else null).also {
          lastItemTarget = itemId
          lastItemSlot = it
        }
      }
    when (slot) {
      null -> unslot()
      ItemSlot.Folded -> Unit
      is ItemSlot.Row -> markDirty(slot.index, NO_ENTRY, itemId)
      is ItemSlot.Entry -> markDirty(slot.row, slot.entry, itemId)
    }
  }

  fun turn(
    view: ThreadView,
    changes: Changes,
    allFast: Boolean,
    inPlace: Boolean,
    leased: Boolean,
    receipts: Collection<Receipt>,
    label: ThreadLabel?,
    refusals: List<OperationModel>,
    family: ThreadFamily = ThreadFamily.None,
  ): PresentStep {
    if (!leased || trimmed) {
      val freshness = view.freshness
      if (freshness == Freshness.Forbidden || freshness == Freshness.Deleted) {
        return PresentStep.Publish(present(view, receipts, label, refusals, family))
      }
      if (!changes.isEmpty || dirtyCount > 0 || needsDerive || unslotted) {
        stale = true
        clearDirty()
      }
      return PresentStep.Unchanged
    }
    val state = view.state
    val contentPatch = isContentPatch(changes, allFast, state)
    if (inPlace) {
      if (contentPatch && patchesInline(state!!)) {
        if (hasCredit) return patch(view)?.let(PresentStep::Publish) ?: PresentStep.Unchanged
        return PresentStep.Unchanged
      }
      if (!contentPatch) needsDerive = true
      return PresentStep.DeferToPool
    }
    if (needsDerive || !contentPatch) return PresentStep.Publish(present(view, receipts, label, refusals, family))
    var model: ThreadModel? = null
    if (windowMoved) {
      windowMoved = false
      model = applyWindow(view)
    }
    if (dirtyCount > 0 && hasCredit) model = patch(view) ?: model
    if (needsDerive) model = present(view, receipts, label, refusals, family)
    return model?.let(PresentStep::Publish) ?: PresentStep.Unchanged
  }

  private fun isContentPatch(changes: Changes, allFast: Boolean, state: ThreadState?): Boolean =
    (changes == Changes.Content || (changes.isEmpty && !needsDerive)) && allFast && !unslotted && !stale && last != null && state != null &&
      state.timeline === derivedTimeline

  private fun patchesInline(state: ThreadState): Boolean {
    for (at in 0 until dirtyCount) {
      val row = rows[dirtyRows[at]]
      if (row !is AssistantMessageRow) continue
      val key = row.key
      if (!window.isWanted(key)) continue
      val item = state.items[dirtyItems[at]!!] as? TurnItem.AssistantMessage ?: return false
      if (!window.patchesInline(key, item.text, inlineOpenBlockChars, LONG_FENCE_CHARS)) return false
    }
    return true
  }

  private fun patch(view: ThreadView): ThreadModel? {
    val state = view.state ?: return deriveInstead()
    val prior = last ?: return deriveInstead()
    var next = rows
    for (at in 0 until dirtyCount) {
      val position = dirtyRows[at]
      val entryIndex = dirtyEntries[at]
      val itemId = dirtyItems[at]!!
      when (val row = next[position]) {
        is AssistantMessageRow -> {
          val item = state.items[itemId] as? TurnItem.AssistantMessage
          if (item == null) return deriveInstead()
          if (row.text === item.text) continue
          val key = row.key
          val blocks = window.patched(key, item.text, window.isWanted(key))
          next = next.set(position, row.withPatched(item.text, blocks))
          if (window.exceedsCap()) next = window.refit(next, index)
        }
        is ReasoningRow -> {
          val item = state.items[itemId] as? TurnItem.Reasoning
          if (item == null) return deriveInstead()
          if (row.text === item.text) continue
          val preview =
            if (row.text.length >= ReasoningRow.PREVIEW_CHARS && item.text.length >= ReasoningRow.PREVIEW_CHARS) row.preview
            else RowFactory.preview(item.text)
          val summary = if (row.streaming) liveReasoningSummary(row, item) else row.summary
          next = next.set(position, ReasoningRow(row.key, row.foldKey, row.itemId, item.text, preview, row.streaming, summary, row.evidence))
        }
        is WorkGroupRow -> {
          val item = state.items[itemId] as? TurnItem.Reasoning
          val current = row.entries.getOrNull(entryIndex)
          if (item == null || current == null || current.itemId.value != itemId) return deriveInstead()
          val head = thoughtHead(item.text)
          val label = Activity.thoughtLabel(head)
          val detail = if (item.text.isEmpty) null else RowFactory.preview(item.text)
          val summary =
            if (row.live && entryIndex == row.entries.lastIndex) {
              if (label is FeedLabel.Said) label
              else FeedLabels.compact(head.trim()).let { if (it.isEmpty()) Activity.thought(item.streaming) else FeedLabel.Said(it) }
            } else {
              row.summary
            }
          if (label == current.label && detail == current.detail && summary == row.summary) continue
          val updatedEntries = ArrayList<WorkEntry>(row.entries.size)
          for (i in row.entries.indices) {
            updatedEntries.add(if (i == entryIndex) current.copy(label = label, detail = detail) else row.entries[i])
          }
          next = next.set(position, WorkGroupRow(row.key, row.foldKey, summary, row.live, row.failed, updatedEntries))
        }
        else -> return deriveInstead()
      }
    }
    clearDirty()
    if (next === rows) return null
    rows = next
    patches++
    val model = prior.next(rows = next, proof = proofOf(view))
    last = model
    if (unreportedCount == unreported.size) unreported = unreported.copyOf(unreportedCount * 2)
    unreported[unreportedCount++] = model.revision
    return model
  }

  private fun deriveInstead(): ThreadModel? {
    clearDirty()
    needsDerive = true
    return null
  }

  private fun thoughtHead(text: TextChunks): String =
    if (text.length <= Activity.LIVE_THOUGHT_CHARS) text.toString() else text.slice(0, Activity.LIVE_THOUGHT_CHARS)

  private fun liveReasoningSummary(row: ReasoningRow, item: TurnItem.Reasoning): FeedLabel {
    val summary = row.summary
    if (row.text.length >= Activity.LIVE_THOUGHT_CHARS && !(summary is FeedLabel.Thought && summary.count == 1)) return summary
    val thought = Activity.thoughtLabel(thoughtHead(item.text))
    return if (thought is FeedLabel.Said) thought else Activity.thought(item.streaming)
  }

  fun presented(revision: Long) {
    var kept = 0
    for (at in 0 until unreportedCount) if (unreported[at] > revision) unreported[kept++] = unreported[at]
    unreportedCount = kept
  }

  fun resetCredit() {
    unreportedCount = 0
  }

  fun folds(next: Set<String>): Boolean {
    if (next == toggled) return false
    toggled = next
    segVisibleValid = false
    needsDerive = true
    return true
  }

  fun viewport(first: String, last: String, state: ThreadState?): Boolean {
    if (trimmed) {
      trimmed = false
      needsDerive = true
    }
    ensureLookups(state?.items)
    val moved = window.viewport(first, last, index)
    if (moved) windowMoved = true
    return moved
  }

  private fun applyWindow(view: ThreadView): ThreadModel? {
    ensureLookups(view.state?.items)
    val next = window.apply(rows, index, lane)
    return republish(next)
  }

  fun parsed(key: String, source: TextChunks, doc: StreamingMarkdown?, view: ThreadView, leased: Boolean): ThreadModel? {
    if (!leased || trimmed) {
      window.retireParse(key, source)
      return null
    }
    ensureLookups(view.state?.items)
    val next = window.parsed(key, source, doc, rows, index)
    val model = republish(next)
    if (!window.lanePending()) return applyWindow(view) ?: model
    return model
  }

  fun retain(): ThreadModel? {
    retained = true
    if (dirtyCount > 0 || needsDerive || unslotted) stale = true
    val hadLane = window.lanePending()
    val beforeBytes = window.bytes
    val next = window.retain(rows, index)
    windowTrimmed = windowTrimmed || next !== rows || hadLane || window.bytes != beforeBytes
    if (rows.size > RETAIN_DERIVER_MAX_ROWS) deriver = FeedDeriver()
    index = HashMap()
    itemSlots = HashMap()
    foldedMessages = foldedMessagesAlsoShown()
    foldedItems = HashSet()
    segVisibleValid = false
    segVisibleCount = 0
    totalSegmentVisible = 0
    segFoldedMessages = null
    segFoldedItems = null
    derivedTimeline = null
    forgetTargets()
    return republish(next)
  }

  fun trimCaches(): ThreadModel? {
    trimmed = true
    val hadLane = window.lanePending()
    val beforeBytes = window.bytes
    val next = window.clear(rows, index)
    windowTrimmed = windowTrimmed || next !== rows || hadLane || window.bytes != beforeBytes
    deriver = FeedDeriver()
    index = HashMap()
    itemSlots = HashMap()
    foldedItems = HashSet()
    segVisibleValid = false
    segVisibleCount = 0
    totalSegmentVisible = 0
    segFoldedMessages = null
    segFoldedItems = null
    derivedTimeline = null
    forgetTargets()
    return republish(next)
  }

  fun cameToFront() {
    if (!trimmed) return
    trimmed = false
    windowTrimmed = false
    needsDerive = true
  }

  private fun foldedMessagesAlsoShown(): HashSet<String> {
    val kept = HashSet<String>()
    if (foldedMessages.isEmpty()) return kept
    for (at in 0 until rows.size) {
      val row = rows[at]
      if (row is AssistantMessageRow && row.messageId.value in foldedMessages) kept.add(row.messageId.value)
    }
    return kept
  }

  fun leased(state: ThreadState?) {
    retained = false
    window.caps = WindowCaps.Foreground
    resetCredit()
    if (trimmed || stale || last == null) {
      trimmed = false
      needsDerive = true
      windowTrimmed = false
    } else {
      derivedTimeline = state?.timeline
      if (windowTrimmed) {
        windowTrimmed = false
        windowMoved = true
      }
    }
  }

  private fun ensureLookups(items: RecordMap<TurnItem>?) {
    if (rows.isEmpty() || index.isNotEmpty()) return
    index = HashMap(rows.size * 4 / 3 + 1)
    for (at in 0 until rows.size) {
      val row = rows[at]
      index[row.key] = at
      slot(row, at, items)
    }
  }

  private fun slot(row: FeedRow, at: Int, items: RecordMap<TurnItem>?) {
    when (row) {
      is ReasoningRow -> {
        val id = row.itemId.value
        if (id.isNotEmpty() && (items?.get(id) as? TurnItem.Reasoning)?.text === row.text) itemSlots[id] = ItemSlot.Row(at)
      }
      is WorkGroupRow -> row.entries.forEachIndexed { entry, it -> if (it.kind == WorkKind.Reasoning) itemSlots[it.itemId.value] = ItemSlot.Entry(at, entry) }
      else -> Unit
    }
  }

  private fun republish(next: ChunkedList<FeedRow>): ThreadModel? {
    val prior = last ?: return null
    if (next === rows) return null
    rows = next
    return prior.next(rows = next).also { last = it }
  }

  private fun unslot() {
    unslotted = true
  }

  private fun markDirty(row: Int, entry: Int, itemId: String) {
    for (at in 0 until dirtyCount) {
      if (dirtyRows[at] == row && dirtyEntries[at] == entry) {
        dirtyItems[at] = itemId
        return
      }
    }
    if (dirtyCount == dirtyRows.size) {
      dirtyRows = dirtyRows.copyOf(dirtyCount * 2)
      dirtyEntries = dirtyEntries.copyOf(dirtyCount * 2)
      dirtyItems = dirtyItems.copyOf(dirtyCount * 2)
    }
    dirtyRows[dirtyCount] = row
    dirtyEntries[dirtyCount] = entry
    dirtyItems[dirtyCount] = itemId
    dirtyCount++
  }

  private fun clearDirty() {
    for (at in 0 until dirtyCount) dirtyItems[at] = null
    dirtyCount = 0
    unslotted = false
  }

  private fun forgetTargets() {
    lastMessageTarget = null
    lastMessageRow = UNSLOTTED_ROW
    lastItemTarget = null
    lastItemSlot = null
    clearDirty()
  }

  fun present(view: ThreadView, receipts: Collection<Receipt>, label: ThreadLabel?, refusals: List<OperationModel>, family: ThreadFamily = ThreadFamily.None): ThreadModel {
    derives++
    needsDerive = false
    stale = false
    windowMoved = false
    windowTrimmed = false
    forgetTargets()
    val state = view.state
    val status = status(view.freshness, state)
    val shows = state != null && status != ThreadStatus.Forbidden && status != ThreadStatus.Deleted
    derivedTimeline = if (shows) state!!.timeline else null
    val blocked = status == ThreadStatus.Forbidden || status == ThreadStatus.Deleted
    val paused = if (shows) runs(state!!).paused else emptySet()
    val pending = pending(if (blocked) null else state, receipts, blocked, paused)
    if (!shows) {
      segVisibleValid = false
      segVisibleCount = 0
      totalSegmentVisible = 0
      segFoldedMessages = null
      segFoldedItems = null
      place(pending.rows, null)
    } else {
      val delta = deriver.deriveIncremental(state!!)
      val segments = delta.segments
      val canTail =
        segVisibleValid && !keysFellBack && rows.isNotEmpty() && index.isNotEmpty() &&
          delta.firstModifiedSegment > 0 && delta.firstModifiedSegment <= segVisibleCount
      if (canTail) {
        val fromSeg = delta.firstModifiedSegment
        var tailStart = totalSegmentVisible
        for (i in fromSeg until segVisibleCount) {
          tailStart -= segVisibleCounts[i]
          segFoldedMessages?.remove(i)?.forEach { foldedMessages.remove(it) }
          segFoldedItems?.remove(i)?.forEach { foldedItems.remove(it) }
        }
        ensureSegVisibleCapacity(segments.size)
        val tailRows = ArrayList<FeedRow>(16)
        var addedVisible = 0
        for (i in fromSeg until segments.size) {
          val count = visibleForSegment(i, segments[i].rows, tailRows)
          segVisibleCounts[i] = count
          addedVisible += count
        }
        segVisibleCount = segments.size
        totalSegmentVisible = tailStart + addedVisible
        delta.thinkingRow?.let(tailRows::add)
        if (pending.rows.isNotEmpty()) tailRows.addAll(pending.rows)
        pendingThinking(delta.thinkingRow, pending.rows, state)?.let(tailRows::add)
        placeTail(tailStart, tailRows, state)
        if (keysFellBack) segVisibleValid = false
      } else {
        foldedMessages.clear()
        foldedItems.clear()
        segFoldedMessages?.clear()
        segFoldedItems?.clear()
        ensureSegVisibleCapacity(segments.size)
        val timeline = ArrayList<FeedRow>(maxOf(rows.size, segments.size) + 8)
        for (i in segments.indices) {
          segVisibleCounts[i] = visibleForSegment(i, segments[i].rows, timeline)
        }
        segVisibleCount = segments.size
        totalSegmentVisible = timeline.size
        delta.thinkingRow?.let(timeline::add)
        if (pending.rows.isNotEmpty()) timeline.addAll(pending.rows)
        pendingThinking(delta.thinkingRow, pending.rows, state)?.let(timeline::add)
        place(timeline, state)
        segVisibleValid = !keysFellBack && rows.isNotEmpty()
      }
    }
    window.rebuilt()
    rows = window.apply(rows, index, lane)
    val outcomes = view.controls
    val controls = if (blocked) NO_CONTROLS else controls(receipts, outcomes)
    val current = status == ThreadStatus.Current
    val requests = if (shows) cards.derive(state!!, current) { controls.byRequest[it.value] } else emptyList()
    val stop = if (shows) stop(state!!, controls.byRun, family.leftRunning) else null
    val running = if (shows) running(state!!, family.leftRunning) else emptyList()
    val queue = if (shows) queue(state!!, controls, stop) else QueueModel.EMPTY
    val homed = HashSet<OperationId>()
    for (card in requests) card.operation?.let { homed.add(it.id) }
    stop?.operation?.let { homed.add(it.id) }
    if (queue.held) queue.resume?.let { homed.add(it.id) }
    for (message in queue.messages) message.operation?.let { homed.add(it.id) }
    val operations = ArrayList<OperationModel>(refusals)
    operations.addAll(pending.others)
    for (operation in controls.all) if (operation.id !in homed && operation.id !in controls.settled) operations.add(operation)
    val model =
      ThreadModel(
        revision = 0,
        status = status,
        header = if (blocked) NO_HEADER else header(state, label, family),
        rows = rows,
        older = if (shows) older(state) else OlderHistory.None,
        stop = stop,
        running = running,
        requests = requests,
        composer = if (family.takesMessages) composer(status, state, paused, stop, requests) else UNAVAILABLE,
        operations = operations,
        queue = queue,
        setup = if (shows) runs(state!!).setup(state) else null,
        owner = owner,
        proof = proofOf(view),
        confirmedSession = view.confirmedSession,
        pendingSecret = if (current) deriver.pendingSecret() else null,
      )
    val prior = last
    if (prior != null && same(prior, model)) return prior
    return model.next().also { last = it }
  }

  fun submitting(operation: OperationId, shown: MessageShown) {
    submitting[operation] = shown
    needsDerive = true
  }

  fun submitted(operation: OperationId) {
    if (submitting.remove(operation) != null) needsDerive = true
  }

  fun controlSubmitted(operation: OperationId, command: ControlCommand) {
    submittingControls[operation] = command
    needsDerive = true
  }

  fun controlAnswered(operation: OperationId) {
    if (submittingControls.remove(operation) != null) needsDerive = true
  }

  private class Pending(val rows: List<FeedRow>, val others: List<OperationModel>)

  private class Held(val operation: OperationModel, val shown: MessageShown)

  private fun pending(state: ThreadState?, receipts: Collection<Receipt>, blocked: Boolean, paused: Set<RunId>): Pending {
    var held: ArrayList<Held>? = null
    for (receipt in receipts) {
      val kind = receipt.kind as? OperationKind.Message ?: continue
      submitting.remove(receipt.id)
      val described = Operations.describe(receipt, null) ?: continue
      val operation = if (described.waitingOn == WaitReason.WouldStartPaused) described.copy(startsPaused = paused) else described
      (held ?: ArrayList<Held>().also { held = it }).add(Held(operation, kind.shown))
    }
    for ((id, shown) in submitting) (held ?: ArrayList<Held>().also { held = it }).add(Held(Operations.submitting(id), shown))
    val all = held ?: return NO_PENDING
    all.sortBy { it.shown.createdAtMs }
    val rows = ArrayList<FeedRow>(all.size)
    var others: ArrayList<OperationModel>? = null
    val seen = HashSet<String>()
    for (entry in all) {
      val id = entry.shown.messageId.value
      if (state != null && represented(state, id)) continue
      if (!seen.add(id)) {
        (others ?: ArrayList<OperationModel>().also { others = it }).add(entry.operation.copy(canRetry = false, canDiscard = true))
        continue
      }
      val shown = entry.shown
      val operation = if (blocked) entry.operation.copy(canRetry = false) else entry.operation
      val pending = Delivery.Pending(operation, shown.mode, label(state, shown.mode))
      rows.add(UserMessageRow(null, shown.messageId, shown.text, shown.attachments, shown.createdAtMs, pending))
    }
    return Pending(rows, others ?: emptyList())
  }

  private fun pendingThinking(liveThinking: FeedRow?, pendingRows: List<FeedRow>, state: ThreadState): FeedRow? {
    if (liveThinking != null || pendingRows.isEmpty()) return null
    val hasActiveSend =
      pendingRows.any { row ->
        val pending = (row as? UserMessageRow)?.delivery as? Delivery.Pending ?: return@any false
        pending.operation.phase == OperationPhase.Sending && pending.mode != SendMode.Queue
      }
    if (!hasActiveSend) return null
    var activeRun = false
    state.runs.forEach { run ->
      if (run.status == RunStatus.Preparing || run.status == RunStatus.Running || run.status == RunStatus.Waiting) activeRun = true
    }
    if (activeRun) return null
    return PENDING_THINKING_ROW
  }

  private fun represented(state: ThreadState, messageId: String): Boolean {
    val message = state.messages[messageId] ?: return false
    val run = message.runId ?: return true
    return state.runs[run.value] != null
  }

  private fun label(state: ThreadState?, mode: SendMode): String? {
    if (state == null) return null
    val started = mode.targetRun?.let { state.runs[it.value] } ?: return null
    val text = state.messages[started.userMessageId.value]?.text?.toString() ?: return null
    val line = text.trim().substringBefore('\n').trim()
    return if (line.length <= LABEL_CHARS) line else line.substring(0, LABEL_CHARS).trimEnd()
  }

  private fun proofOf(view: ThreadView): VisitProof? {
    val state = view.state ?: return null
    return if (view.freshness == Freshness.Current && view.source == ViewSource.Live) proof(view.currentOn, state) else null
  }

  private fun same(a: ThreadModel, b: ThreadModel): Boolean =
    a.confirmedSession === b.confirmedSession && a.pendingSecret == b.pendingSecret && a.status == b.status && a.header == b.header && a.rows === b.rows && a.older == b.older && a.stop == b.stop && a.running == b.running && a.requests === b.requests &&
      a.composer == b.composer && a.operations == b.operations && a.queue == b.queue && a.setup == b.setup && sameProof(a.proof, b.proof)

  private fun sameProof(a: VisitProof?, b: VisitProof?): Boolean =
    a === b || (a != null && b != null && a.session == b.session && a.activityAt == b.activityAt && a.completedRun == b.completedRun && a.completedAt == b.completedAt)

  private fun ensureSegVisibleCapacity(size: Int) {
    if (segVisibleCounts.size < size) {
      var cap = maxOf(segVisibleCounts.size, 16)
      while (cap < size) cap = cap shl 1
      segVisibleCounts = segVisibleCounts.copyOf(cap)
    }
  }

  private fun visibleForSegment(segIndex: Int, segRows: List<FeedRow>, out: MutableList<FeedRow>): Int {
    var hiddenSingle: String? = null
    var hiddenSet: HashSet<String>? = null
    var flipped = false
    for (i in segRows.indices) {
      val row = segRows[i]
      if (row !is RunFoldRow) continue
      val flip = row.key in toggled
      flipped = flipped || flip
      if (row.open == flip) {
        if (hiddenSingle == null) hiddenSingle = row.key
        else {
          val set = hiddenSet ?: HashSet<String>(4).also { it.add(hiddenSingle!!); hiddenSet = it }
          set.add(row.key)
        }
      }
    }
    if (hiddenSingle == null && !flipped) {
      out.addAll(segRows)
      return segRows.size
    }
    var added = 0
    for (i in segRows.indices) {
      val row = segRows[i]
      if (row is RunFoldRow && row.key in toggled) {
        out.add(row.flipped())
        added++
        continue
      }
      val fold = row.foldKey
      val isHidden = fold != null && (if (hiddenSet != null) fold in hiddenSet else fold == hiddenSingle)
      if (isHidden) {
        when (row) {
          is AssistantMessageRow -> {
            val id = row.messageId.value
            if (foldedMessages.add(id)) {
              val map = segFoldedMessages ?: HashMap<Int, ArrayList<String>>().also { segFoldedMessages = it }
              map.getOrPut(segIndex) { ArrayList(2) }.add(id)
            }
          }
          is ReasoningRow -> {
            val id = row.itemId.value
            if (id.isNotEmpty() && foldedItems.add(id)) {
              val map = segFoldedItems ?: HashMap<Int, ArrayList<String>>().also { segFoldedItems = it }
              map.getOrPut(segIndex) { ArrayList(2) }.add(id)
            }
          }
          is WorkGroupRow -> {
            for (entry in row.entries) {
              if (entry.kind == WorkKind.Reasoning) {
                val id = entry.itemId.value
                if (foldedItems.add(id)) {
                  val map = segFoldedItems ?: HashMap<Int, ArrayList<String>>().also { segFoldedItems = it }
                  map.getOrPut(segIndex) { ArrayList(2) }.add(id)
                }
              }
            }
          }
          else -> Unit
        }
      } else {
        out.add(row)
        added++
      }
    }
    return added
  }

  private fun placeTail(tailStart: Int, tailRows: List<FeedRow>, state: ThreadState?) {
    val current = rows
    val totalNext = tailStart + tailRows.size
    val shared = minOf(current.size, totalNext)
    var first = tailStart
    while (first < shared && sameRow(current[first], tailRows[first - tailStart])) first++
    if (first == current.size && first == totalNext) return
    val offset = first - tailStart
    var tail: ArrayList<FeedRow>? = null
    for (at in first until totalNext) {
      val row = tailRows[at - tailStart]
      val held = index[row.key]?.let { if (it < current.size) current[it] else null }
      if (held != null && held !== row && sameButBlocks(held, row)) {
        val out = tail ?: ArrayList<FeedRow>(totalNext - first).also { list -> for (copied in offset until at - tailStart) list.add(tailRows[copied]) }
        tail = out
        out.add(held)
      } else {
        tail?.add(row)
      }
    }
    for (at in first until current.size) {
      val row = current[at]
      val key = row.key
      if ((index[key] ?: -1) >= first) index.remove(key)
      when (row) {
        is ReasoningRow -> {
          val id = row.itemId.value
          if (id.isNotEmpty() && (itemSlots[id] as? ItemSlot.Row)?.let { it.index >= first } == true) itemSlots.remove(id)
        }
        is WorkGroupRow -> {
          for (entry in row.entries) {
            if (entry.kind == WorkKind.Reasoning) {
              val id = entry.itemId.value
              if ((itemSlots[id] as? ItemSlot.Entry)?.let { it.row >= first } == true) itemSlots.remove(id)
            }
          }
        }
        else -> Unit
      }
    }
    var placed: List<FeedRow> = tail ?: if (offset == 0) tailRows else tailRows.subList(offset, tailRows.size)
    val items = state?.items
    for (at in placed.indices) {
      val position = first + at
      val row = takeKey(placed[at], position)
      if (row !== placed[at]) {
        val out = tail ?: ArrayList(placed)
        out[at] = row
        tail = out
        placed = out
      }
      slot(row, position, items)
    }
    rows = current.withTail(first, placed)
  }

  private fun sameRow(held: FeedRow, row: FeedRow): Boolean = sameButBlocks(held, row) || (keysFellBack && sameIgnoringKey(held, row))

  private fun place(next: List<FeedRow>, state: ThreadState?) {
    val current = rows
    if (next.isEmpty()) {
      if (current.isEmpty()) return
      index = HashMap()
      itemSlots = HashMap()
      keysFellBack = false
      rows = ChunkedList.empty()
      return
    }
    if (current.isEmpty()) {
      if (index.isEmpty() && next.size > 16) index = HashMap(next.size * 4 / 3 + 1)
      keysFellBack = false
      val items = state?.items
      var renamed: ArrayList<FeedRow>? = null
      for (position in next.indices) {
        val row = takeKey(next[position], position)
        if (row !== next[position]) {
          val out = renamed ?: ArrayList(next)
          out[position] = row
          renamed = out
        }
        slot(row, position, items)
      }
      rows = current.withTail(0, renamed ?: next)
      return
    }
    ensureLookups(state?.items)
    val shared = minOf(current.size, next.size)
    var first = 0
    while (first < shared && sameRow(current[first], next[first])) first++
    if (first == current.size && first == next.size) return
    var tail: ArrayList<FeedRow>? = null
    for (at in first until next.size) {
      val row = next[at]
      val held = index[row.key]?.let { if (it < current.size) current[it] else null }
      if (held != null && held !== row && sameButBlocks(held, row)) {
        val out = tail ?: ArrayList<FeedRow>(next.size - first).also { list -> for (copied in first until at) list.add(next[copied]) }
        tail = out
        out.add(held)
      } else {
        tail?.add(row)
      }
    }
    val released = if (keysFellBack) HashMap<String, FeedRow>() else null
    for (at in first until current.size) {
      val row = current[at]
      val key = row.key
      if ((index[key] ?: -1) >= first) {
        index.remove(key)
        released?.put(key, row)
      }
      when (row) {
        is ReasoningRow -> {
          val id = row.itemId.value
          if (id.isNotEmpty() && (itemSlots[id] as? ItemSlot.Row)?.let { it.index >= first } == true) itemSlots.remove(id)
        }
        is WorkGroupRow -> {
          for (entry in row.entries) {
            if (entry.kind == WorkKind.Reasoning) {
              val id = entry.itemId.value
              if ((itemSlots[id] as? ItemSlot.Entry)?.let { it.row >= first } == true) itemSlots.remove(id)
            }
          }
        }
        else -> Unit
      }
    }
    var placed: List<FeedRow> = tail ?: next.subList(first, next.size)
    val items = state?.items
    for (at in placed.indices) {
      val position = first + at
      val row = takeKey(placed[at], position, released)
      if (row !== placed[at]) {
        val out = tail ?: ArrayList(placed)
        out[at] = row
        tail = out
        placed = out
      }
      slot(row, position, items)
    }
    rows = current.withTail(first, placed)
  }

  private class Controls(
    val all: List<OperationModel>,
    val byRequest: Map<String, OperationModel>,
    val byRun: Map<String, OperationModel>,
    val resume: OperationModel?,
    val byQueuedRun: Map<String, OperationModel>,
    val settled: Set<OperationId>,
    val moves: List<ControlCommand.MoveQueued>,
  )

  private fun controls(receipts: Collection<Receipt>, outcomes: Map<OperationId, ControlOutcome>): Controls {
    if (receipts.isEmpty() && submittingControls.isEmpty()) return NO_CONTROLS
    val all = ArrayList<OperationModel>()
    val byRequest = HashMap<String, OperationModel>()
    val byRun = HashMap<String, OperationModel>()
    var resume: OperationModel? = null
    val byQueuedRun = HashMap<String, OperationModel>()
    var settled: HashSet<OperationId>? = null
    var moves: ArrayList<ControlCommand.MoveQueued>? = null
    fun place(model: OperationModel, command: ControlCommand?) {
      all.add(model)
      when (command) {
        is ControlCommand.Stop -> byRun[command.run.value] = model
        is ControlCommand.Respond -> byRequest[command.request.value] = model
        is ControlCommand.Answer -> byRequest[command.request.value] = model
        is ControlCommand.Dismiss -> byRequest[command.request.value] = model
        is ControlCommand.ResumeQueue -> if (model.phase != OperationPhase.Sent && model.phase != OperationPhase.Over) resume = model
        is ControlCommand.CancelQueued -> byQueuedRun[command.run.value] = model
        is ControlCommand.SendQueued -> if (model.phase != OperationPhase.Sent && model.rejectionCode == null) byQueuedRun[command.run.value] = model
        is ControlCommand.MoveQueued -> {
          if (model.phase != OperationPhase.Sent) byQueuedRun[command.run.value] = model
          if (model.phase.isUnderWay) (moves ?: ArrayList<ControlCommand.MoveQueued>().also { moves = it }).add(command)
        }
        is ControlCommand.EditQueued -> if (model.phase != OperationPhase.Sent) byQueuedRun[command.run.value] = model
        null -> {}
      }
    }
    for (receipt in receipts) {
      val kind = receipt.kind
      if (kind is OperationKind.Message) continue
      submittingControls.remove(receipt.id)
      val model = Operations.describe(receipt, outcomes[receipt.id]) ?: continue
      if (receipt.status == ReceiptStatus.Accepted) (settled ?: HashSet<OperationId>().also { settled = it }).add(model.id)
      place(model, (kind as? OperationKind.Control)?.command)
    }
    for ((id, command) in submittingControls) place(Operations.submitting(id, Operations.kindOf(command)), command)
    return Controls(all, byRequest, byRun, resume, byQueuedRun, settled ?: emptySet(), moves ?: emptyList())
  }

  private fun runs(state: ThreadState): RunSummary = runSummary?.takeIf { it.runs === state.runs } ?: RunSummary(state.runs).also { runSummary = it }

  private fun stop(state: ThreadState, byRun: Map<String, OperationModel>, leftRunning: List<BackgroundTask>): StopControl? {
    val summary = runs(state)
    val run = summary.executing
    if (run == null) {
      val ended = summary.ran?.takeIf { it.status.isTerminal } ?: return null
      if (leftRunning.none { it.kind != BackgroundKind.PullRequestWatch }) return null
      return StopControl(ended.id, null, byRun[ended.id.value]?.takeIf { it.phase != OperationPhase.Over && it.phase != OperationPhase.Sent }, leftBehind = true)
    }
    summary.scanRun(state.items)
    return StopControl(run.id, run.startedAt.msOrNull(), byRun[run.id.value], summary.interruptUnresponsive, summary.interruptRequested)
  }

  private fun running(state: ThreadState, leftRunning: List<BackgroundTask>): List<RunningWork> {
    val summary = runs(state)
    val run = summary.executing
    if (run != null) {
      summary.scanRun(state.items)
      return summary.runWork
    }
    if (leftRunning.isEmpty()) return emptyList()
    return leftRunning.map { task ->
      val kind =
        when (task.kind) {
          BackgroundKind.Command -> RunningKind.Command
          BackgroundKind.Monitor, BackgroundKind.PullRequestWatch -> RunningKind.Watch
          BackgroundKind.Subagent -> RunningKind.Subagent
          BackgroundKind.Task -> RunningKind.Task
        }
      RunningWork(task.id, kind, task.label, null, task.childThread, task.needsUser, task.nativeItemId)
    }
  }

  private fun queue(state: ThreadState, controls: Controls, stop: StopControl?): QueueModel {
    val summary = runs(state)
    val runs = summary.queued
    val into = summary.executing?.id
    val stopping = into != null && stop?.isUnderWay == true
    if (runs.isEmpty()) return if (controls.resume == null) QueueModel.EMPTY else QueueModel(emptyList(), held = false, controls.resume)
    var held = false
    val messages = ArrayList<QueuedMessage>(runs.size)
    for (run in runs) {
      val id = run.userMessageId.value
      val message = state.messages[id]
      if (message?.automatic == true) continue
      held = held || run.queueHeld
      val written = message?.let(MessageAuthors::of)
      val images = message?.attachments.orEmpty().map { AttachmentChip(it.id, it.name, it.mimeType, it.isImage, it.sizeBytes) }
      val model = run.queuedModel?.takeIf { it != state.meta.model && message?.followsThreadModel != true }
      val operation = controls.byQueuedRun[run.id.value]
      val rewritten = (operation?.decision as? DecisionSummary.EditQueued)?.text?.takeIf { operation.phase.isUnderWay }
      messages.add(QueuedMessage(run.id, id, rewritten ?: written?.text.orEmpty(), written?.author, run.queueHeld, operation, images, model))
    }
    for (move in controls.moves) messages.moved(move)
    return QueueModel(messages, held, controls.resume, into, stopping)
  }

  private fun MutableList<QueuedMessage>.moved(move: ControlCommand.MoveQueued) {
    val from = indexOfFirst { it.run == move.run }
    if (from < 0 || (move.before != null && none { it.run == move.before })) return
    val message = removeAt(from)
    val before = indexOfFirst { it.run == move.before }
    if (before < 0) add(message) else add(before, message)
  }

  private val OperationPhase.isUnderWay: Boolean
    get() =
      when (this) {
        OperationPhase.Sending, OperationPhase.Waiting, OperationPhase.Resending, OperationPhase.Checking, OperationPhase.NoReply, OperationPhase.Held -> true
        OperationPhase.Sent, OperationPhase.NotSent, OperationPhase.Rejected, OperationPhase.Over, OperationPhase.Refused -> false
      }

  private fun header(state: ThreadState?, label: ThreadLabel?, family: ThreadFamily): ThreadHeader {
    val meta = state?.meta ?: return listed(label, family)
    return ThreadHeader(
      meta.title, label?.project, meta.providerInstanceId.ifEmpty { null }, meta.model.ifEmpty { null }, family,
      selection = dev.deepu.fast.core.domain.ModelSelection(meta.selectionInstanceId ?: meta.providerInstanceId, meta.model, meta.options),
      activeProviderThreadId = meta.activeProviderThreadId,
      sideChatReady = runs(state).ran != null && meta.lineage.kind != LineageKind.Subagent && meta.lineage.kind != LineageKind.SideChat,
      projectRoot = label?.root, branch = meta.branch, workspace = runs(state).workspace(state.meta), worktreePath = meta.worktreePath, runtime = meta.runtimeMode, plan = meta.interactionMode == InteractionMode.Plan,
    )
  }

  private fun older(state: ThreadState?): OlderHistory {
    val timeline = state?.timeline ?: return OlderHistory.None
    if (timeline.olderCursor == null) return OlderHistory.None
    return when (timeline.olderLoad) {
      LoadState.Idle -> OlderHistory.Available
      LoadState.Loading -> OlderHistory.Loading
      is LoadState.Failed -> OlderHistory.Failed
    }
  }

  private fun composer(status: ThreadStatus, state: ThreadState?, paused: Set<RunId>, stop: StopControl?, requests: List<RequestCard>): ComposerModel {
    if (status == ThreadStatus.Deleted || status == ThreadStatus.Forbidden || status == ThreadStatus.Failed || status == ThreadStatus.Unpaired) return UNAVAILABLE
    if (state == null) return SEND
    val summary = runs(state)
    val executing = summary.executing != null
    val offers =
      when {
        !summary.hasActive -> SENDS
        !executing || stop?.isUnderWay == true -> QUEUES
        else -> STEERS
      }
    if (executing && offers === STEERS && requests.isNotEmpty()) requestComposer(requests, paused)?.let { return it }
    return ComposerModel(offers, paused)
  }

  private fun requestComposer(requests: List<RequestCard>, paused: Set<RunId>): ComposerModel? {
    val asked = requests.filterIsInstance<QuestionCard>().filter { it.shown.request.capability is ResponseCapability.Live && it.operation?.mayHaveLanded != true }
    if (asked.isNotEmpty()) {
      val only = asked.singleOrNull()?.takeIf { requests.size == 1 && it.answerable && it.prompts.singleOrNull()?.let { prompt -> prompt.allowsCustom && !prompt.multiple } == true }
      return if (only == null) ComposerModel(QUEUES, paused) else ComposerModel(ANSWERS, paused, answers = only)
    }
    val declinable = requests.filterIsInstance<ApprovalCard>().filter { card -> card.answerable && card.choices.any { it.kind == ChoiceKind.Decline } }
    return if (declinable.isEmpty()) null else ComposerModel(REDIRECTS, paused, redirects = declinable)
  }

  private fun proof(session: Long, state: ThreadState): VisitProof {
    val run = runs(state).completed
    val held = last?.proof
    if (held != null && held.session == session && held.activityAt == state.activityAt && held.completedRun == run?.id && held.completedAt == (run?.completedAt ?: Timestamp.None)) return held
    return VisitProof(session, state.activityAt, run?.id, run?.completedAt ?: Timestamp.None)
  }

  companion object {
    const val LONG_FENCE_CHARS = 1_024
    private const val RETAIN_DERIVER_MAX_ROWS = 256
    private const val UNSLOTTED_ROW = -1
    private const val NO_ENTRY = -1
    private const val LABEL_CHARS = 60
    private val NO_PENDING = Pending(emptyList(), emptyList())
    private val PENDING_THINKING_ROW = ReasoningRow(FeedDeriver.LIVE_ACTIVITY_ROW_KEY, null, ItemId(""), TextChunks.Empty, "", true, Activity.THINKING)
    private const val FOLDED_ROW = -2

    private fun sameIgnoringKey(held: FeedRow, row: FeedRow): Boolean = sameButBlocks(held, row, key = held.key)

    fun sameButBlocks(held: FeedRow, row: FeedRow, key: String = row.key): Boolean =
      held === row ||
        when (held) {
          is AssistantMessageRow -> row is AssistantMessageRow && held.key == key && held.messageId == row.messageId && held.foldKey == row.foldKey && held.text === row.text && held.streaming == row.streaming && row.blocks == null
          is PlanRow -> row is PlanRow && held.key == key && held.foldKey == row.foldKey && held.itemId == row.itemId && held.text === row.text && held.streaming == row.streaming && row.blocks == null
          is UserMessageRow -> held.delivery is Delivery.Pending && row is UserMessageRow && samePending(held, row, key)
          else -> false
        }
    private fun samePending(held: UserMessageRow, row: UserMessageRow, key: String): Boolean =
      held.key == key && held.foldKey == row.foldKey && held.messageId == row.messageId && held.text == row.text && held.attachments == row.attachments &&
        held.sentAtEpochMs == row.sentAtEpochMs && held.delivery == row.delivery

    private fun ThreadModel.next(rows: List<FeedRow> = this.rows, proof: VisitProof? = this.proof) =
      ThreadModel(Revisions.next(), status, header, rows, older, stop, running, requests, composer, operations, queue, setup, owner, proof, confirmedSession, pendingSecret)

    private val NO_CONTROLS = Controls(emptyList(), emptyMap(), emptyMap(), null, emptyMap(), emptySet(), emptyList())
    private val NO_HEADER = ThreadHeader("", null, null, null)
    private val SEND = ComposerModel(SendOffer.Send)
    private val SENDS = listOf(SendOffer.Send)
    private val STEERS = listOf(SendOffer.Steer, SendOffer.Queue)
    private val QUEUES = listOf(SendOffer.Queue)
    private val ANSWERS = listOf(SendOffer.Answer, SendOffer.Queue)
    private val REDIRECTS = listOf(SendOffer.Redirect, SendOffer.Queue)
    private val UNAVAILABLE = ComposerModel(SendOffer.Unavailable)

    fun ended(prior: ThreadModel): ThreadModel =
      ThreadModel(Revisions.next(), ThreadStatus.Unpaired, prior.header, prior.rows, OlderHistory.None, null, emptyList(), emptyList(), UNAVAILABLE, emptyList(), QueueModel.EMPTY, null, prior.owner, null)

    private fun listed(label: ThreadLabel?, family: ThreadFamily) = ThreadHeader(label?.title.orEmpty(), label?.project, null, null, family, projectRoot = label?.root)

    fun unbound(status: ThreadStatus): ThreadModel =
      ThreadModel(Revisions.next(), status, NO_HEADER, emptyList(), OlderHistory.None, null, emptyList(), emptyList(), UNAVAILABLE, emptyList(), QueueModel.EMPTY, null, Any(), null)

    fun opening(owner: Any, label: ThreadLabel?, family: ThreadFamily): ThreadModel =
      ThreadModel(0, ThreadStatus.Opening, listed(label, family), emptyList(), OlderHistory.None, null, emptyList(), emptyList(), SEND, emptyList(), QueueModel.EMPTY, null, owner, null)

    fun status(freshness: Freshness, state: ThreadState?): ThreadStatus =
      when (freshness) {
        Freshness.Current -> ThreadStatus.Current
        Freshness.Syncing -> if (state == null) ThreadStatus.Opening else ThreadStatus.Syncing
        Freshness.Deleted -> ThreadStatus.Deleted
        Freshness.Forbidden -> ThreadStatus.Forbidden
        is Freshness.Failed -> ThreadStatus.Failed
        is Freshness.Stale ->
          when (freshness.reason) {
            StaleReason.Paused -> ThreadStatus.Paused
            StaleReason.Offline -> ThreadStatus.Offline
            StaleReason.Retrying -> ThreadStatus.Retrying
            StaleReason.Diverged -> ThreadStatus.Recovering
          }
      }
  }
}

private fun HashMap<String, Int>.putIfFree(key: String, position: Int): Boolean {
  val holder = put(key, position) ?: return true
  put(key, holder)
  return false
}

private fun RunFoldRow.flipped(): RunFoldRow = RunFoldRow(key, foldKey, runId, kind, startedAtEpochMs, endedAtEpochMs, hiddenRowCount, agentCount, !open)
