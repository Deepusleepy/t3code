package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import kotlinx.serialization.json.JsonObject

internal class Slot(
  val json: JsonObject,
  val visibility: String,
  val sourceThreadId: ThreadId,
  val itemId: ItemId,
  val item: TurnItem,
) {
  val key: String = "$visibility:${sourceThreadId.value}:${itemId.value}"
  val activity: Activity by lazy(LazyThreadSafetyMode.NONE) { ActivityFactory.create(key, itemId, item) }
}

private class SegmentResult(val slots: List<Slot>, val context: SegmentContext, val rows: List<FeedRow>) {
  val key: String
    get() = slots[0].key
}

/**
 * Derives render-ready rows. Not thread-safe: use one instance per ordered writer. Per-thread
 * caches are found by the identity of `previous`, so threads of different environments never
 * share state. Items are decoded once per JSON instance, and the feed is cut into segments at
 * user prompts no run crosses; a segment whose items and context are unchanged reuses its rows.
 */
class DefaultFeedDeriver(private val maxThreads: Int = 8) : FeedDeriver {
  private val states = ArrayList<ThreadFeedState>()

  override fun derive(input: FeedInput, previous: FeedOutput?): FeedOutput {
    val index = if (previous == null) -1 else states.indexOfFirst { it.lastOutput === previous }
    val state = if (index >= 0) states.removeAt(index) else ThreadFeedState()
    states.add(state)
    if (states.size > maxThreads) states.removeAt(0)
    return state.derive(input, previous)
  }

  companion object {
    const val LIVE_ACTIVITY_ROW_KEY = "live-activity-row"
  }
}

private class ThreadFeedState {
  var lastOutput: FeedOutput? = null
    private set

  private var slots: List<Slot> = emptyList()
  private val slotByItem = HashMap<String, Slot>()
  private var segments: List<SegmentResult> = emptyList()
  private val rows = RowFactory()
  private var thinkingRow: FeedRow? = null
  private var boundsSlots: List<Slot> = emptyList()
  private var bounds = IntArray(0)
  private var latestRunId: RunId? = null
  private var latestIndex = -1
  private var retainedSource: List<VisibleItem> = emptyList()
  private var retained: List<TurnItem> = emptyList()

  fun derive(input: FeedInput, previous: FeedOutput?): FeedOutput {
    if (previous != null && previous !== lastOutput) {
      rows.previous.clear()
      for (row in previous.rows) rows.previous[row.key] = row
      segments = emptyList()
    }
    val current = decode(input)
    val latest = input.runs.values.maxByOrNull { it.ordinal }
    val latestRun = latest?.let { LatestRun(it.id, it.status, it.startedAtEpochMs, it.completedAtEpochMs) }
    val workingSince = if (latestRun?.unsettled == true) latest.startedAtEpochMs ?: latest.requestedAtEpochMs else null
    val segmentStarts = boundsFor(current, latestRun?.runId)

    val prior = segments
    var byKey: HashMap<String, SegmentResult>? = null
    val next = ArrayList<SegmentResult>(segmentStarts.size)
    val output = ArrayList<FeedRow>(current.size + 1)
    var compacting = false
    for (index in segmentStarts.indices) {
      val start = segmentStarts[index]
      val end = if (index + 1 < segmentStarts.size) segmentStarts[index + 1] else current.size
      val contains = latestIndex in start until end
      val context =
        SegmentContext(
          latestRun = if (contains) latestRun else null,
          latestRunElsewhere = latestRun != null && !contains,
          workingSinceMs = if (contains) workingSince else null,
          isLast = index == segmentStarts.size - 1,
        )
      val segmentSlots = current.subList(start, end)
      val positional = prior.getOrNull(index)
      val cached =
        if (positional != null && positional.key == segmentSlots[0].key) {
          positional
        } else {
          val map = byKey ?: HashMap<String, SegmentResult>(prior.size * 2).also { map -> for (segment in prior) map[segment.key] = segment }
          byKey = map
          map[segmentSlots[0].key]
        }
      val result =
        when {
          cached != null && cached.context == context && sameSlots(cached.slots, segmentSlots) -> cached
          cached != null && cached.context == context -> patchStreaming(cached, segmentSlots) ?: rederive(segmentSlots, context)
          else -> rederive(segmentSlots, context)
        }
      next.add(result)
      output.addAll(result.rows)
      if (contains && !compacting) compacting = result.rows.any { it is DividerRow && it.kind == DividerKind.Compaction && it.active }
    }
    segments = next
    thinking(output, current, latestRun, workingSince, compacting)?.let(output::add)
    if (rows.previous.size > output.size * 2 + 256) {
      val keep = HashMap<String, FeedRow>(output.size * 2)
      for (row in output) keep[row.key] = row
      rows.previous.clear()
      rows.previous.putAll(keep)
      rows.pruneMarkdown(output.filter { it is AssistantMessageRow || it is PlanRow }.mapTo(HashSet()) { it.key })
    }
    val pending = PendingCards.derive(input, current, decodeRetained(input.retainedRequests), lastOutput?.pending)
    val result = FeedOutput(output, pending)
    lastOutput = result
    return result
  }

