package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.DividerKind
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.WorkGroupRow

internal class Slot(val ref: ItemRef, val item: TurnItem) {
  var index = -1

  val itemId: ItemId
    get() = ref.item

  private var cachedKey: String? = null
  val key: String
    get() = cachedKey ?: "${wire(ref.visibility)}:${ref.source.value}:${ref.item.value}".also { cachedKey = it }
  internal val hasCachedKey: Boolean
    get() = cachedKey != null
  private var cachedActivity: Activity? = null
  val activity: Activity
    get() = cachedActivity ?: ActivityFactory.create(key, itemId, item, ref.source).also { cachedActivity = it }

  private companion object {
    fun wire(visibility: Visibility): String =
      when (visibility) {
        Visibility.Local -> "local"
        Visibility.Inherited -> "inherited"
        Visibility.Synthetic -> "synthetic"
        Visibility.Unknown -> "unknown"
      }
  }
}

internal class DerivedSegment(val slots: List<Slot>, val context: SegmentContext, val rows: List<FeedRow>) {
  val key: String
    get() = slots[0].key
}

internal class DeriveDelta(
  val segments: List<DerivedSegment>,
  val firstModifiedSegment: Int,
  val thinkingRow: FeedRow?,
)

internal class FeedDeriver {
  private val rows = RowFactory()
  private var slots = ArrayList<Slot>()
  private var slotByItem = HashMap<String, Slot>()
  private var heldItems: RecordMap<TurnItem>? = null
  private var heldInherited: RecordMap<TurnItem>? = null
  private var heldPages: List<Page> = emptyList()
  private var heldRuns: RecordMap<Run>? = null
  private var cachedLatestRun: Run? = null
  private var everyRefHadAnItem = false
  private var sharedIds = false
  private var firstChanged = 0
  private var secretSlotCount = 0
  private var shapeChangedBeforePrev = true
  private var boundsValidForSize = -1
  private var boundsPrefixSegs = 0
  private var runFirst = HashMap<String, Int>()
  private var runLast = HashMap<String, Int>()
  private var segments = ArrayList<DerivedSegment>()
  private var lastHasLatestRun = false
  private var lastLatestSegment = -1
  private var lastLatestRun: LatestRun? = null
  private var lastWorkingSince: Long? = null
  private var thinkingRow: FeedRow? = null
  private var bounds = IntArray(0)
  private var latestRunId: RunId? = null
  private var latestIndex = -1
  private var cachedHeapBytes = -1L

  internal fun heapBytes(): Long {
    if (cachedHeapBytes >= 0L) return cachedHeapBytes
    if (slots.isEmpty() && segments.isEmpty() && slotByItem.isEmpty()) {
      cachedHeapBytes = 0L
      return 0L
    }
    var keyed = 0L
    for (i in slots.indices) if (slots[i].hasCachedKey) keyed++
    var segBytes = 0L
    for (i in segments.indices) {
      val s = segments[i]
      segBytes += 24L + 24L + 16L + s.slots.size * 4L + 24L + 16L + s.rows.size * 4L
    }
    val bytes =
      slots.size * (32L + 32L + 4L) +
        keyed * 64L +
        hashMapBytes(slotByItem.size, valueBoxed = false) +
        hashMapBytes(runFirst.size, valueBoxed = true) +
        hashMapBytes(runLast.size, valueBoxed = true) +
        segBytes +
        bounds.size * 4L + 16L
    cachedHeapBytes = bytes
    return bytes
  }

  private fun hashMapBytes(size: Int, valueBoxed: Boolean): Long {
    if (size == 0) return 0L
    var cap = 16L
    while (cap * 3 < size * 4) cap = cap shl 1
    return 48L + cap * 4L + size * (32L + if (valueBoxed) 16L else 0L)
  }

  fun pendingSecret() =
    if (secretSlotCount <= 0) null
    else {
      slots.firstNotNullOfOrNull { slot ->
        (slot.item as? TurnItem.SecretRequest)?.request?.takeIf {
          it.answerable && slot.ref.isLocal && it.threadId == slot.ref.source && it.itemId == slot.itemId
        }
      }
    }

