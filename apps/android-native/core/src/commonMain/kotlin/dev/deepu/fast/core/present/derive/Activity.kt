package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileAction
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.NoticeLevel
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.CallState
import dev.deepu.fast.core.present.CompactionState
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedLabels
import dev.deepu.fast.core.present.WorkAction
import dev.deepu.fast.core.present.WorkKind

internal enum class Lifecycle { InProgress, Idle, Completed, Failed, Declined, Stopped }

internal enum class ActivityStatus { Success, Failure, Neutral }


internal class Activity(
  val key: String,
  val itemId: ItemId,
  val item: TurnItem,
  val summary: FeedLabel,
  private val rawDetail: String?,
  val kind: WorkKind,
  val toolLike: Boolean,
  val prominent: Boolean,
  val status: ActivityStatus?,
  val lifecycle: Lifecycle,
  val displayFailure: Boolean,
  val action: WorkAction,
  val files: List<String>,
  val command: String?,
  val questionAnswer: QuestionAnswerView?,
  private val input: ToolInput?,
  private val source: ThreadId?,
) {
  private var cachedDetail: String? = null
  private var detailComputed = false
  val detail: String?
    get() {
      if (item !is TurnItem.Reasoning) return rawDetail
      if (!detailComputed) {
        cachedDetail = if (item.text.isEmpty) null else item.text.toString()
        detailComputed = true
      }
      return cachedDetail
    }

  private var cachedThoughtHead: String? = null
  private var thoughtHeadComputed = false
  val thoughtHead: String?
    get() {
      val reasoning = item as? TurnItem.Reasoning ?: return rawDetail
      if (!thoughtHeadComputed) {
        cachedThoughtHead =
          if (reasoning.text.isEmpty) null
          else if (reasoning.text.length <= LIVE_THOUGHT_CHARS) reasoning.text.toString()
          else reasoning.text.slice(0, LIVE_THOUGHT_CHARS)
        thoughtHeadComputed = true
      }
      return cachedThoughtHead
    }
  val runId: RunId?
    get() = item.header.runId

  val createdAtMs: Long?
    get() = item.header.createdAtMs

  val isReasoning: Boolean
    get() = item is TurnItem.Reasoning

  val isSubagent: Boolean
    get() = item is TurnItem.Subagent

  val severeError: Boolean
    get() = item is TurnItem.Error && item.header.status == ItemStatus.Failed

  val foldableTrailing: Boolean
    get() = lifecycle != Lifecycle.InProgress && !displayFailure

  val visible: Boolean
    get() =
      prominent ||
        lifecycle == Lifecycle.Stopped ||
        lifecycle == Lifecycle.Declined ||
        lifecycle == Lifecycle.Idle ||
        !(toolLike && status == ActivityStatus.Neutral)

  private var settledCopy: Activity? = null

  fun settled(): Activity {
    if (!(isReasoning && lifecycle == Lifecycle.InProgress)) return this
    return settledCopy
      ?: Activity(
          key,
          itemId,
          item,
          summary,
          rawDetail,
          kind,
          toolLike,
          prominent,
          ActivityStatus.Success,
          Lifecycle.Completed,
          displayFailure,
          action,
          files,
          command,
          questionAnswer,
          input,
          source,
        )
        .also { settledCopy = it }
  }

  private var evidenceComputed = false
  private var cachedEvidence: EvidenceRef? = null
  val evidence: EvidenceRef?
    get() {
      if (!evidenceComputed) {
        cachedEvidence = evidenceOf(item, source)
        evidenceComputed = true
      }
      return cachedEvidence
    }

  private var cachedRowLabel: FeedLabel? = null
  val rowLabel: FeedLabel
    get() = cachedRowLabel ?: computeRowLabel().also { cachedRowLabel = it }

  private fun computeRowLabel(): FeedLabel {
    if (item is TurnItem.Fork || item.header.awaitingApproval) return summary
    questionAnswer?.heading?.let { if (it.isNotEmpty()) return FeedLabel.Said(FeedLabels.compact(it)) }
    describedLabel?.let { return it }
    if (!command.isNullOrBlank()) return FeedLabel.Said(FeedLabels.compact(FeedLabels.commandDisplayText(command)))
    commandlessLabel(Lifecycle.Completed)?.let { return it }
    fileLabel?.let { return it }
    if (item is TurnItem.FileSearch) return summary
    if (action == WorkAction.CodeSearch || action == WorkAction.WebSearch) {
      if (item is TurnItem.DynamicTool) searchLabel(input)?.let { return it }
    }
    if (action == WorkAction.Read && item is TurnItem.DynamicTool) return readLabel(files.firstOrNull(), maxOf(files.size - 1, 0))
    val isSearch = action == WorkAction.CodeSearch || action == WorkAction.WebSearch || action == WorkAction.FileSearch
    val text = command ?: (if (isSearch) null else workDetail)
    if (text != null) return said(text)
    if (files.size > 1) return FeedLabel.Files(FeedLabels.compact(files[0]), files.size - 1)
    return files.firstOrNull()?.let(::said) ?: summary
  }

  private fun said(text: String): FeedLabel = FeedLabels.compact(text).let { if (it.isEmpty()) summary else FeedLabel.Said(it) }

  private val workDetail: String?
    get() =
      when (item) {
        is TurnItem.CommandExecution, is TurnItem.FileChange, is TurnItem.DynamicTool -> null
        else -> detail
      }

  val fileLabel: FeedLabel.FileChanged?
    get() {
      val action = (item as? TurnItem.FileChange)?.action ?: return null
      val path = files.firstOrNull()?.let(FeedLabels::compact)?.ifEmpty { null } ?: return null
      val state = if (lifecycle == Lifecycle.Idle) return null else callState(lifecycle)
      return FeedLabel.FileChanged(action == FileAction.Create, path, state)
    }

  private val describedLabel: FeedLabel.Described?
    get() {
      val text = (item as? TurnItem.CommandExecution)?.description?.let(FeedLabels::compact)?.ifEmpty { null } ?: return null
      val state =
        when (lifecycle) {
          Lifecycle.Declined -> CallState.Declined
          Lifecycle.Stopped -> CallState.Stopped
          Lifecycle.InProgress -> CallState.Running
          else -> if (displayFailure) CallState.Failed else CallState.Ran
        }
      return FeedLabel.Described(text, state)
    }

  fun commandlessLabel(status: Lifecycle): FeedLabel? {
    if (item !is TurnItem.CommandExecution || item.input.isNotBlank()) return null
    val title = item.header.title
    return if (title == null || title in GENERIC_COMMAND_TITLES) FeedLabel.Command(null, callState(status)) else null
  }

  fun liveSummary(presentTense: Boolean): FeedLabel {
    if (item.header.awaitingApproval) return summary
    val status = liveStatus(presentTense)
    if (isReasoning) {
      val text = FeedLabels.compact(thoughtHead?.trim().orEmpty())
      return if (text.isEmpty()) thought(status == Lifecycle.InProgress) else FeedLabel.Said(text)
    }
    fileLabel?.let { return it }
    describedLabel?.let { return it }
    val command = command?.trim()
    if (!command.isNullOrEmpty()) return FeedLabel.Command(FeedLabels.commandProgramName(command), callState(status))
    commandlessLabel(status)?.let { return it }
    val detail = detail ?: return summary.compacted()
    return FeedLabel.Said(FeedLabels.compact(detail))
  }

  fun singleCallLabel(): FeedLabel {
    if (item.header.awaitingApproval) return summary
    if (isReasoning) return FeedLabels.compact(thoughtHead.orEmpty()).let { if (it.isEmpty()) THOUGHT else FeedLabel.Said(it) }
    fileLabel?.let { return it }
    describedLabel?.let { return it }
    val command = command?.trim()
    return if (!command.isNullOrEmpty()) FeedLabel.Said(FeedLabels.truncate(command, FeedLabels.LABEL_MAX_LENGTH)) else summary
  }

  private fun liveStatus(presentTense: Boolean): Lifecycle =
    when (lifecycle) {
      Lifecycle.Failed, Lifecycle.Declined, Lifecycle.Stopped, Lifecycle.Idle -> lifecycle
      else -> if (presentTense || lifecycle == Lifecycle.InProgress) Lifecycle.InProgress else Lifecycle.Completed
    }

  companion object {
    const val LIVE_THOUGHT_CHARS = 4_000
    private val GENERIC_COMMAND_TITLES = setOf("Ran command", "Run command", "Command")
    val THINKING = FeedLabel.Thought(live = true, count = 1)
    val THOUGHT = FeedLabel.Thought(live = false, count = 1)

    fun thought(live: Boolean): FeedLabel.Thought = if (live) THINKING else THOUGHT

    fun thoughtLabel(head: String): FeedLabel = FeedLabels.compact(FeedLabels.liveThoughtLine(head)).let { if (it.isEmpty()) THOUGHT else FeedLabel.Said(it) }

    private fun callState(status: Lifecycle): CallState =
      when (status) {
        Lifecycle.InProgress -> CallState.Running
        Lifecycle.Failed -> CallState.Failed
        Lifecycle.Declined -> CallState.Declined
        Lifecycle.Stopped -> CallState.Stopped
        else -> CallState.Ran
      }

    fun readLabel(path: String?, more: Int): FeedLabel.Read = FeedLabel.Read(path?.trim()?.ifEmpty { null }, more)

    private val QUERY_KEYS = listOf("pattern", "query", "searchTerm", "regex", "grep", "needle")
    private val GLOB_KEYS = listOf("glob", "globPattern", "include", "filePattern")
    private val TARGET_KEYS = listOf("path", "directory", "dir", "cwd", "root")

    fun searchLabel(input: ToolInput?): FeedLabel.Search? {
      if (input == null) return null
      val query = QUERY_KEYS.firstNotNullOfOrNull { input[it]?.trim()?.takeIf(String::isNotEmpty) }
      val glob = GLOB_KEYS.firstNotNullOfOrNull { input[it]?.trim()?.takeIf(String::isNotEmpty) }
      val target = TARGET_KEYS.firstNotNullOfOrNull { input[it]?.trim()?.takeIf(String::isNotEmpty) }
      if (query == null && glob == null && target == null) return null
      return FeedLabel.Search(query, glob, target)
    }
  }
}