  private fun rederive(segmentSlots: List<Slot>, context: SegmentContext): SegmentResult {
    val derived = SegmentDeriver(segmentSlots, context, rows).derive()
    for (row in derived) rows.previous[row.key] = row
    return SegmentResult(segmentSlots.toList(), context, derived)
  }

  private fun patchStreaming(cached: SegmentResult, segmentSlots: List<Slot>): SegmentResult? {
    if (cached.slots.size != segmentSlots.size) return null
    var patched: ArrayList<FeedRow>? = null
    for (index in segmentSlots.indices) {
      val before = cached.slots[index]
      val after = segmentSlots[index]
      if (before === after) continue
      val old = before.item as? TurnItem.AssistantMessage ?: return null
      val new = after.item as? TurnItem.AssistantMessage ?: return null
      if (!sameStreamingShape(before, after, old, new)) return null
      val key = "assistant:${new.messageId}"
      val rowsOut = patched ?: ArrayList(cached.rows).also { patched = it }
      val at = rowsOut.indexOfFirst { it.key == key }
      if (at < 0) return null
      val draft = rows.assistant(key, MessageId(new.messageId), new.text, true)
      val row = rows.finalize(rowsOut[at].foldKey?.let { rows.withFoldKey(draft, it) } ?: draft)
      rows.previous[key] = row
      rowsOut[at] = row
    }
    return SegmentResult(segmentSlots.toList(), cached.context, patched ?: cached.rows)
  }

  private fun sameStreamingShape(before: Slot, after: Slot, old: TurnItem.AssistantMessage, new: TurnItem.AssistantMessage): Boolean =
    before.key == after.key &&
      old.streaming &&
      new.streaming &&
      old.messageId == new.messageId &&
      old.text.isNotBlank() &&
      new.text.isNotBlank() &&
      old.phase == new.phase &&
      old.asyncDelivery == new.asyncDelivery &&
      old.attachmentCount == new.attachmentCount &&
      old.header.status == new.header.status &&
      old.header.runId == new.header.runId &&
      old.header.parentItemId == new.header.parentItemId &&
      old.header.providerTurnId == new.header.providerTurnId