  fun derive(state: ThreadState): List<FeedRow> {
    val delta = deriveIncremental(state)
    var total = if (delta.thinkingRow != null) 1 else 0
    for (i in delta.segments.indices) total += delta.segments[i].rows.size
    val output = ArrayList<FeedRow>(total)
    for (i in delta.segments.indices) output.addAll(delta.segments[i].rows)
    delta.thinkingRow?.let(output::add)
    return output
  }

  internal fun deriveIncremental(state: ThreadState): DeriveDelta {
    val current = slotsOf(state)
    val latest = latestRunOf(state)
    val latestRun = latest?.let { LatestRun(it.id, it.status, it.startedAt.msOrNull(), it.completedAt.msOrNull()) }
    val workingSince = if (latest != null && latestRun?.unsettled == true) latest.startedAt.msOrNull() ?: latest.requestedAt.msOrNull() else null
    val segmentStarts = boundsFor(current, latestRun?.runId)

    val newLatestSegment = if (latestIndex < 0 || segmentStarts.isEmpty()) -1 else segmentOf(segmentStarts, latestIndex)
    val firstChangedSeg = if (firstChanged >= current.size || segmentStarts.isEmpty()) segmentStarts.size else segmentOf(segmentStarts, firstChanged)
    val hasLatest = latestRun != null
    val priorSize = segments.size
    val stableEnd =
      if (priorSize > 0 && boundsPrefixSegs > 0 && hasLatest == lastHasLatestRun) {
        var stable = minOf(boundsPrefixSegs, firstChangedSeg, priorSize, segmentStarts.size)
        if (segmentStarts.size != priorSize) stable = minOf(stable, priorSize - 1)
        if (lastLatestSegment >= 0 && lastLatestSegment != newLatestSegment) stable = minOf(stable, lastLatestSegment)
        if (newLatestSegment >= 0 && (newLatestSegment != lastLatestSegment || latestRun != lastLatestRun || workingSince != lastWorkingSince)) {
          stable = minOf(stable, newLatestSegment)
        }
        stable.coerceAtLeast(0)
      } else {
        0
      }

    val elsewhere = SegmentContext(null, hasLatest, null, false)
    var firstModified = segmentStarts.size
    if (stableEnd == 0) {
      val prior = segments
      var byKey: HashMap<String, DerivedSegment>? = null
      var priorRowMap: HashMap<String, FeedRow>? = null
      val fallbackPrior: (() -> Map<String, FeedRow>)? =
        if (prior.isEmpty()) null
        else {
          {
            priorRowMap
              ?: HashMap<String, FeedRow>(current.size * 4 / 3 + 1).also { map ->
                for (segment in prior) for (row in segment.rows) map[row.key] = row
                priorRowMap = map
              }
          }
        }
      val next = ArrayList<DerivedSegment>(segmentStarts.size)
      for (index in segmentStarts.indices) {
        val start = segmentStarts[index]
        val end = if (index + 1 < segmentStarts.size) segmentStarts[index + 1] else current.size
        val contains = index == newLatestSegment
        val firstSlotKey = current[start].key
        val positional = prior.getOrNull(index)
        val cached =
          if (positional != null && positional.key == firstSlotKey) {
            positional
          } else if (prior.isEmpty()) {
            null
          } else {
            val map = byKey ?: HashMap<String, DerivedSegment>(prior.size * 2).also { map -> for (segment in prior) map[segment.key] = segment }
            byKey = map
            map[firstSlotKey]
          }
        val isLast = index == segmentStarts.size - 1
        val context = if (contains || isLast) SegmentContext(if (contains) latestRun else null, hasLatest && !contains, if (contains) workingSince else null, isLast) else elsewhere
        val unchanged = cached != null && cached.context == context && (if (end <= firstChanged) cached.slots.size == end - start else sameRange(cached.slots, current, start, end))
        val result = if (unchanged) cached!! else rederive(state.messages, current, start, end, context, cached, fallbackPrior)
        if (firstModified == segmentStarts.size && (positional == null || positional !== result)) firstModified = index
        next.add(result)
      }
      if (priorSize > segmentStarts.size && segmentStarts.size < firstModified) firstModified = segmentStarts.size
      segments = next
    } else {
      val prior = segments
      var byKey: HashMap<String, DerivedSegment>? = null
      var priorRowMap: HashMap<String, FeedRow>? = null
      val fallbackPrior: (() -> Map<String, FeedRow>) = {
        priorRowMap
          ?: HashMap<String, FeedRow>(current.size * 4 / 3 + 1).also { map ->
            for (segment in prior) for (row in segment.rows) map[row.key] = row
            priorRowMap = map
          }
      }
      for (index in stableEnd until segmentStarts.size) {
        val start = segmentStarts[index]
        val end = if (index + 1 < segmentStarts.size) segmentStarts[index + 1] else current.size
        val contains = index == newLatestSegment
        val firstSlotKey = current[start].key
        val positional = prior.getOrNull(index)
        val cached =
          if (positional != null && positional.key == firstSlotKey) {
            positional
          } else {
            val map = byKey ?: HashMap<String, DerivedSegment>(prior.size * 2).also { map -> for (segment in prior) map[segment.key] = segment }
            byKey = map
            map[firstSlotKey]
          }
        val isLast = index == segmentStarts.size - 1
        val context = if (contains || isLast) SegmentContext(if (contains) latestRun else null, hasLatest && !contains, if (contains) workingSince else null, isLast) else elsewhere
        val unchanged = cached != null && cached.context == context && (if (end <= firstChanged) cached.slots.size == end - start else sameRange(cached.slots, current, start, end))
        val result = if (unchanged) cached!! else rederive(state.messages, current, start, end, context, cached, fallbackPrior)
        if (index < segments.size) {
          if (segments[index] !== result) {
            segments[index] = result
            if (index < firstModified) firstModified = index
          }
        } else {
          segments.add(result)
          if (index < firstModified) firstModified = index
        }
      }
      if (segments.size > segmentStarts.size) {
        if (segmentStarts.size < firstModified) firstModified = segmentStarts.size
        while (segments.size > segmentStarts.size) segments.removeAt(segments.size - 1)
      }
    }

    lastHasLatestRun = hasLatest
    lastLatestSegment = newLatestSegment
    lastLatestRun = latestRun
    lastWorkingSince = workingSince
    cachedHeapBytes = -1L

    val compacting =
      if (newLatestSegment in segments.indices) {
        segments[newLatestSegment].rows.any { it is DividerRow && it.kind == DividerKind.Compaction && it.active }
      } else {
        false
      }
    var lastRow: FeedRow? = null
    for (i in segments.size - 1 downTo 0) {
      val segRows = segments[i].rows
      if (segRows.isNotEmpty()) {
        lastRow = segRows[segRows.size - 1]
        break
      }
    }
    val liveThinking = thinking(lastRow, current, latestRun, workingSince, compacting)
    return DeriveDelta(segments, firstModified, liveThinking)
  }