internal class QuestionAnswerView(val heading: String, val answerText: String)

internal object ActivityFactory {
  private val TOOL_NAME_SEPARATORS = Regex("[_\\s-]")
  private val GREP_WORD = Regex("\\bgrep\\b", RegexOption.IGNORE_CASE)
  private val CODE_SEARCH_TOOLS = setOf("find", "grep", "glob", "rg", "ls")

  fun create(key: String, itemId: ItemId, item: TurnItem, source: ThreadId? = null): Activity {
    val header = item.header
    val toolLike = isToolLike(item)
    val prominent = isProminent(item) || (item is TurnItem.Error && header.status == ItemStatus.Failed)
    val lifecycle = if (header.awaitingApproval) Lifecycle.Stopped else lifecycle(item)
    val command = (item as? TurnItem.CommandExecution)?.input
    val input = (item as? TurnItem.DynamicTool)?.let { ToolInput.read(it.input) }
    val dynamicClass = (item as? TurnItem.DynamicTool)?.let { classifyDynamic(it, input) }
    val files =
      when (item) {
        is TurnItem.FileChange -> item.paths
        is TurnItem.DynamicTool -> if (dynamicClass == WorkAction.Read || dynamicClass == WorkAction.Edit) input?.paths.orEmpty() else emptyList()
        else -> emptyList()
      }
    val displayFailure = !header.awaitingApproval && displayFailure(item, lifecycle)
    val baseStatus = if (header.awaitingApproval) ActivityStatus.Neutral else baseStatus(item, toolLike)
    val usageLimit = item is TurnItem.Error && item.failureClass == "usage_limit"
    val status = if (!usageLimit && displayFailure) ActivityStatus.Failure else baseStatus
    val questionAnswer =
      (item as? TurnItem.UserInputRequest)?.answer?.let { answer -> AnswerInput.read(answer)?.let { questionAnswerView(it, item.questions) } }
    return Activity(
      key = key,
      itemId = itemId,
      item = item,
      summary = summary(item, dynamicClass, files, input),
      rawDetail = preview(item),
      kind = kind(item, dynamicClass),
      toolLike = toolLike,
      prominent = prominent,
      status = status,
      lifecycle = lifecycle,
      displayFailure = displayFailure,
      action = action(item, dynamicClass, files),
      files = files,
      command = command,
      questionAnswer = questionAnswer,
      input = input,
      source = source,
    )
  }

