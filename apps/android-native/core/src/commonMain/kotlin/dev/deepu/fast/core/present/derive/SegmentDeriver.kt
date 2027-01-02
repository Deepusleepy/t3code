package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.AssistantPhase
import dev.deepu.fast.core.domain.InputIntent
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.peers.PeerAnswer
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.DividerKind
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedLabels
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.Steps
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.WorkAction
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.continuesSteerLabel
import dev.deepu.fast.core.domain.NoticeLevel as ItemNoticeLevel

internal data class SegmentContext(
  val latestRun: LatestRun?,
  val latestRunElsewhere: Boolean,
  val workingSinceMs: Long?,
  val isLast: Boolean,
)

internal data class LatestRun(
  val runId: RunId,
  val status: RunStatus,
  val startedAtMs: Long?,
  val completedAtMs: Long?,
) {
  val unsettled: Boolean
    get() = status != RunStatus.Queued && (completedAtMs == null || status.isExecuting)
}

internal sealed interface Entry {
  val id: String
  val runId: RunId?
  val createdAtMs: Long?
}

internal class MessageEntry(val slot: Slot, val user: TurnItem.UserMessage?, val assistant: TurnItem.AssistantMessage?) : Entry {
  override val id: String = user?.messageId?.value ?: assistant!!.messageId.value
  override val runId: RunId?
    get() = slot.item.header.runId

  override val createdAtMs: Long?
    get() = slot.item.header.createdAtMs

  val updatedAtMs: Long?
    get() = slot.item.header.updatedAtMs ?: createdAtMs

  val isUser: Boolean
    get() = user != null

  val isSteer: Boolean
    get() = user != null && (user.inputIntent == InputIntent.Steer || user.inputIntent == InputIntent.PromotedQueuedToSteer)

  val streaming: Boolean
    get() = assistant?.streaming == true

  val isAsync: Boolean
    get() = assistant?.asyncDelivery == true

  val isEmpty: Boolean
    get() = if (user != null) user.text.isBlank() && user.attachments.isEmpty() else assistant!!.text.isBlankText() && assistant.attachmentCount == 0

  val isCompactionCommand: Boolean
    get() = user != null && user.text.trim().lowercase() == "/compact" && user.attachments.isEmpty()
}

internal class GroupEntry(override val id: String, override val runId: RunId?, override val createdAtMs: Long?, val activities: List<Activity>) :
  Entry {
  val first: Activity
    get() = activities[0]

  val isCompaction: Boolean
    get() = activities.size == 1 && first.item is TurnItem.Compaction

  val isHandoff: Boolean
    get() = activities.size == 1 && first.item is TurnItem.Handoff

  val isAgentGroup: Boolean
    get() = first.isSubagent

  val hasQuestionAnswer: Boolean
    get() = activities.any { it.questionAnswer != null }

  val staysOutOfFold: Boolean
    get() =
      activities.any {
        it.prominent ||
          it.questionAnswer != null ||
          it.item is TurnItem.Notification ||
          it.item is TurnItem.Handoff ||
          (it.item is TurnItem.Subagent && it.item.header.status.isActive)
      }

  val endMs: Long?
    get() {
      var end = createdAtMs
      for (activity in activities) {
        val header = activity.item.header
        val activityEnd =
          if (activity.item !is TurnItem.Subagent && header.completedAtMs != null &&
            (header.status == ItemStatus.Interrupted || header.status == ItemStatus.Cancelled)
          ) {
            header.completedAtMs
          } else {
            activity.createdAtMs
          }
        end = maxNullable(end, activityEnd)
      }
      return end
    }
}

private class RunGroup(val key: String, val runless: Boolean, val startBoundary: Long?) {
  val entries = ArrayList<Entry>()
  var steerSegments: ArrayList<kotlin.Pair<Int, MessageEntry>>? = null

  val streaming: Boolean
    get() = entries.any { it is MessageEntry && it.streaming }
}

private class Fold(val key: String, val runKey: String, val kind: FoldKind, val startMs: Long?, val endMs: Long?, val hidden: Set<String>)

internal const val WORKSPACE_PREPARATION_INPUT = "Preparing workspace"
internal const val WORKSPACE_PREPARATION_FAILURE_CODE = "workspace_preparation_failed"