  private fun segmentOf(starts: IntArray, slotIndex: Int): Int {
    var lo = 0
    var hi = starts.size - 1
    while (lo < hi) {
      val mid = (lo + hi + 1) ushr 1
      if (starts[mid] <= slotIndex) lo = mid else hi = mid - 1
    }
    return lo
  }

  private fun slotsOf(state: ThreadState): List<Slot> {
    val pages = state.timeline.pages
    var totalRefs = 0
    for (page in pages) totalRefs += page.size
    if (slotByItem.isEmpty() && totalRefs > 16) slotByItem = HashMap(totalRefs * 4 / 3 + 1)
    val prevSize = slots.size
    val shared = sharedRefs(state, pages)
    shapeChangedBeforePrev = shared < prevSize
    var previousForLookup: List<Slot> = slots
    val next: ArrayList<Slot>
    if (shared > 0) {
      next = slots
      if (shared < next.size) {
        for (i in next.size - 1 downTo shared) {
          if (next.removeAt(i).item is TurnItem.SecretRequest) secretSlotCount--
        }
      }
      firstChanged = shared
      if (!refresh(state, next, shared)) {
        previousForLookup = ArrayList(next)
        next.clear()
        secretSlotCount = 0
        firstChanged = 0
        shapeChangedBeforePrev = true
        boundsValidForSize = -1
      }
    } else {
      previousForLookup = slots
      next = ArrayList(maxOf(prevSize + 8, totalRefs))
      secretSlotCount = 0
      firstChanged = 0
      shapeChangedBeforePrev = true
      boundsValidForSize = -1
    }
    var complete = true
    var position = 0
    for (page in pages) {
      val refs = page.refs
      if (position + refs.size <= next.size) {
        position += refs.size
        continue
      }
      for (at in (next.size - position).coerceAtLeast(0) until refs.size) {
        val ref = refs[at]
        val item = state.item(ref)
        if (item == null) {
          complete = false
          continue
        }
        val slot = slotFor(ref, item, next, previousForLookup)
        if (slot.item is TurnItem.SecretRequest) secretSlotCount++
        next.add(slot)
      }
      position += refs.size
    }
    if (slotByItem.size > next.size * 2 + 64) {
      slotByItem.clear()
      for (slot in next) slotByItem[slot.itemId.value] = slot
    }
    heldItems = state.items
    heldInherited = state.deps.inherited
    heldPages = pages
    everyRefHadAnItem = complete
    slots = next
    return next
  }

