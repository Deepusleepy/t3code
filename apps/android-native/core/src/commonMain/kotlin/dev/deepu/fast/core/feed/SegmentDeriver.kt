package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow

internal data class SegmentContext(
  val latestRun: LatestRun?,
  val latestRunElsewhere: Boolean,
  val workingSinceMs: Long?,
  val isLast: Boolean,
)

internal data class LatestRun(
  val runId: RunId,
  val status: String,
  val startedAtMs: Long?,
  val completedAtMs: Long?,
) {
  val unsettled: Boolean
    get() =
      status != "queued" &&
        (completedAtMs == null || status == "preparing" || status == "starting" || status == "running" || status == "waiting")
}

internal sealed interface Entry {
  val id: String
  val runId: RunId?
  val createdAtMs: Long?
}

internal class MessageEntry(val slot: Slot, val user: TurnItem.UserMessage?, val assistant: TurnItem.AssistantMessage?) : Entry {
  override val id: String = user?.messageId ?: assistant!!.messageId
  override val runId: RunId?
    get() = slot.item.header.runId

  override val createdAtMs: Long?
    get() = slot.item.header.createdAtMs

  val updatedAtMs: Long?
    get() = slot.item.header.updatedAtMs ?: createdAtMs

  val isUser: Boolean
    get() = user != null

  val isSteer: Boolean
    get() = user != null && (user.inputIntent == "steer" || user.inputIntent == "promoted_queued_to_steer")

  val text: String
    get() = user?.text ?: assistant!!.text

  val streaming: Boolean
    get() = assistant?.streaming == true

  val isAsync: Boolean
    get() = assistant?.asyncDelivery == true