internal class SegmentDeriver(
  private val slots: List<Slot>,
  private val context: SegmentContext,
  private val rows: RowFactory,
  private val messages: RecordMap<Message>,
) {
  private val activeRunId: RunId? = context.latestRun?.takeIf { it.unsettled }?.runId
  private val isWorking = activeRunId != null && context.workingSinceMs != null && context.latestRun?.status != RunStatus.Preparing
  private val out = ArrayList<FeedRow>()
  private val outFoldKeys = ArrayList<String?>()

  fun derive(): List<FeedRow> {
    val entries = groupAdjacent(buildEntries())
    present(entries)
    return finish()
  }

  private fun <T> HashSet<T>?.orAdd(value: T): HashSet<T> = (this ?: HashSet()).apply { add(value) }

  private fun <T> HashSet<T>?.orAddAll(values: Collection<T>): HashSet<T> = (this ?: HashSet()).apply { addAll(values) }

  private fun buildEntries(): List<Entry> {
    var answeredQuestionMessageIds: HashMap<String, RunId?>? = null
    var compactPromptRuns: HashSet<RunId>? = null
    var compactedRuns: HashSet<RunId>? = null
    for (index in slots.indices) {
      val item = slots[index].item
      if (item is TurnItem.UserInputRequest && item.answer != null) {
        val requestId = AnswerInput.read(item.answer)?.requestId ?: item.requestId.value
        val map = answeredQuestionMessageIds ?: HashMap<String, RunId?>().also { answeredQuestionMessageIds = it }
        map["async-answer:$requestId"] = item.header.runId
      }
      val runId = item.header.runId ?: continue
      if (item is TurnItem.UserMessage && item.attachments.isEmpty() && isCompactCommandText(item.text)) {
        compactPromptRuns = compactPromptRuns.orAdd(runId)
      }
      if (item is TurnItem.Compaction) {
        compactedRuns = compactedRuns.orAdd(runId)
      }
    }
    val entries = ArrayList<Entry>(slots.size)
    for (index in slots.indices) {
      val slot = slots[index]
      val item = slot.item
      val header = item.header
      if (isWorkspacePreparation(item)) continue
      if (item is TurnItem.TodoList || item is TurnItem.Checkpoint) continue
      if (item is TurnItem.AssistantMessage && header.status == ItemStatus.Cancelled && item.text.isEmpty && item.attachmentCount == 0) continue
      if (item is TurnItem.UserMessage && item.inputIntent == InputIntent.QueuedTurn && header.status == ItemStatus.Pending) continue
      val answered = answeredQuestionMessageIds
      if (item is TurnItem.UserMessage && answered != null && answered.containsKey(item.messageId.value) && answered[item.messageId.value] == header.runId) {
        continue
      }
      if (item is TurnItem.RunInterruptRequest) continue
      val runId = header.runId
      if (item is TurnItem.RunInterruptResult && runId != null && compactPromptRuns?.contains(runId) == true && compactedRuns?.contains(runId) == true) {
        continue
      }
      when (item) {
        is TurnItem.UserMessage -> entries.add(MessageEntry(slot, item, null))
        is TurnItem.AssistantMessage -> entries.add(MessageEntry(slot, null, item))
        else -> {
          val activity = slot.activity
          entries.add(GroupEntry(activity.key, header.runId, header.createdAtMs, listOf(activity)))
        }
      }
    }
    return entries
  }

  private fun isCompactCommandText(text: String): Boolean {
    val len = text.length
    var start = 0
    while (start < len && text[start].isWhitespace()) start++
    var end = len
    while (end > start && text[end - 1].isWhitespace()) end--
    return end - start == 8 && text.regionMatches(start, "/compact", 0, 8, ignoreCase = true)
  }

  private fun isWorkspacePreparation(item: TurnItem): Boolean =
    (item is TurnItem.CommandExecution && item.input == WORKSPACE_PREPARATION_INPUT) ||
      (item.header.status == ItemStatus.Cancelled &&
        (item is TurnItem.RunInterruptRequest ||
          item is TurnItem.RunInterruptResult ||
          (item is TurnItem.Error && item.code == WORKSPACE_PREPARATION_FAILURE_CODE)))

  private fun groupAdjacent(entries: List<Entry>): List<Entry> {
    val grouped = ArrayList<Entry>(entries.size)
    var open: ArrayList<Activity>? = null
    var openFirst: GroupEntry? = null
    fun flush() {
      val first = openFirst ?: return
      grouped.add(if (open!!.size == 1) first else GroupEntry(first.id, first.runId, first.createdAtMs, open!!))
      open = null
      openFirst = null
    }
    for (entry in entries) {
      if (entry is MessageEntry) {
        if (entry.isEmpty) continue
        flush()
        grouped.add(entry)
        continue
      }
      entry as GroupEntry
      val activity = entry.first
      val standalone =
        activity.questionAnswer != null ||
          activity.item is TurnItem.Compaction ||
          activity.item is TurnItem.Handoff ||
          activity.item is TurnItem.Notification
      val first = openFirst?.first
      if (
        standalone ||
          activity.prominent ||
          first == null ||
          activity.isSubagent != first.isSubagent ||
          first.runId != activity.runId ||
          (activity.isSubagent && first.item.header.providerTurnId != activity.item.header.providerTurnId)
      ) {
        flush()
      }
      if (openFirst == null) {
        openFirst = entry
        open = ArrayList(4)
      }
      open!!.add(activity)
      if (standalone || activity.prominent) flush()
    }
    flush()
    return grouped
  }

  private fun runKeyOf(entry: Entry, runlessKey: String?): String? =
    when (entry) {
      is MessageEntry -> if (entry.isUser) null else entry.runId?.value ?: runlessKey
      is GroupEntry -> entry.runId?.value ?: runlessKey
    }

  private fun groupByRun(feed: List<Entry>): Map<String, RunGroup> {
    val promptIndexByRun = HashMap<String, Int>()
    feed.forEachIndexed { index, entry ->
      if (entry is MessageEntry && entry.isUser && !entry.isSteer) {
        entry.runId?.value?.let { if (it !in promptIndexByRun) promptIndexByRun[it] = index }
      }
    }
    val groups = LinkedHashMap<String, RunGroup>()
    var runlessKey: String? = null
    var responseKey: String? = null
    var pendingBoundary: Long? = null
    feed.forEachIndexed { index, entry ->
      if (entry is MessageEntry && entry.isUser) {
        val steerGroup = if (entry.isSteer) entry.runId?.let { groups[it.value] } else null
        if (steerGroup != null && steerGroup.entries.isNotEmpty()) {
          val steers = steerGroup.steerSegments ?: ArrayList<kotlin.Pair<Int, MessageEntry>>(2).also { steerGroup.steerSegments = it }
          if (steers.lastOrNull()?.first == steerGroup.entries.size) steers.removeAt(steers.size - 1)
          steers.add(steerGroup.entries.size to entry)
        }
        pendingBoundary = entry.createdAtMs
        runlessKey = if (entry.runId == null) "runless:${entry.id}" else null
        responseKey = entry.runId?.value ?: runlessKey
        return@forEachIndexed
      }
      val own = runKeyOf(entry, runlessKey) ?: return@forEachIndexed
      val resolved = if (responseKey != null && (promptIndexByRun[own] ?: -1) > index) responseKey!! else own
      val group =
        groups.getOrPut(resolved) {
          RunGroup(resolved, resolved == runlessKey, if (responseKey == resolved) pendingBoundary else null).also { pendingBoundary = null }
        }
      group.entries.add(entry)
    }
    return groups
  }

  private fun isTerminalMessage(entry: Entry) = entry is MessageEntry && !entry.isAsync

  private fun present(feedEntries: List<Entry>) {
    val groupsBefore = groupByRun(feedEntries)
    var retainedSet: HashSet<String>? = null
    for (group in groupsBefore.values) {
      if (!group.streaming) {
        val steers = group.steerSegments
        val steerSet =
          if (steers == null || steers.isEmpty()) emptySet()
          else steers.mapTo(HashSet(steers.size * 2)) { it.first }
        val kept = FoldReplies.retained(group.entries, steerSet)
        if (kept.isNotEmpty()) retainedSet = retainedSet.orAddAll(kept)
      }
    }
    for (index in feedEntries.indices) {
      val entry = feedEntries[index]
      if (entry is MessageEntry && entry.assistant?.phase == AssistantPhase.FinalAnswer) {
        retainedSet = retainedSet.orAdd(entry.id)
      }
    }
    val retained: Set<String> = retainedSet ?: emptySet()

    var trailing: HashSet<String>? = null
    for ((key, group) in groupsBefore) {
      if (key == activeRunId?.value || group.streaming) continue
      val terminal = group.entries.indexOfLast(::isTerminalMessage)
      if (terminal < 0) continue
      for (index in terminal + 1 until group.entries.size) {
        val entry = group.entries[index]
        if (entry is GroupEntry && !entry.isAgentGroup) {
          trailing = trailing.orAdd(entry.id)
        }
      }
    }
    var sourceChanged = false
    val trailingIds = trailing
    val source: List<Entry>
    if (trailingIds == null) {
      var settled: ArrayList<Entry>? = null
      for (index in feedEntries.indices) {
        val raw = feedEntries[index]
        val entry = settleReasoning(raw, context.isLast && index == feedEntries.size - 1)
        if (entry !== raw) {
          if (settled == null) {
            settled = ArrayList<Entry>(feedEntries.size)
            for (j in 0 until index) settled.add(feedEntries[j])
          }
          sourceChanged = true
        }
        settled?.add(entry)
      }
      source = settled ?: feedEntries
    } else {
      val outSource = ArrayList<Entry>(feedEntries.size)
      for (index in feedEntries.indices) {
        val raw = feedEntries[index]
        val entry = settleReasoning(raw, context.isLast && index == feedEntries.size - 1)
        if (entry is GroupEntry && entry.id in trailingIds) {
          outSource.addAll(splitTrailing(entry))
          sourceChanged = true
        } else {
          if (entry !== raw) sourceChanged = true
          outSource.add(entry)
        }
      }
      source = outSource
    }
    var compactionCommandRuns: HashSet<RunId>? = null
    var compactionItemRuns: HashSet<RunId>? = null
    var failedRuns: HashSet<RunId>? = null
    if (context.latestRun?.status == RunStatus.Failed) {
      failedRuns = failedRuns.orAdd(context.latestRun.runId)
    }
    for (index in source.indices) {
      val entry = source[index]
      val runId = entry.runId
      if (entry is MessageEntry) {
        if (runId != null && entry.isCompactionCommand) {
          compactionCommandRuns = compactionCommandRuns.orAdd(runId)
        }
      } else if (entry is GroupEntry) {
        if (runId != null && entry.isCompaction) {
          compactionItemRuns = compactionItemRuns.orAdd(runId)
        }
        for (aIndex in entry.activities.indices) {
          val item = entry.activities[aIndex].item
          if (item is TurnItem.Error && item.header.status == ItemStatus.Failed && item.header.parentItemId == null) {
            item.header.runId?.let { failedRuns = failedRuns.orAdd(it) }
          }
        }
      }
    }
    val folds = deriveFolds(if (sourceChanged) groupByRun(source) else groupsBefore, retained)
    var foldIndexByAnchor: HashMap<String, Int>? = null
    var foldKeyByEntry: HashMap<String, String>? = null
    var foldAgentCounts: IntArray? = null
    if (folds.isNotEmpty()) {
      val foldIndexByEntry = HashMap<String, Int>(source.size * 2)
      val byEntry = HashMap<String, String>(source.size * 2)
      for (index in folds.indices) {
        val fold = folds[index]
        for (id in fold.hidden) {
          foldIndexByEntry[id] = index
          byEntry[id] = fold.key
        }
      }
      val anchors = HashMap<String, Int>(folds.size * 2)
      val anchorSeen = BooleanArray(folds.size)
      val agents = IntArray(folds.size)
      for (index in source.indices) {
        val entry = source[index]
        val foldIndex = foldIndexByEntry[entry.id] ?: continue
        if (!anchorSeen[foldIndex]) {
          anchorSeen[foldIndex] = true
          anchors[entry.id] = foldIndex
        }
        if (entry is GroupEntry && entry.isAgentGroup) agents[foldIndex] += entry.activities.size
      }
      foldIndexByAnchor = anchors
      foldKeyByEntry = byEntry
      foldAgentCounts = agents
    }

    val activeTail = source.lastOrNull()
    var liveFold: RunFoldRow? =
      if (isWorking && activeRunId != null && compactionCommandRuns?.contains(activeRunId) != true) {
        rows.runFold("run-fold:${activeRunId.value}", activeRunId, FoldKind.Working, context.workingSinceMs, null, 0, 0)
      } else {
        null
      }
    var liveFoldReady = liveFold != null && source.none { it is MessageEntry && it.isUser && it.runId == activeRunId }

    for (index in source.indices) {
      val entry = source[index]
      if (liveFold != null && entry.runId == activeRunId) {
        if (entry is MessageEntry && entry.isUser) {
          liveFoldReady = true
        } else if (liveFoldReady && !(entry is GroupEntry && (entry.staysOutOfFold || entry.isCompaction))) {
          emit(liveFold, null)
          liveFold = null
        }
      }
      foldIndexByAnchor?.get(entry.id)?.let { foldIndex -> emitFold(folds[foldIndex], foldAgentCounts!![foldIndex]) }
      val foldKey = foldKeyByEntry?.get(entry.id)
      val entryRunId = entry.runId
      if (entry is MessageEntry && entryRunId != null && compactionItemRuns?.contains(entryRunId) == true && entry.isCompactionCommand) continue
      when (entry) {
        is MessageEntry -> emitMessage(entry, foldKey, (source.getOrNull(index - 1) as? MessageEntry)?.user)
        is GroupEntry -> {
          val isActiveTail = isWorking && entry === activeTail && entryRunId == activeRunId
          val failedRun = entryRunId != null && entryRunId != activeRunId && failedRuns?.contains(entryRunId) == true
          emitGroup(entry, foldKey, isActiveTail, failedRun)
        }
      }
    }
    if (liveFold != null && context.latestRun != null) emit(liveFold, null)
  }

  private fun shouldSettleReasoning(activity: Activity, tail: Boolean, index: Int, size: Int): Boolean =
    activity.isReasoning && activity.lifecycle == Lifecycle.InProgress && (!tail || index < size - 1)

  private fun settleReasoning(entry: Entry, tail: Boolean): Entry {
    if (entry !is GroupEntry) return entry
    val list = entry.activities
    var needsChange = false
    for (index in list.indices) {
      if (shouldSettleReasoning(list[index], tail, index, list.size)) {
        needsChange = true
        break
      }
    }
    if (!needsChange) return entry
    val activities = ArrayList<Activity>(list.size)
    for (index in list.indices) {
      val activity = list[index]
      activities.add(if (shouldSettleReasoning(activity, tail, index, list.size)) activity.settled() else activity)
    }
    return GroupEntry(entry.id, entry.runId, entry.createdAtMs, activities)
  }

  private fun splitTrailing(entry: GroupEntry): List<GroupEntry> {
    val groups = ArrayList<ArrayList<Activity>>()
    for (activity in entry.activities) {
      val last = groups.lastOrNull()
      if (last != null && last[0].foldableTrailing && activity.foldableTrailing) last.add(activity) else groups.add(arrayListOf(activity))
    }
    if (groups.size == 1) return listOf(entry)
    return groups.map { GroupEntry(it[0].key, entry.runId, it[0].createdAtMs, it) }
  }

  private fun deriveFolds(groups: Map<String, RunGroup>, retained: Set<String>): List<Fold> {
    if (groups.isEmpty()) return emptyList()
    var folds: ArrayList<Fold>? = null
    val latest = context.latestRun
    for ((runKey, group) in groups) {
      val stopped = group.entries.any { entry -> entry is GroupEntry && entry.activities.any { it.item is TurnItem.RunInterruptResult } }
      if (
        runKey == activeRunId?.value ||
          (stopped && (latest?.runId?.value == runKey || (latest == null && !context.latestRunElsewhere))) ||
          group.streaming
      ) {
        continue
      }
      val terminalIndex = group.entries.indexOfLast(::isTerminalMessage)
      val terminal = group.entries.getOrNull(terminalIndex)
      val effectiveTerminal = if (terminal != null) terminalIndex else group.entries.size
      val visibleCompaction = group.entries.lastOrNull { it is GroupEntry && it.isCompaction }?.id
      val hidden = HashSet<String>()
      group.entries.forEachIndexed { index, entry ->
        if (entry === terminal) return@forEachIndexed
        val isCompaction = entry is GroupEntry && entry.isCompaction
        val foldableTrailing = entry is GroupEntry && entry.activities.all { !it.isSubagent && it.foldableTrailing }
        if (!isCompaction && index > effectiveTerminal && !foldableTrailing) return@forEachIndexed
        val keep =
          (entry is MessageEntry && entry.id in retained) ||
            entry.id == visibleCompaction ||
            (entry is GroupEntry && entry.staysOutOfFold)
        if (!keep) hidden.add(entry.id)
      }
      fun hidesWork(entries: List<Entry>) = entries.any { it.id in hidden && !(it is GroupEntry && it.isCompaction) }
      if (!hidesWork(group.entries)) continue
      val first = group.entries.first()
      val last = group.entries.last()
      val lastEnd = endOf(last)
      val latestMatches = latest?.runId?.value == runKey
      val start: Long?
      val end: Long?
      if (latestMatches && latest!!.startedAtMs != null && latest.completedAtMs != null) {
        start = latest.startedAtMs
        end = latest.completedAtMs
      } else {
        start = group.startBoundary ?: first.createdAtMs
        end = maxNullable((terminal as? MessageEntry)?.updatedAtMs, lastEnd)
      }
      val interrupted = stopped || (latestMatches && (latest!!.status == RunStatus.Interrupted || latest.status == RunStatus.Cancelled))
      fun recordFold(key: String, kind: FoldKind, startMs: Long?, endMs: Long?, foldHidden: Set<String>) {
        val list = folds ?: ArrayList<Fold>().also { folds = it }
        list.add(Fold("run-fold:$key", key, kind, startMs, endMs, foldHidden))
      }
      val steers = group.steerSegments
      if (steers == null || steers.isEmpty()) {
        recordFold(runKey, if (interrupted) FoldKind.Stopped else FoldKind.Worked, start, end, hidden)
        continue
      }
      val segments = ArrayList<Triple<String, List<Entry>, FoldKind>>(steers.size + 1)
      val firstSteer = steers[0].first
      segments.add(Triple(runKey, group.entries.subList(0, firstSteer), if (interrupted) FoldKind.Stopped else FoldKind.Worked))
      steers.forEachIndexed { index, (startIndex, steer) ->
        val endIndex = steers.getOrNull(index + 1)?.first ?: group.entries.size
        segments.add(Triple("$runKey:steer:${steer.id}", group.entries.subList(startIndex, endIndex), FoldKind.Continued))
      }
      segments.forEachIndexed { index, (key, entries, kind) ->
        if (entries.none { it.id in hidden } || !hidesWork(entries)) return@forEachIndexed
        val segmentStart: Long?
        val segmentEnd: Long?
        if (index == 0) {
          segmentStart = start
          segmentEnd = end
        } else {
          val steer = steers[index - 1].second
          segmentStart = steer.createdAtMs
          segmentEnd = entries.fold(null as Long?) { acc, entry -> maxNullable(acc, endOf(entry)) } ?: steer.createdAtMs
        }
        recordFold(key, kind, segmentStart, segmentEnd, entries.mapNotNullTo(HashSet()) { if (it.id in hidden) it.id else null })
      }
    }
    return folds ?: emptyList()
  }

  private fun endOf(entry: Entry): Long? =
    when (entry) {
      is MessageEntry -> entry.updatedAtMs
      is GroupEntry -> entry.endMs
    }

  private fun emitFold(fold: Fold, agents: Int) {
    val runId = RunId(fold.runKey.substringBefore(":steer:"))
    val row = rows.runFold(fold.key, runId, fold.kind, fold.startMs, fold.endMs, 0, agents)
    emit(row, null)
  }

  private fun emitMessage(entry: MessageEntry, foldKey: String?, previous: TurnItem.UserMessage?) {
    val user = entry.user
    if (user != null) {
      val messageId = user.messageId.value
      if (user.freshContext) emit(rows.divider("new-session:$messageId", DividerKind.NewSession, FeedLabel.Stock.NewSession, false, false), foldKey)
      val moved = MessageAuthors.isThreadMove(user)
      if (moved) emit(rows.divider("moved:$messageId", DividerKind.Handoff, FeedLabel.Stock.ThreadMoved, false, false), foldKey)
      user.modelSwitchTo?.let { emit(rows.divider("model-switch:$messageId", DividerKind.ModelSwitch, FeedLabel.SwitchedTo(it), false, false), foldKey) }
      if (moved) return
      val header = user.header
      val authored = MessageAuthors.of(user)
      val delivery = when {
        header.status == ItemStatus.Failed -> Delivery.Failed
        entry.isSteer && header.status == ItemStatus.Pending ->
          Delivery.UnreadSteer(authored.author == null && previous != null && user.continuesSteerLabel(previous) && MessageAuthors.of(previous).author == null)
        else -> Delivery.Sent
      }
      val attachments = if (user.attachments.isEmpty()) emptyList() else chipsOf(user)
      emit(rows.user(user.messageId, authored.text, attachments, header.startedAtMs ?: header.updatedAtMs ?: 0L, delivery, authored.author), foldKey)
      return
    }
    val assistant = entry.assistant!!
    emit(rows.assistant(assistant.messageId, assistant.text, assistant.streaming), foldKey)
  }

  private fun chipsOf(user: TurnItem.UserMessage): List<AttachmentChip> {
    val asSent = isAsSent(user)
    return user.attachments.mapIndexed { index, it -> AttachmentChip(it.id, it.name, it.mimeType, it.isImage, it.sizeBytes, if (asSent) index else null) }
  }

  /**
   * A host edits only messages that waited in its queue, and marks the edit in the message's time. Sending one on as a steer
   * writes both times anew, and putting an unread steer back writes it as queued, so neither intent proves anything.
   */
  private fun isAsSent(user: TurnItem.UserMessage): Boolean {
    if (user.inputIntent != InputIntent.TurnStart && user.inputIntent != InputIntent.Steer) return false
    val message = messages[user.messageId.value] ?: return false
    return message.createdAt == message.updatedAt && message.attachments == user.attachments
  }

  private fun emitGroup(entry: GroupEntry, foldKey: String?, activeTail: Boolean, failedRun: Boolean) {
    val single = entry.activities.singleOrNull()
    if (entry.isCompaction) {
      val item = entry.first.item as TurnItem.Compaction
      emit(
        rows.divider(
          "divider:${entry.id}",
          DividerKind.Compaction,
          ActivityFactory.compactionLabel(item),
          item.header.status.isActive,
          item.header.status == ItemStatus.Failed,
        ),
        foldKey,
      )
      return
    }
    if (entry.isHandoff) {
      val item = entry.first.item
      emit(rows.divider("divider:${entry.id}", DividerKind.Handoff, entry.first.summary, item.header.status.isActive, item.header.status == ItemStatus.Failed), foldKey)
      return
    }
    if (entry.hasQuestionAnswer) {
      for (activity in entry.activities) {
        val answer = activity.questionAnswer
        emit(
          rows.work(
            "answer:${activity.key}",
            answer?.heading?.let { FeedLabel.Said(FeedLabels.compact(it)) } ?: activity.summary,
            live = false,
            failed = false,
            entries = listOf(WorkEntry(activity.itemId, activity.kind, activity.rowLabel, answer?.answerText, false, false, null)),
          ),
          foldKey,
        )
      }
      return
    }
    if (entry.isAgentGroup) {
      for (activity in entry.activities) emitSubagent(activity, foldKey)
      return
    }
    if (single != null && (single.prominent || single.severeError || single.item is TurnItem.Notification)) {
      emitStandalone(single, foldKey)
      return
    }
    emitActivityGroup(entry, foldKey, activeTail, failedRun)
  }

  private fun emitSubagent(activity: Activity, foldKey: String?) {
    val item = activity.item as TurnItem.Subagent
    val status =
      when (item.header.status) {
        ItemStatus.Completed -> SubagentStatus.Done
        ItemStatus.Failed -> SubagentStatus.Failed
        ItemStatus.Cancelled, ItemStatus.Interrupted -> SubagentStatus.Stopped
        ItemStatus.Idle -> SubagentStatus.Stopped
        else -> SubagentStatus.Working
      }
    emit(
      rows.subagent(
        "subagent:${activity.key}",
        activity.itemId,
        activity.summary,
        item.providerInstanceId,
        status,
        item.header.startedAtMs,
        item.header.completedAtMs,
        item.childThreadId,
      ),
      foldKey,
    )
  }

  private fun emitStandalone(activity: Activity, foldKey: String?) {
    val key = "item:${activity.key}"
    val item = activity.item
    val row: FeedRow =
      when (item) {
        is TurnItem.Fork -> rows.divider(key, DividerKind.Fork, activity.summary, false, false)
        is TurnItem.ThreadCreated -> rows.divider(key, DividerKind.Fork, activity.summary, false, false)
        is TurnItem.SystemNotice ->
          NoticeRow(
            key,
            foldKey,
            activity.itemId,
            when (item.level) {
              ItemNoticeLevel.Info -> NoticeLevel.Info
              ItemNoticeLevel.Error -> NoticeLevel.Error
              else -> NoticeLevel.Warning
            },
            item.message,
            item.mcpSignIn,
          )
        is TurnItem.LinkRequest -> {
          val outcome = PeerAnswer.from(item.linkStatus)
          val level = if (outcome == PeerAnswer.Failed || outcome == PeerAnswer.Rejected) NoticeLevel.Error else NoticeLevel.Info
          val text = if (outcome == null) item.reason else item.reason + " · " + outcome.message
          NoticeRow(key, foldKey, activity.itemId, level, text, peerRequest = item.pending)
        }
        is TurnItem.Notification -> rows.notice(key, activity.itemId, if (item.outcome == "failed") NoticeLevel.Error else NoticeLevel.Info, item.summary)
        is TurnItem.ProposedPlan -> rows.plan(key, activity.itemId, item.markdown, item.streaming)
        is TurnItem.Error -> rows.error(key, activity.itemId, item.failureClass, item.message, item.header.updatedAtMs ?: item.header.createdAtMs)
        else -> rows.unsupported(key, activity.itemId, wireType(item), activity.summary)
      }
    emit(row, foldKey)
  }

  private fun isActivityVisible(activity: Activity, failedRun: Boolean): Boolean =
    (activity.visible && !isWorkspacePreparation(activity.item)) ||
      (activity.lifecycle == Lifecycle.InProgress && (failedRun || (isWorking && activity.runId == activeRunId)))

  private fun emitActivityGroup(entry: GroupEntry, foldKey: String?, activeTail: Boolean, failedRun: Boolean) {
    val activities = entry.activities
    var hasInterrupt = false
    for (i in activities.indices) {
      val a = activities[i]
      if (a.prominent || a.severeError || a.item is TurnItem.Notification) {
        hasInterrupt = true
        break
      }
    }
    if (!hasInterrupt) {
      var allVisible = true
      for (i in activities.indices) {
        if (!isActivityVisible(activities[i], failedRun)) {
          allVisible = false
          break
        }
      }
      if (allVisible) {
        if (activities.isEmpty()) return
        emitToolGroup(activities, "work:${activities[0].key}", foldKey, activeTail)
        return
      }
      val visible = ArrayList<Activity>(activities.size)
      for (i in activities.indices) {
        val a = activities[i]
        if (isActivityVisible(a, failedRun)) visible.add(a)
      }
      if (visible.isEmpty()) return
      emitToolGroup(visible, "work:${activities[0].key}", foldKey, activeTail)
      return
    }
    val anchorById = HashMap<String, String>(activities.size * 2)
    var anchor: String? = null
    for (i in activities.indices) {
      val activity = activities[i]
      if (activity.prominent || activity.severeError) {
        anchor = null
        continue
      }
      if (anchor == null) anchor = activity.key
      anchorById[activity.key] = anchor
    }
    val visible = activities.filter { isActivityVisible(it, failedRun) }
    if (visible.isEmpty()) return
    var run = ArrayList<Activity>()
    fun flush(trailing: Boolean) {
      if (run.isEmpty()) return
      emitToolGroup(run, "work:${anchorById[run[0].key] ?: run[0].key}", foldKey, activeTail && trailing)
      run = ArrayList()
    }
    for (activity in visible) {
      if (!activity.prominent && !activity.severeError && activity.item !is TurnItem.Notification) {
        run.add(activity)
        continue
      }
      flush(false)
      emitStandalone(activity, foldKey)
    }
    flush(true)
  }

  private fun emitToolGroup(activities: List<Activity>, key: String, foldKey: String?, activeTail: Boolean) {
    val latestActive = activities.lastOrNull { isWorking && it.lifecycle == Lifecycle.InProgress && it.runId == activeRunId }
    val live = activeTail || latestActive != null
    val latest = latestActive ?: activities.last()
    val single = activities.singleOrNull()
    val failed = activities.lastOrNull { it.toolLike }?.displayFailure == true
    if (activities.all { it.isReasoning } && (single != null || activities.none { it.evidence != null })) {
      val thought =
        if (live) activities.lastOrNull { !it.thoughtHead.isNullOrBlank() }?.thoughtHead?.let { FeedLabels.compact(FeedLabels.liveThoughtLine(it)) }.orEmpty() else ""
      val summary =
        when {
          live && thought.isNotEmpty() -> FeedLabel.Said(thought)
          live -> Activity.thought(latest.lifecycle == Lifecycle.InProgress)
          single != null -> single.singleCallLabel()
          else -> FeedLabel.Thought(live = false, count = activities.size)
        }
      val text =
        if (single != null) (single.item as TurnItem.Reasoning).text
        else TextChunks.of(activities.mapNotNull { it.detail?.takeIf(String::isNotBlank) }.joinToString("\n\n"))
      emit(rows.reasoning(key, latest.itemId, text, live && latest.lifecycle == Lifecycle.InProgress, summary, single?.evidence), foldKey)
      return
    }
    val summary =
      when {
        live ->
          if (latest.isReasoning) {
            val thought = latest.thoughtHead?.let { FeedLabels.compact(FeedLabels.liveThoughtLine(it)) }.orEmpty()
            if (thought.isNotEmpty()) Activity.thought(latest.lifecycle == Lifecycle.InProgress) else latest.liveSummary(true)
          } else {
            latest.liveSummary(true)
          }
        single != null && single.toolLike && (single.action != WorkAction.Edit || single.fileLabel != null) -> single.singleCallLabel()
        single != null && !single.toolLike -> single.summary
        else -> ToolGroupSummary.summarize(activities)
      }
    val entries =
      activities.map { activity ->
        val activityLive = isWorking && activity === latest && activity.lifecycle == Lifecycle.InProgress && activity.runId == activeRunId
        val label = if (activity.isReasoning) Activity.thoughtLabel(activity.thoughtHead.orEmpty()) else activity.rowLabel
        val entryDetail =
          if (activity.isReasoning && (activity.item as TurnItem.Reasoning).streaming) {
            if (activity.item.text.isEmpty) null else RowFactory.preview(activity.item.text)
          } else {
            activity.detail
          }
        WorkEntry(
          itemId = activity.itemId,
          kind = activity.kind,
          label = label,
          detail = entryDetail,
          live = activityLive,
          failed = activity.displayFailure,
          exitCode = (activity.item as? TurnItem.CommandExecution)?.exitCode,
          evidence = activity.evidence,
        )
      }
    emit(rows.work(key, summary, live, failed, entries), foldKey)
  }

  private fun emit(row: FeedRow, foldKey: String?) {
    out.add(row)
    outFoldKeys.add(foldKey)
  }

  private fun finish(): List<FeedRow> {
    var hiddenCounts: HashMap<String, Int>? = null
    for (index in outFoldKeys.indices) {
      val key = outFoldKeys[index] ?: continue
      val map = hiddenCounts ?: HashMap<String, Int>().also { hiddenCounts = it }
      map[key] = (map[key] ?: 0) + 1
    }
    val result = ArrayList<FeedRow>(out.size)
    for (index in out.indices) {
      val row = out[index]
      val foldKey = outFoldKeys[index]
      val hiddenCount = if (row is RunFoldRow && row.kind != FoldKind.Working) hiddenCounts?.get(row.key) ?: 0 else null
      result.add(rows.finalize(row, foldKey, hiddenCount))
    }
    return result
  }
}