  private fun refresh(state: ThreadState, next: ArrayList<Slot>, shared: Int): Boolean {
    var intact = true
    val known =
      state.items.forEachPutSince(heldItems!!) { id ->
        val slot = slotByItem[id]
        if (!intact || slot == null || slot.index >= shared) return@forEachPutSince
        if (next[slot.index] !== slot) {
          intact = false
          return@forEachPutSince
        }
        val item = state.item(slot.ref)
        if (item == null) {
          intact = false
        } else if (item !== slot.item) {
          if (slot.item is TurnItem.SecretRequest) secretSlotCount--
          if (item is TurnItem.SecretRequest) secretSlotCount++
          if (slot.item.header.runId != item.header.runId || (slot.item is TurnItem.UserMessage) != (item is TurnItem.UserMessage)) {
            shapeChangedBeforePrev = true
          }
          next[slot.index] = Slot(slot.ref, item).also { it.index = slot.index; slotByItem[id] = it }
          if (slot.index < firstChanged) firstChanged = slot.index
        }
      }
    if (known) return intact
    if (!intact) return false
    for (i in 0 until shared) {
      val slot = next[i]
      val item = state.item(slot.ref) ?: return false
      if (!sameItem(slot.item, item)) {
        if (slot.item is TurnItem.SecretRequest) secretSlotCount--
        if (item is TurnItem.SecretRequest) secretSlotCount++
        if (slot.item.header.runId != item.header.runId || (slot.item is TurnItem.UserMessage) != (item is TurnItem.UserMessage)) {
          shapeChangedBeforePrev = true
        }
        next[i] = Slot(slot.ref, item).also { it.index = i; slotByItem[slot.itemId.value] = it }
        if (i < firstChanged) firstChanged = i
      }
    }
    return true
  }

  private fun sharedRefs(state: ThreadState, pages: List<Page>): Int {
    if (!everyRefHadAnItem || sharedIds || heldItems == null || state.deps.inherited !== heldInherited) return 0
    val held = heldPages
    var shared = 0
    for (index in pages.indices) {
      val page = pages[index]
      val before = held.getOrNull(index) ?: return shared
      if (page === before) {
        shared += page.size
        continue
      }
      return shared + page.sharedPrefix(before)
    }
    return shared
  }

  private fun slotFor(ref: ItemRef, item: TurnItem, next: List<Slot>, previous: List<Slot>): Slot {
    val index = next.size
    val id = ref.item.value
    val positional = if (index < previous.size) previous[index] else null
    val known = slotByItem[id]
    val slot =
      when {
        positional != null && positional.ref == ref && sameItem(positional.item, item) -> positional
        known != null && known.ref == ref && sameItem(known.item, item) -> known
        else -> Slot(ref, item)
      }
    if (known !== slot) {
      if (known != null && known.index in 0 until index && next[known.index] === known) sharedIds = true
      slotByItem[id] = slot
    }
    slot.index = index
    return slot
  }