  private fun decode(input: FeedInput): List<Slot> {
    val previous = slots
    val next = ArrayList<Slot>(input.visible.size)
    for (index in input.visible.indices) {
      val visible = input.visible[index]
      val positional = previous.getOrNull(index)
      if (positional != null && positional.json === visible.item && positional.itemId == visible.sourceItemId &&
        positional.sourceThreadId == visible.sourceThreadId && positional.visibility == visible.visibility
      ) {
        next.add(positional)
        continue
      }
      val known = slotByItem[visible.sourceItemId.value]
      if (known != null && known.json === visible.item && known.sourceThreadId == visible.sourceThreadId && known.visibility == visible.visibility) {
        next.add(known)
        continue
      }
      val slot = Slot(visible.item, visible.visibility, visible.sourceThreadId, visible.sourceItemId, TurnItemDecoder.decode(visible.item))
      slotByItem[visible.sourceItemId.value] = slot
      next.add(slot)
    }
    if (slotByItem.size > next.size * 2 + 64) {
      slotByItem.clear()
      for (slot in next) slotByItem[slot.itemId.value] = slot
    }
    slots = next
    return next
  }

  private fun decodeRetained(source: List<VisibleItem>): List<TurnItem> {
    if (source.isEmpty()) return emptyList()
    if (source.size == retainedSource.size && source.indices.all { source[it].item === retainedSource[it].item }) return retained
    val priorSource = retainedSource
    val priorItems = retained
    retained =
      source.map { visible ->
        val at = priorSource.indexOfFirst { it.item === visible.item }
        if (at >= 0) priorItems[at] else TurnItemDecoder.decode(visible.item)
      }
    retainedSource = source
    return retained
  }

  private fun boundsFor(current: List<Slot>, runId: RunId?): IntArray {
    if (!sameShape(boundsSlots, current)) {
      bounds = segmentBounds(current)
      boundsSlots = current
      latestRunId = null
    }
    if (runId != latestRunId) {
      latestRunId = runId
      latestIndex = if (runId == null) -1 else current.indexOfFirst { it.item.header.runId == runId }
    }
    return bounds
  }

  private fun sameShape(left: List<Slot>, right: List<Slot>): Boolean {
    if (left.size != right.size) return false
    for (index in left.indices) {
      val a = left[index]
      val b = right[index]
      if (a === b) continue
      if (a.item.header.runId != b.item.header.runId || (a.item is TurnItem.UserMessage) != (b.item is TurnItem.UserMessage)) return false
    }
    return true
  }

  private fun segmentBounds(slots: List<Slot>): IntArray {
    if (slots.isEmpty()) return IntArray(0)
    val first = HashMap<RunId, Int>()
    val last = HashMap<RunId, Int>()
    for (index in slots.indices) {
      val runId = slots[index].item.header.runId ?: continue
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

  private fun sameSlots(left: List<Slot>, right: List<Slot>): Boolean {
    if (left.size != right.size) return false
    for (index in left.indices) if (left[index] !== right[index]) return false
    return true
  }

  private fun thinking(output: List<FeedRow>, slots: List<Slot>, latestRun: LatestRun?, workingSince: Long?, compacting: Boolean): FeedRow? {
    val activeRunId = latestRun?.takeIf { it.unsettled }?.runId ?: return null
    if (workingSince == null || latestRun.status == "preparing" || compacting) return null
    val last = output.lastOrNull()
    if (last is AssistantMessageRow && last.streaming) return null
    var waitingOn = 0
    for (index in slots.indices.reversed()) {
      val item = slots[index].item
      if (item is TurnItem.AssistantMessage && !item.streaming && item.header.runId == activeRunId) continue
      if (item !is TurnItem.Subagent || item.header.runId != activeRunId) break
      if (item.header.status.isActive) waitingOn++
    }
    if (waitingOn > 0 && last is SubagentRow && last.status == SubagentStatus.Working) return null
    val label = if (waitingOn > 0) (if (waitingOn == 1) "Waiting on 1 agent" else "Waiting on $waitingOn agents") else "Thinking"
    val prior = thinkingRow
    val row =
      if (prior is ReasoningRow && prior.summary == label) prior
      else rows.finalize(rows.reasoning(DefaultFeedDeriver.LIVE_ACTIVITY_ROW_KEY, ItemId(""), "", true, label))
    thinkingRow = row
    return row
  }
}
