package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption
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
  val activity: Activity by lazy { ActivityFactory.create(key, itemId, item) }
}

private class SegmentResult(val slots: List<Slot>, val context: SegmentContext, val rows: List<FeedRow>)

/**
 * Derives render-ready rows per thread. Not thread-safe: use one instance per ordered writer.
 * Items are decoded once per JSON instance, and the feed is cut into segments at user prompts
 * no run crosses; a segment whose items and context are unchanged reuses its previous rows.
 */
class DefaultFeedDeriver(private val maxThreads: Int = 8) : FeedDeriver {
  private val threads = LinkedHashMap<ThreadId, ThreadFeedState>()

  override fun derive(input: FeedInput, previous: FeedOutput?): FeedOutput {
    val state = threads.remove(input.threadId) ?: ThreadFeedState()
    threads[input.threadId] = state
    while (threads.size > maxThreads) threads.remove(threads.keys.first())
    return state.derive(input, previous)
  }

  companion object {
    const val LIVE_ACTIVITY_ROW_KEY = "live-activity-row"
  }
}

private class ThreadFeedState {
  private var slots: List<Slot> = emptyList()
  private val slotByItem = HashMap<String, Slot>()
  private var segments = HashMap<String, SegmentResult>()
  private val rows = RowFactory()
  private var lastOutput: FeedOutput? = null
  private var thinkingRow: FeedRow? = null
  private var boundsSlots: List<Slot> = emptyList()
  private var bounds = IntArray(0)

  fun derive(input: FeedInput, previous: FeedOutput?): FeedOutput {
    if (previous != null && previous !== lastOutput) {
      rows.previous.clear()
      for (row in previous.rows) rows.previous[row.key] = row
      segments.clear()
    }
    val current = decode(input)
    val latest = input.runs.values.maxByOrNull { it.ordinal }
    val latestRun = latest?.let { LatestRun(it.id, it.status, it.startedAtEpochMs, it.completedAtEpochMs) }
    val workingSince = if (latestRun?.unsettled == true) latest.startedAtEpochMs ?: latest.requestedAtEpochMs else null

    val bounds = boundsFor(current)
    val latestIndex = latestRun?.let { run -> current.indexOfFirst { it.item.header.runId == run.runId } } ?: -1
    val nextSegments = HashMap<String, SegmentResult>(bounds.size * 2)
    val output = ArrayList<FeedRow>(current.size)
    for (index in bounds.indices) {
      val start = bounds[index]
      val end = if (index + 1 < bounds.size) bounds[index + 1] else current.size
      val contains = latestIndex in start until end
      val context =
        SegmentContext(
          latestRun = if (contains) latestRun else null,
          latestRunElsewhere = latestRun != null && !contains,
          workingSinceMs = if (contains) workingSince else null,
          isLast = index == bounds.size - 1,
        )
      val segmentSlots = current.subList(start, end)
      val key = segmentSlots[0].key
      val cached = segments[key]
      val result =
        if (cached != null && cached.context == context && sameSlots(cached.slots, segmentSlots)) {
          cached
        } else {
          val derived = SegmentDeriver(segmentSlots, context, rows).derive()
          for (row in derived) rows.previous[row.key] = row
          SegmentResult(segmentSlots.toList(), context, derived)
        }
      nextSegments[key] = result
      output.addAll(result.rows)
    }
    segments = nextSegments
    thinking(output, current, latestRun, workingSince)?.let(output::add)
    if (rows.previous.size > output.size * 2 + 256) {
      val keep = HashMap<String, FeedRow>(output.size * 2)
      for (row in output) keep[row.key] = row
      rows.previous.clear()
      rows.previous.putAll(keep)
      rows.pruneMarkdown(output.filter { it is AssistantMessageRow || it is PlanRow }.mapTo(HashSet()) { it.key })
    }
    val pending = PendingCards.derive(input, current, lastOutput?.pending)
    val result = FeedOutput(output, pending)
    lastOutput = result
    return result
  }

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