  private fun sameItem(prior: TurnItem, current: TurnItem): Boolean {
    if (prior === current) return true
    if (isStreaming(prior) || isStreaming(current)) return false
    return prior == current
  }

  private fun isStreaming(item: TurnItem): Boolean =
    when (item) {
      is TurnItem.AssistantMessage -> item.streaming
      is TurnItem.Reasoning -> item.streaming
      is TurnItem.ProposedPlan -> item.streaming
      else -> false
    }

  private fun latestRunOf(state: ThreadState): Run? {
    if (state.runs === heldRuns) return cachedLatestRun
    var best: Run? = null
    state.runs.forEach { run -> if (best == null || run.ordinal > best!!.ordinal) best = run }
    heldRuns = state.runs
    cachedLatestRun = best
    return best
  }

  private fun rederive(
    messages: RecordMap<Message>,
    current: List<Slot>,
    start: Int,
    end: Int,
    context: SegmentContext,
    cached: DerivedSegment?,
    fallbackPrior: (() -> Map<String, FeedRow>)?,
  ): DerivedSegment {
    val slice = ArrayList<Slot>(end - start)
    for (i in start until end) slice.add(current[i])
    rows.begin(cached?.rows, if (cached == null) fallbackPrior else null)
    val derived =
      try {
        SegmentDeriver(slice, context, rows, messages).derive()
      } finally {
        rows.end()
      }
    return DerivedSegment(slice, context, derived)
  }

  private fun boundsFor(current: List<Slot>, runId: RunId?): IntArray {
    var rebuilt = false
    if (!shapeChangedBeforePrev && boundsValidForSize == current.size) {
      boundsPrefixSegs = bounds.size
    } else if (!shapeChangedBeforePrev && boundsValidForSize > 0 && current.size > boundsValidForSize && extendBoundsFrom(current, boundsValidForSize)) {
      boundsValidForSize = current.size
      rebuilt = true
    } else {
      bounds = segmentBounds(current)
      boundsValidForSize = current.size
      boundsPrefixSegs = 0
      rebuilt = true
    }
    if (rebuilt || runId != latestRunId || (runId != null && latestIndex < 0)) {
      latestRunId = runId
      latestIndex = if (runId == null) -1 else runFirst[runId.value] ?: -1
    }
    return bounds
  }

  private fun extendBoundsFrom(current: List<Slot>, prevSize: Int): Boolean {
    val heldBounds = bounds
    if (prevSize <= 0 || heldBounds.isEmpty() || current.size <= prevSize) return false
    val lastStart = heldBounds[heldBounds.size - 1]
    for (index in prevSize until current.size) {
      val runId = current[index].item.header.runId?.value ?: continue
      val first = runFirst[runId] ?: continue
      if (first < lastStart) return false
    }
    for (index in prevSize until current.size) {
      val runId = current[index].item.header.runId?.value ?: continue
      if (runId !in runFirst) runFirst[runId] = index
      runLast[runId] = index
    }
    var cuts: ArrayList<Int>? = null
    var reach = -1
    for (index in lastStart until current.size) {
      val slot = current[index]
      if (index > lastStart && reach < index && slot.item is TurnItem.UserMessage) (cuts ?: ArrayList<Int>().also { cuts = it }).add(index)
      val runId = slot.item.header.runId?.value ?: continue
      reach = maxOf(reach, runLast.getValue(runId))
    }
    boundsPrefixSegs = heldBounds.size - 1
    val added = cuts ?: return true
    bounds = heldBounds.copyOf(heldBounds.size + added.size).also { for (i in added.indices) it[heldBounds.size + i] = added[i] }
    return true
  }