  fun isToolLike(item: TurnItem): Boolean =
    item is TurnItem.Reasoning ||
      item is TurnItem.CommandExecution ||
      item is TurnItem.FileChange ||
      item is TurnItem.FileSearch ||
      item is TurnItem.WebSearch ||
      item is TurnItem.ApprovalRequest ||
      item is TurnItem.UserInputRequest ||
      item is TurnItem.DynamicTool ||
      item is TurnItem.Subagent

  fun isProminent(item: TurnItem): Boolean =
    item is TurnItem.Fork ||
      item is TurnItem.ThreadCreated ||
      item is TurnItem.SystemNotice ||
      item is TurnItem.ProposedPlan ||
      item is TurnItem.SecretRequest ||
      item is TurnItem.FeedbackRequest ||
      item is TurnItem.HandoffRequest ||
      item is TurnItem.LinkRequest ||
      item is TurnItem.Unknown

  private fun lifecycle(item: TurnItem): Lifecycle =
    when (item.header.status) {
      ItemStatus.Pending, ItemStatus.Running, ItemStatus.Waiting -> Lifecycle.InProgress
      ItemStatus.Idle -> Lifecycle.Idle
      ItemStatus.Completed, ItemStatus.Unknown -> Lifecycle.Completed
      ItemStatus.Failed -> Lifecycle.Failed
      ItemStatus.Cancelled, ItemStatus.Interrupted -> if (item.header.declined) Lifecycle.Declined else Lifecycle.Stopped
    }