  val isEmpty: Boolean
    get() = text.isBlank() && (user?.attachments?.isEmpty() ?: (assistant!!.attachmentCount == 0))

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

private const val WORKSPACE_PREPARATION_INPUT = "Preparing workspace"
private const val WORKSPACE_PREPARATION_FAILURE_CODE = "workspace_preparation_failed"

internal class SegmentDeriver(
  private val slots: List<Slot>,
  private val context: SegmentContext,
  private val rows: RowFactory,
) {
  private val activeRunId: RunId? = context.latestRun?.takeIf { it.unsettled }?.runId
  private val isWorking = activeRunId != null && context.workingSinceMs != null && context.latestRun?.status != "preparing"
  private val out = ArrayList<FeedRow>()
  private val outFoldKeys = ArrayList<String?>()

  fun derive(): List<FeedRow> {
    val entries = groupAdjacent(buildEntries())
    present(entries)
    return finish()
  }

  private fun buildEntries(): List<Entry> {
    var answeredQuestionMessageIds: HashMap<String, RunId?>? = null
    var compactPromptRuns: HashSet<RunId>? = null
    var compactedRuns: HashSet<RunId>? = null
    for (index in slots.indices) {
      val item = slots[index].item
      if (item is TurnItem.UserInputRequest && item.questionAnswer != null) {
        val requestId = item.questionAnswer.str("requestId") ?: item.requestId
        (answeredQuestionMessageIds ?: HashMap<String, RunId?>().also { answeredQuestionMessageIds = it })["async-answer:$requestId"] =
          item.header.runId
      }
      val runId = item.header.runId ?: continue
      if (item is TurnItem.UserMessage && item.attachments.isEmpty() && isCompactCommandText(item.text)) {
        (compactPromptRuns ?: HashSet<RunId>().also { compactPromptRuns = it }).add(runId)
      }
      if (item is TurnItem.Compaction) {
        (compactedRuns ?: HashSet<RunId>().also { compactedRuns = it }).add(runId)
      }
    }
    val entries = ArrayList<Entry>(slots.size)
    for (index in slots.indices) {
      val slot = slots[index]
      val item = slot.item
      val header = item.header
      if (isWorkspacePreparation(item)) continue
      if (item is TurnItem.TodoList || item is TurnItem.Checkpoint) continue
      if (item is TurnItem.AssistantMessage && header.status == ItemStatus.Cancelled && item.text.isEmpty() && item.attachmentCount == 0) continue
      if (item is TurnItem.UserMessage && item.inputIntent == "queued_turn" && header.status == ItemStatus.Pending) continue
      if (item is TurnItem.UserMessage && answeredQuestionMessageIds != null &&
        answeredQuestionMessageIds!!.containsKey(item.messageId) &&
        answeredQuestionMessageIds!![item.messageId] == header.runId
      ) {
        continue
      }
      if (item is TurnItem.RunInterruptRequest) continue
      if (item is TurnItem.RunInterruptResult && header.runId != null &&
        compactPromptRuns != null && compactedRuns != null &&
        header.runId in compactPromptRuns!! && header.runId in compactedRuns!!
      ) {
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
        if (kept.isNotEmpty()) (retainedSet ?: HashSet<String>().also { retainedSet = it }).addAll(kept)
      }
    }
    for (index in feedEntries.indices) {
      val entry = feedEntries[index]
      if (entry is MessageEntry && entry.assistant?.phase == "final_answer") {
        (retainedSet ?: HashSet<String>().also { retainedSet = it }).add(entry.id)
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
          (trailing ?: HashSet<String>().also { trailing = it }).add(entry.id)
        }
      }
    }
    var sourceChanged = false
    val source: List<Entry>
    if (trailing == null) {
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
        if (entry is GroupEntry && entry.id in trailing!!) {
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
    if (context.latestRun?.status == "failed") {
      failedRuns = HashSet<RunId>().apply { add(context.latestRun.runId) }
    }
    for (index in source.indices) {
      val entry = source[index]
      val runId = entry.runId
      if (entry is MessageEntry) {
        if (runId != null && entry.isCompactionCommand) {
          (compactionCommandRuns ?: HashSet<RunId>().also { compactionCommandRuns = it }).add(runId)
        }
      } else if (entry is GroupEntry) {
        if (runId != null && entry.isCompaction) {
          (compactionItemRuns ?: HashSet<RunId>().also { compactionItemRuns = it }).add(runId)
        }
        for (aIndex in entry.activities.indices) {
          val item = entry.activities[aIndex].item
          if (item is TurnItem.Error && item.header.status == ItemStatus.Failed && item.header.parentItemId == null) {
            item.header.runId?.let { (failedRuns ?: HashSet<RunId>().also { f -> failedRuns = f }).add(it) }
          }
        }
      }
    }
    val folds = deriveFolds(if (sourceChanged) groupByRun(source) else groupsBefore, retained)
    var foldByAnchor: HashMap<String, Fold>? = null
    var foldKeyByEntry: HashMap<String, String>? = null
    if (folds.isNotEmpty()) {
      val anchors = HashMap<String, Fold>(folds.size * 2)
      val byEntry = HashMap<String, String>()
      for (index in folds.indices) {
        val fold = folds[index]
        val anchor = source.first { it.id in fold.hidden }
        anchors[anchor.id] = fold
        for (id in fold.hidden) byEntry[id] = fold.key
      }
      foldByAnchor = anchors
      foldKeyByEntry = byEntry
    }

    val activeTail = source.lastOrNull()
    var liveFold: RunFoldRow? =
      if (isWorking && activeRunId != null && (compactionCommandRuns == null || activeRunId !in compactionCommandRuns!!)) {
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
      foldByAnchor?.get(entry.id)?.let { fold -> emitFold(fold, source) }
      val foldKey = foldKeyByEntry?.get(entry.id)
      if (entry is MessageEntry && entry.runId != null && compactionItemRuns != null && entry.runId in compactionItemRuns!! && entry.isCompactionCommand) continue
      when (entry) {
        is MessageEntry -> emitMessage(entry, foldKey)
        is GroupEntry -> {
          val isActiveTail = isWorking && entry === activeTail && entry.runId == activeRunId
          val failedRun = entry.runId != null && entry.runId != activeRunId && failedRuns != null && entry.runId in failedRuns!!
          emitGroup(entry, foldKey, isActiveTail, failedRun)
        }
      }
    }
    if (liveFold != null && context.latestRun != null) emit(liveFold, null)
  }

  private fun settleReasoning(entry: Entry, tail: Boolean): Entry {
    if (entry !is GroupEntry) return entry
    val list = entry.activities
    var needsChange = false
    for (index in list.indices) {
      val activity = list[index]
      if (activity.isReasoning && activity.lifecycle == Lifecycle.InProgress && (!tail || index < list.size - 1)) {
        needsChange = true
        break
      }
    }
    if (!needsChange) return entry
    val activities = ArrayList<Activity>(list.size)
    for (index in list.indices) {
      val activity = list[index]
      if (activity.isReasoning && activity.lifecycle == Lifecycle.InProgress && (!tail || index < list.size - 1)) {
        activities.add(activity.settled())
      } else {
        activities.add(activity)
      }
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
      val interrupted = stopped || (latestMatches && (latest!!.status == "interrupted" || latest.status == "cancelled"))
      val steers = group.steerSegments
      if (steers == null || steers.isEmpty()) {
        (folds ?: ArrayList<Fold>().also { folds = it }).add(
          Fold(
            key = "run-fold:$runKey",
            runKey = runKey,
            kind = if (interrupted) FoldKind.Stopped else FoldKind.Worked,
            startMs = start,
            endMs = end,
            hidden = hidden,
          ),
        )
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
        (folds ?: ArrayList<Fold>().also { folds = it }).add(
          Fold(
            key = "run-fold:$key",
            runKey = key,
            kind = kind,
            startMs = segmentStart,
            endMs = segmentEnd,
            hidden = entries.mapNotNullTo(HashSet()) { if (it.id in hidden) it.id else null },
          ),
        )
      }
    }
    return folds ?: emptyList()
  }

  private fun endOf(entry: Entry): Long? =
    when (entry) {
      is MessageEntry -> entry.updatedAtMs
      is GroupEntry -> entry.endMs
    }

  private fun emitFold(fold: Fold, source: List<Entry>) {
    var agents = 0
    for (entry in source) {
      if (entry is GroupEntry && entry.id in fold.hidden && entry.isAgentGroup) agents += entry.activities.size
    }
    val runId = RunId(fold.runKey.substringBefore(":steer:"))
    val row = rows.runFold(fold.key, runId, fold.kind, fold.startMs, fold.endMs, 0, agents)
    emit(row, null)
  }

  private fun emitMessage(entry: MessageEntry, foldKey: String?) {
    val user = entry.user
    if (user != null) {
      if (user.freshContext) emit(rows.divider("new-session:${user.messageId}", DividerKind.NewSession, "New session", false, false), foldKey)
      user.modelSwitchTo?.let { emit(rows.divider("model-switch:${user.messageId}", DividerKind.ModelSwitch, "Switched to $it", false, false), foldKey) }
      val header = user.header
      val delivery = if (header.status == ItemStatus.Failed) Delivery.Failed else Delivery.Sent
      val attachments =
        user.attachments.map {
          AttachmentChip(
            id = it.str("id") ?: "",
            name = it.str("name") ?: "",
            mimeType = it.str("mimeType") ?: "",
            isImage = it.str("type") == "image",
          )
        }
      emit(
        rows.user(
          "user:${user.messageId}",
          MessageId(user.messageId),
          user.text,
          attachments,
          header.startedAtMs ?: header.updatedAtMs ?: 0L,
          delivery,
        ),
        foldKey,
      )
      return
    }
    val assistant = entry.assistant!!
    emit(rows.assistant("assistant:${assistant.messageId}", MessageId(assistant.messageId), assistant.text, assistant.streaming), foldKey)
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
            answer?.heading?.let(FeedLabels::compact) ?: activity.summary,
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
          rows.notice(
            key,
            activity.itemId,
            when (item.level) {
              "info" -> NoticeLevel.Info
              "error" -> NoticeLevel.Error
              else -> NoticeLevel.Warning
            },
            item.message,
          )
        is TurnItem.Notification -> rows.notice(key, activity.itemId, if (item.outcome == "failed") NoticeLevel.Error else NoticeLevel.Info, item.summary)
        is TurnItem.ProposedPlan -> rows.plan(key, activity.itemId, item.markdown, item.streaming)
        is TurnItem.Error -> rows.error(key, activity.itemId, item.failureClass, item.message, item.header.updatedAtMs ?: item.header.createdAtMs)
        else -> rows.unsupported(key, activity.itemId, item.header.type, activity.summary)
      }
    emit(row, foldKey)
  }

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
        val a = activities[i]
        val vis =
          (a.visible && !isWorkspacePreparation(a.item)) ||
            (a.lifecycle == Lifecycle.InProgress && (failedRun || (isWorking && a.runId == activeRunId)))
        if (!vis) {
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
        if (
          (a.visible && !isWorkspacePreparation(a.item)) ||
            (a.lifecycle == Lifecycle.InProgress && (failedRun || (isWorking && a.runId == activeRunId)))
        ) {
          visible.add(a)
        }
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
    val visible =
      activities.filter { activity ->
        (activity.visible && !isWorkspacePreparation(activity.item)) ||
          (activity.lifecycle == Lifecycle.InProgress && (failedRun || (isWorking && activity.runId == activeRunId)))
      }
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
    if (activities.all { it.isReasoning }) {
      val thought =
        if (live) activities.lastOrNull { !it.detail.isNullOrBlank() }?.detail?.let { FeedLabels.compact(FeedLabels.liveThoughtLine(it)) }.orEmpty() else ""
      val summary =
        when {
          live && thought.isNotEmpty() -> thought
          live -> if (latest.lifecycle == Lifecycle.InProgress) "Thinking" else "Thought"
          single != null -> single.singleCallLabel()
          else -> "Thought (×${activities.size})"
        }
      val text = if (single != null) single.detail.orEmpty() else activities.mapNotNull { it.detail?.takeIf(String::isNotBlank) }.joinToString("\n\n")
      emit(rows.reasoning(key, latest.itemId, text, live && latest.lifecycle == Lifecycle.InProgress, summary), foldKey)
      return
    }
    val summary =
      when {
        live ->
          if (latest.isReasoning) {
            val thought = latest.detail?.let { FeedLabels.compact(FeedLabels.liveThoughtLine(it)) }.orEmpty()
            if (thought.isNotEmpty()) (if (latest.lifecycle == Lifecycle.InProgress) "Thinking" else "Thought") else latest.liveSummary(true)
          } else {
            latest.liveSummary(true)
          }
        single != null && single.toolLike && single.action != ToolAction.Edit -> single.singleCallLabel()
        single != null && !single.toolLike -> single.summary
        else -> ToolGroupSummary.summarize(activities)
      }
    val entries =
      activities.map { activity ->
        val activityLive = isWorking && activity === latest && activity.lifecycle == Lifecycle.InProgress && activity.runId == activeRunId
        val label = if (activity.isReasoning) FeedLabels.compact(FeedLabels.liveThoughtLine(activity.detail.orEmpty())).ifEmpty { "Thought" } else activity.rowLabel
        WorkEntry(
          itemId = activity.itemId,
          kind = activity.kind,
          label = label,
          detail = activity.detail,
          live = activityLive,
          failed = activity.displayFailure,
          exitCode = (activity.item as? TurnItem.CommandExecution)?.exitCode,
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
      val hiddenCount = if (row is RunFoldRow && row.kind != FoldKind.Working) hiddenCounts?.get(row.key) ?: 0 else -1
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
  private fun priority(action: ToolAction): Int =
    when (action) {
      ToolAction.Command, ToolAction.Edit, ToolAction.ThreadCreate -> 0
      ToolAction.Other, ToolAction.Update -> 2
      else -> 1
    }

  private fun count(action: ToolAction, activities: List<Activity>): Int {
    if (action != ToolAction.Edit && action != ToolAction.Read) return activities.size
    val files = HashSet<String>()
    var without = 0
    for (activity in activities) if (activity.files.isEmpty()) without++ else files.addAll(activity.files)
    return files.size + without
  }

  private fun label(action: ToolAction, count: Int): String =
    when (action) {
      ToolAction.Read -> FeedLabels.plural(count, "Read 1 file", "Read $count files")
      ToolAction.Edit -> FeedLabels.plural(count, "Changed 1 file", "Changed $count files")
      ToolAction.Command -> FeedLabels.plural(count, "Ran 1 command", "Ran $count commands")
      ToolAction.ThreadCreate -> FeedLabels.plural(count, "Created 1 thread", "Created $count threads")
      ToolAction.Search -> FeedLabels.plural(count, "Searched the web 1 time", "Searched the web $count times")
      ToolAction.FileSearch -> "Searched files"
      ToolAction.CodeSearch -> FeedLabels.plural(count, "Searched code 1 time", "Searched code $count times")
      ToolAction.Other -> FeedLabels.plural(count, "Used 1 tool", "Used $count tools")
      ToolAction.Update -> FeedLabels.plural(count, "Received 1 update", "Received $count updates")
    }

  private val ACTIONS = ToolAction.entries

  fun summarize(all: List<Activity>): String {
    var nonReasoningCount = 0
    var nonApprovalCount = 0
    for (i in all.indices) {
      val a = all[i]
      if (!a.isReasoning) {
        nonReasoningCount++
        if (a.item !is TurnItem.ApprovalRequest) nonApprovalCount++
      }
    }
    if (all.isNotEmpty() && nonReasoningCount == 0) return if (all.size == 1) "Thought" else "Thought (×${all.size})"
    val includeApprovals = nonApprovalCount == 0
    val stepCount = if (includeApprovals) nonReasoningCount else nonApprovalCount
    val buckets = arrayOfNulls<ArrayList<Activity>>(ACTIONS.size)
    val order = IntArray(ACTIONS.size)
    var orderCount = 0
    for (i in all.indices) {
      val a = all[i]
      if (a.isReasoning) continue
      if (!includeApprovals && a.item is TurnItem.ApprovalRequest) continue
      val ord = a.action.ordinal
      var list = buckets[ord]
      if (list == null) {
        list = ArrayList(4)
        buckets[ord] = list
        order[orderCount++] = ord
      }
      list.add(a)
    }
    if (orderCount == 0) return ""
    if (orderCount == 1) {
      val action = ACTIONS[order[0]]
      return label(action, count(action, buckets[order[0]]!!))
    }
    var best1 = -1
    var best2 = -1
    for (i in 0 until orderCount) {
      val prio = priority(ACTIONS[order[i]])
      if (best1 < 0 || prio < priority(ACTIONS[order[best1]])) {
        best2 = best1
        best1 = i
      } else if (best2 < 0 || prio < priority(ACTIONS[order[best2]])) {
        best2 = i
      }
    }
    val firstIdx = if (best1 < best2) best1 else best2
    val secondIdx = if (best1 < best2) best2 else best1
    val a1 = ACTIONS[order[firstIdx]]
    val m1 = buckets[order[firstIdx]]!!
    val a2 = ACTIONS[order[secondIdx]]
    val m2 = buckets[order[secondIdx]]!!
    val l1 = label(a1, count(a1, m1))
    val l2 = label(a2, count(a2, m2)).replaceFirstChar { it.lowercaseChar() }
    val remaining = stepCount - m1.size - m2.size
    if (remaining <= 0) return "$l1 and $l2"
    val l3 = FeedLabels.plural(remaining, "performed 1 other action", "performed $remaining other actions")
    return "$l1, $l2, and $l3"
  }
}