  private fun segmentBounds(slots: List<Slot>): IntArray {
    if (slots.isEmpty()) {
      runFirst.clear()
      runLast.clear()
      return IntArray(0)
    }
    if (runFirst.isEmpty() && slots.size > 32) {
      val cap = slots.size * 2 / 3 + 1
      runFirst = HashMap(cap)
      runLast = HashMap(cap)
    } else {
      runFirst.clear()
      runLast.clear()
    }
    val first = runFirst
    val last = runLast
    for (index in slots.indices) {
      val runId = slots[index].item.header.runId?.value ?: continue
      if (runId !in first) first[runId] = index
      last[runId] = index
    }
    val cover = IntArray(slots.size + 1)
    for ((runId, start) in first) {
      val end = last.getValue(runId)
      if (start < end) {
        cover[start + 1]++
        cover[end + 1]--
      }
    }
    val starts = ArrayList<Int>()
    starts.add(0)
    var crossing = 0
    for (index in slots.indices) {
      crossing += cover[index]
      if (index > 0 && crossing == 0 && slots[index].item is TurnItem.UserMessage) starts.add(index)
    }
    return starts.toIntArray()
  }

  private fun sameRange(left: List<Slot>, right: List<Slot>, start: Int, end: Int): Boolean {
    if (left.size != end - start) return false
    for (i in left.indices) if (left[i] !== right[start + i]) return false
    return true
  }

  private fun thinking(last: FeedRow?, slots: List<Slot>, latestRun: LatestRun?, workingSince: Long?, compacting: Boolean): FeedRow? {
    val activeRunId = latestRun?.takeIf { it.unsettled }?.runId ?: return null
    if (workingSince == null || latestRun.status == dev.deepu.fast.core.domain.RunStatus.Preparing || compacting) return null
    if ((last is AssistantMessageRow && last.streaming) || (last is WorkGroupRow && last.entries.any { it.live }) || (last is ReasoningRow && last.streaming)) return null
    var waitingOn = 0
    for (index in slots.indices.reversed()) {
      val item = slots[index].item
      if (item is TurnItem.AssistantMessage && !item.streaming && item.header.runId == activeRunId) continue
      if (item !is TurnItem.Subagent || item.header.runId != activeRunId) break
      if (item.header.status.isActive) waitingOn++
    }
    if (waitingOn > 0 && last is SubagentRow && last.status == SubagentStatus.Working) return null
    val label = if (waitingOn > 0) FeedLabel.WaitingOn(waitingOn) else Activity.THINKING
    val prior = thinkingRow
    val row =
      if (prior is ReasoningRow && prior.summary == label) prior
      else rows.finalize(rows.reasoning(LIVE_ACTIVITY_ROW_KEY, ItemId(""), TextChunks.Empty, true, label))
    thinkingRow = row
    return row
  }

  companion object {
    const val LIVE_ACTIVITY_ROW_KEY = "activity:live"
  }
}

internal fun wireType(item: TurnItem): String =
  when (item) {
    is TurnItem.Notification -> "notification"
    is TurnItem.UserMessage -> "user_message"
    is TurnItem.AssistantMessage -> "assistant_message"
    is TurnItem.Reasoning -> "reasoning"
    is TurnItem.ProposedPlan -> "proposed_plan"
    is TurnItem.TodoList -> "todo_list"
    is TurnItem.UserInputRequest -> "user_input_request"
    is TurnItem.FileChange -> "file_change"
    is TurnItem.CommandExecution -> "command_execution"
    is TurnItem.FileSearch -> "file_search"
    is TurnItem.WebSearch -> "web_search"
    is TurnItem.ApprovalRequest -> "approval_request"
    is TurnItem.Checkpoint -> "checkpoint"
    is TurnItem.RunInterruptRequest -> "run_interrupt_request"
    is TurnItem.RunInterruptResult -> "run_interrupt_result"
    is TurnItem.SystemNotice -> "system_notice"
    is TurnItem.Error -> "error"
    is TurnItem.Compaction -> "compaction"
    is TurnItem.Handoff -> "handoff"
    is TurnItem.Fork -> "fork"
    is TurnItem.ThreadCreated -> "thread_created"
    is TurnItem.SecretRequest -> "secret_request"
    is TurnItem.LinkRequest -> "link_request"
    is TurnItem.FeedbackRequest -> "feedback_request"
    is TurnItem.HandoffRequest -> "handoff_request"
    is TurnItem.Subagent -> "subagent"
    is TurnItem.DynamicTool -> "dynamic_tool"
    is TurnItem.Unknown -> item.type
  }