  private fun baseStatus(item: TurnItem, toolLike: Boolean): ActivityStatus? {
    val status = item.header.status
    return when {
      item is TurnItem.Notification -> if (item.outcome == "failed") ActivityStatus.Failure else null
      item is TurnItem.Error ->
        when (status) {
          ItemStatus.Failed -> if (item.failureClass == "usage_limit") ActivityStatus.Neutral else ActivityStatus.Failure
          ItemStatus.Completed -> ActivityStatus.Success
          else -> ActivityStatus.Neutral
        }
      !toolLike -> null
      status == ItemStatus.Failed -> ActivityStatus.Failure
      status == ItemStatus.Completed -> ActivityStatus.Success
      else -> ActivityStatus.Neutral
    }
  }

  private fun displayFailure(item: TurnItem, lifecycle: Lifecycle): Boolean {
    if (lifecycle == Lifecycle.Failed || lifecycle == Lifecycle.Declined) return true
    return when (item) {
      is TurnItem.CommandExecution -> if (item.exitCode != null) item.exitCode != 0 else item.outputIndicatesFailure
      else -> false
    }
  }

  private fun classifyDynamic(item: TurnItem.DynamicTool, input: ToolInput?): WorkAction {
    val kind = input?.get("kind")?.lowercase()
    val name = item.toolName?.trim()?.takeIf { it.isNotEmpty() && !it.contains("__") && !it.contains('.') && !it.contains('/') }
      ?.replace(TOOL_NAME_SEPARATORS, "")?.lowercase()
    return when {
      kind == "execute" -> WorkAction.Command
      kind == "edit" || kind == "move" || kind == "delete" || kind == "write" -> WorkAction.Edit
      kind == "search" || name in CODE_SEARCH_TOOLS -> WorkAction.CodeSearch
      kind == "read" -> WorkAction.Read
      name == "terminal" || name == "bash" || name == "shell" -> WorkAction.Command
      name == "read" || name == "readfile" -> WorkAction.Read
      name == "edit" || name == "write" || name == "multiedit" || name == "applypatch" -> WorkAction.Edit
      else -> WorkAction.Tool
    }
  }

  private fun action(item: TurnItem, dynamicClass: WorkAction?, files: List<String>): WorkAction =
    when (item) {
      is TurnItem.ThreadCreated -> WorkAction.ThreadCreate
      is TurnItem.ApprovalRequest -> if (item.requestKind == RequestKind.FileRead) WorkAction.Read else WorkAction.Tool
      is TurnItem.UserInputRequest -> WorkAction.Tool
      is TurnItem.CommandExecution -> WorkAction.Command
      is TurnItem.FileChange -> WorkAction.Edit
      is TurnItem.WebSearch -> if (item.header.title?.contains(GREP_WORD) == true) WorkAction.CodeSearch else WorkAction.WebSearch
      is TurnItem.FileSearch -> WorkAction.CodeSearch
      is TurnItem.DynamicTool -> dynamicClass ?: WorkAction.Tool
      is TurnItem.Reasoning, is TurnItem.Subagent -> WorkAction.Tool
      else -> if (files.isNotEmpty()) WorkAction.Edit else WorkAction.Update
    }