internal fun maxNullable(left: Long?, right: Long?): Long? =
  when {
    left == null -> right
    right == null -> left
    else -> maxOf(left, right)
  }

internal object ToolGroupSummary {
  private fun priority(action: WorkAction): Int =
    when (action) {
      WorkAction.Command, WorkAction.Edit, WorkAction.ThreadCreate -> 0
      WorkAction.Tool, WorkAction.Update -> 2
      else -> 1
    }

  private fun count(action: WorkAction, activities: List<Activity>): Int {
    if (action != WorkAction.Edit && action != WorkAction.Read) return activities.size
    val files = HashSet<String>()
    var without = 0
    for (activity in activities) if (activity.files.isEmpty()) without++ else files.addAll(activity.files)
    return files.size + without
  }

  private val ACTIONS = WorkAction.entries

  fun summarize(all: List<Activity>): FeedLabel {
    var nonReasoningCount = 0
    var nonApprovalCount = 0
    for (i in all.indices) {
      val a = all[i]
      if (!a.isReasoning) {
        nonReasoningCount++
        if (a.item !is TurnItem.ApprovalRequest) nonApprovalCount++
      }
    }
    if (nonReasoningCount == 0) return if (all.size == 1) Activity.THOUGHT else FeedLabel.Thought(live = false, count = all.size)
    val includeApprovals = nonApprovalCount == 0
    val stepCount = if (includeApprovals) nonReasoningCount else nonApprovalCount
    val slotByAction = IntArray(ACTIONS.size) { -1 }
    val bucketActions = ArrayList<WorkAction>(4)
    val bucketItems = ArrayList<ArrayList<Activity>>(4)
    for (i in all.indices) {
      val a = all[i]
      if (a.isReasoning) continue
      if (!includeApprovals && a.item is TurnItem.ApprovalRequest) continue
      val ord = a.action.ordinal
      val slot = slotByAction[ord]
      if (slot < 0) {
        slotByAction[ord] = bucketItems.size
        bucketActions.add(a.action)
        bucketItems.add(ArrayList<Activity>(4).apply { add(a) })
      } else {
        bucketItems[slot].add(a)
      }
    }
    val orderCount = bucketItems.size
    if (orderCount == 1) {
      val action = bucketActions[0]
      return FeedLabel.Tally(Steps(action, count(action, bucketItems[0])), null, 0)
    }
    var best1 = -1
    var best2 = -1
    for (i in 0 until orderCount) {
      val prio = priority(bucketActions[i])
      if (best1 < 0 || prio < priority(bucketActions[best1])) {
        best2 = best1
        best1 = i
      } else if (best2 < 0 || prio < priority(bucketActions[best2])) {
        best2 = i
      }
    }
    val firstIdx = if (best1 < best2) best1 else best2
    val secondIdx = if (best1 < best2) best2 else best1
    val a1 = bucketActions[firstIdx]
    val m1 = bucketItems[firstIdx]
    val a2 = bucketActions[secondIdx]
    val m2 = bucketItems[secondIdx]
    return FeedLabel.Tally(Steps(a1, count(a1, m1)), Steps(a2, count(a2, m2)), maxOf(stepCount - m1.size - m2.size, 0))
  }
}