  private fun boundsFor(current: List<Slot>): IntArray {
    if (!sameShape(boundsSlots, current)) {
      bounds = segmentBounds(current)
      boundsSlots = current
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
    val bounds = ArrayList<Int>()
    bounds.add(0)
    var crossing = 0
    for (index in slots.indices) {
      crossing += cover[index]
      if (index > 0 && crossing == 0 && slots[index].item is TurnItem.UserMessage) bounds.add(index)
    }
    return bounds.toIntArray()
  }

  private fun sameSlots(left: List<Slot>, right: List<Slot>): Boolean {
    if (left.size != right.size) return false
    for (index in left.indices) if (left[index] !== right[index]) return false
    return true
  }

  private fun thinking(output: List<FeedRow>, slots: List<Slot>, latestRun: LatestRun?, workingSince: Long?): FeedRow? {
    val activeRunId = latestRun?.takeIf { it.unsettled }?.runId ?: return null
    if (workingSince == null || latestRun.status == "preparing") return null
    val last = output.lastOrNull()
    if (last is AssistantMessageRow && last.streaming) return null
    if (output.any { it is DividerRow && it.kind == DividerKind.Compaction && it.active }) return null
    var waitingOn = 0
    for (index in slots.indices.reversed()) {
      val item = slots[index].item
      if (item is TurnItem.AssistantMessage && !item.streaming && item.header.runId == activeRunId) continue
      if (item !is TurnItem.Subagent || item.header.runId != activeRunId) break
      if (item.header.status.isActive) waitingOn++
    }
    if (waitingOn > 0 && last is SubagentRow && last.status == SubagentStatus.Working) return null
    val label = if (waitingOn > 0) (if (waitingOn == 1) "Waiting on 1 agent" else "Waiting on $waitingOn agents") else "Thinking"
    val draft = rows.reasoning(DefaultFeedDeriver.LIVE_ACTIVITY_ROW_KEY, ItemId(""), "", true, label)
    val prior = thinkingRow
    val row = if (prior != null && prior is ReasoningRow && prior.summary == label) prior else rows.finalize(draft)
    thinkingRow = row
    return row
  }
}

internal object PendingCards {
  private val APPROVAL_DEFAULTS =
    listOf(
      ApprovalOption(ApprovalDecision.Accept, "Allow once"),
      ApprovalOption(ApprovalDecision.AcceptForSession, "Allow session"),
      ApprovalOption(ApprovalDecision.Decline, "Decline"),
    )

  fun derive(input: FeedInput, slots: List<Slot>, previous: List<PendingCard>?): List<PendingCard> {
    val pending = input.runtimeRequests.values.filter { it.status == "pending" }.sortedBy { it.createdAtEpochMs ?: 0L }
    if (pending.isEmpty()) return if (previous != null && previous.isEmpty()) previous else emptyList()
    val cards = ArrayList<PendingCard>()
    for (request in pending) {
      val capability = request.responseCapability
      val capabilityType = capability?.str("type")
      if (request.kind == "user_input") {
        val item = slots.lastOrNull { (it.item as? TurnItem.UserInputRequest)?.requestId == request.id.value }?.item as? TurnItem.UserInputRequest
          ?: continue
        cards.add(
          QuestionCard(
            requestId = request.id,
            questions =
              item.questions.map { question ->
                Question(
                  id = question.id,
                  header = question.header,
                  prompt = question.question,
                  options = question.options.map { QuestionOption(it.label, it.description, it.value) },
                  multiSelect = question.multiSelect,
                  minSelections = question.minSelections,
                  required = question.required,
                  allowCustomAnswer = question.allowCustomAnswer,
                )
              },
            dismissible = item.messageResponseMode || capabilityType == "message",
            inFlight = false,
          ),
        )
        continue
      }
      if (request.kind == "auth_refresh" || request.kind == "dynamic_tool_call") continue
      if (capabilityType != "live") continue
      val item = slots.lastOrNull { (it.item as? TurnItem.ApprovalRequest)?.requestId == request.id.value }?.item as? TurnItem.ApprovalRequest
      val options =
        item?.options?.mapNotNull { option ->
          val decision = ApprovalDecision.entries.firstOrNull { it.wire == option.decision } ?: return@mapNotNull null
          ApprovalOption(decision, option.label)
        }?.takeIf { it.isNotEmpty() } ?: APPROVAL_DEFAULTS
      cards.add(
        ApprovalCard(
          requestId = request.id,
          kind = request.kind,
          title = item?.appName ?: request.kind,
          detail = item?.prompt ?: "",
          reason = item?.reason,
          options = options,
          supportsFeedback = capability?.bool("supportsFeedback") == true,
          inFlight = false,
        ),
      )
    }
    return if (previous != null && previous == cards) previous else cards
  }
}