  private fun kind(item: TurnItem, dynamicClass: WorkAction?): WorkKind =
    when (item) {
      is TurnItem.Reasoning -> WorkKind.Reasoning
      is TurnItem.CommandExecution -> WorkKind.Command
      is TurnItem.FileChange -> WorkKind.Edit
      is TurnItem.FileSearch -> WorkKind.Search
      is TurnItem.WebSearch -> WorkKind.Web
      is TurnItem.DynamicTool ->
        when (dynamicClass) {
          WorkAction.Read -> WorkKind.Read
          WorkAction.CodeSearch, WorkAction.WebSearch -> WorkKind.Search
          WorkAction.Command -> WorkKind.Command
          WorkAction.Edit -> WorkKind.Edit
          else -> WorkKind.Tool
        }
      is TurnItem.Subagent, is TurnItem.Notification -> WorkKind.Agent
      is TurnItem.SystemNotice -> if (item.level == NoticeLevel.Info) WorkKind.Tool else WorkKind.Warning
      is TurnItem.Error ->
        if (item.failureClass == "usage_limit") WorkKind.Warning else WorkKind.Alert
      is TurnItem.RunInterruptRequest, is TurnItem.RunInterruptResult -> WorkKind.Warning
      is TurnItem.ApprovalRequest, is TurnItem.UserInputRequest, is TurnItem.FeedbackRequest, is TurnItem.SecretRequest -> WorkKind.Message
      else -> WorkKind.Tool
    }

  private fun summary(item: TurnItem, dynamicClass: WorkAction?, files: List<String>, input: ToolInput?): FeedLabel {
    when (item) {
      is TurnItem.Notification -> return FeedLabel.Said(item.summary)
      is TurnItem.SystemNotice -> return FeedLabel.Said(item.message)
      is TurnItem.Compaction -> return compactionLabel(item)
      else -> {}
    }
    val title = item.header.title
    if (item.header.awaitingApproval) {
      val name = when (item) {
        is TurnItem.CommandExecution -> item.description ?: item.input
        is TurnItem.DynamicTool -> item.toolName
        else -> files.firstOrNull()
      }
      return FeedLabel.StoppedBeforeApproval((name ?: title)?.let(FeedLabels::compact))
    }
    if (item is TurnItem.Subagent) return title?.let { FeedLabel.Said(FeedLabels.formatSubagentTitle(it)) } ?: FeedLabel.Stock.Subagent
    if (title != null) return FeedLabel.Said(title.replaceFirstChar { it.uppercaseChar() })
    return when (item) {
      is TurnItem.Reasoning -> Activity.THINKING
      is TurnItem.CommandExecution -> FeedLabel.Stock.Command
      is TurnItem.FileChange -> FeedLabel.Changed(item.fileName, item.paths.size)
      is TurnItem.FileSearch -> item.pattern?.let { FeedLabel.Search(null, it, null) } ?: FeedLabel.Stock.FileSearch
      is TurnItem.WebSearch -> FeedLabel.Stock.WebSearch
      is TurnItem.ApprovalRequest -> FeedLabel.Stock.ApprovalRequested
      is TurnItem.UserInputRequest -> FeedLabel.Stock.InputRequested
      is TurnItem.RunInterruptRequest -> FeedLabel.Stock.InterruptRequested
      is TurnItem.RunInterruptResult -> FeedLabel.Stock.RunInterrupted
      is TurnItem.Error -> if (item.failureClass == "usage_limit") FeedLabel.Stock.UsageLimit else FeedLabel.Stock.ProviderError
      is TurnItem.Handoff -> FeedLabel.Stock.Handoff
      is TurnItem.Fork -> FeedLabel.Stock.Fork
      is TurnItem.ThreadCreated -> FeedLabel.Stock.ThreadCreated
      is TurnItem.SecretRequest -> FeedLabel.Said(item.label)
      is TurnItem.FeedbackRequest -> FeedLabel.Stock.FeedbackRequest
      is TurnItem.HandoffRequest -> FeedLabel.Stock.MoveThread
      is TurnItem.LinkRequest -> FeedLabel.Stock.LinkAccount
      is TurnItem.DynamicTool ->
        when (dynamicClass) {
          WorkAction.Read -> Activity.readLabel(files.firstOrNull(), 0)
          WorkAction.CodeSearch, WorkAction.WebSearch -> Activity.searchLabel(input) ?: toolName(item)
          else -> toolName(item)
        }
      is TurnItem.ProposedPlan -> FeedLabel.Stock.ProposedPlan
      is TurnItem.UserMessage -> FeedLabel.Stock.UserMessage
      is TurnItem.AssistantMessage -> FeedLabel.Stock.AssistantMessage
      is TurnItem.Unknown -> FeedLabel.Unknown(item.type)
      is TurnItem.Notification, is TurnItem.SystemNotice, is TurnItem.Compaction, is TurnItem.Subagent, is TurnItem.TodoList, is TurnItem.Checkpoint -> FeedLabel.Said("")
    }
  }

  private fun toolName(item: TurnItem.DynamicTool): FeedLabel = item.toolName?.let(FeedLabel::Said) ?: FeedLabel.Stock.ToolCall

  fun compactionLabel(item: TurnItem.Compaction): FeedLabel.Compaction {
    val status = item.header.status
    val state =
      when {
        status == ItemStatus.Failed -> CompactionState.Failed
        status == ItemStatus.Cancelled || status == ItemStatus.Interrupted -> CompactionState.Stopped
        status.isActive -> CompactionState.Running
        else -> CompactionState.Done
      }
    val counted = state == CompactionState.Done && item.beforeTokens != null && item.afterTokens != null
    return FeedLabel.Compaction(state, item.beforeTokens.takeIf { counted }, item.afterTokens.takeIf { counted })
  }

  private fun preview(item: TurnItem): String? =
    when (item) {
      is TurnItem.Reasoning -> null
      is TurnItem.CommandExecution -> item.input.ifEmpty { null }
      is TurnItem.FileChange -> item.fileName
      is TurnItem.FileSearch -> item.pattern
      is TurnItem.WebSearch -> item.patterns.takeIf { it.isNotEmpty() }?.joinToString(", ")
      is TurnItem.ApprovalRequest -> item.prompt
      is TurnItem.UserInputRequest -> item.questions.joinToString(" · ") { it.question }.ifEmpty { null }
      is TurnItem.RunInterruptRequest -> item.message
      is TurnItem.RunInterruptResult -> item.message
      is TurnItem.SystemNotice -> item.message.ifEmpty { null }
      is TurnItem.Error -> item.message
      is TurnItem.Compaction -> null
      is TurnItem.Handoff -> item.summary
      is TurnItem.Fork -> item.targetThreadId.value
      is TurnItem.ThreadCreated -> item.targetThreadId.value
      is TurnItem.SecretRequest -> item.reason
      is TurnItem.LinkRequest -> item.reason
      is TurnItem.FeedbackRequest -> item.subject
      is TurnItem.HandoffRequest -> item.label
      is TurnItem.Subagent -> item.result ?: item.progress ?: item.prompt
      is TurnItem.DynamicTool -> null
      is TurnItem.Notification -> null
      is TurnItem.ProposedPlan, is TurnItem.TodoList, is TurnItem.Checkpoint -> null
      is TurnItem.UserMessage -> item.text.ifEmpty { null }
      is TurnItem.AssistantMessage -> null
      is TurnItem.Unknown -> null
    }

  private fun questionAnswerView(answer: AnswerInput, questions: List<Question>): QuestionAnswerView {
    val heading =
      answer.questionTexts?.map(FeedLabels::collapseWhitespace)?.filter { it.isNotEmpty() }?.joinToString(" · ")
        ?: questions.joinToString(" · ") { it.question }
    val answerText =
      answer.answers.joinToString("\n") { (questionId, rendered) ->
        val question = questions.firstOrNull { it.id == questionId }?.question
        if (question != null) "$question\n$rendered" else rendered
      }
    return QuestionAnswerView(heading, answerText)
  }
}

private fun evidenceOf(item: TurnItem, source: ThreadId?): EvidenceRef? {
  val header = item.header
  val running = header.status.isActive || header.status == ItemStatus.Idle
  val at = if (running) 0L else header.updatedAt.orElse(header.completedAt).orElse(header.startedAt).epochMs
  return when (item) {
    is TurnItem.CommandExecution -> EvidenceRef(EvidenceKind.Command, at, fetches = running || item.detail is Detail.Clipped, running = running, source = source)
    is TurnItem.FileChange -> EvidenceRef(EvidenceKind.FileChange, at, fetches = true, running = running, source = source)
    is TurnItem.FileSearch -> EvidenceRef(EvidenceKind.FileSearch, at, fetches = true, running = running, source = source)
    is TurnItem.WebSearch -> EvidenceRef(EvidenceKind.WebSearch, at, fetches = true, running = running, source = source)
    is TurnItem.DynamicTool -> EvidenceRef(EvidenceKind.Tool, at, fetches = !item.outputExpired, running = running, local = item.input, source = source, outputExpired = item.outputExpired)
    is TurnItem.Reasoning -> if (item.detail is Detail.Clipped) EvidenceRef(EvidenceKind.Reasoning, at, fetches = true, running = false, source = source) else null
    else -> null
  }
}

private fun FeedLabel.compacted(): FeedLabel = if (this is FeedLabel.Said) FeedLabel.Said(FeedLabels.compact(text)) else this
