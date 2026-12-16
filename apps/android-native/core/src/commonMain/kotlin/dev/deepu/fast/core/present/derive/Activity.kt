package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.NoticeLevel
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.TodoStepStatus
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.FeedLabels
import dev.deepu.fast.core.present.WorkKind

internal enum class Lifecycle { InProgress, Idle, Completed, Failed, Declined, Stopped }

internal enum class ActivityStatus { Success, Failure, Neutral }

internal enum class ToolAction { Read, Edit, Command, ThreadCreate, FileSearch, CodeSearch, Search, Other, Update }

internal class Activity(
  val key: String,
  val itemId: ItemId,
  val item: TurnItem,
  val summary: String,
  private val rawDetail: String?,
  val kind: WorkKind,
  val toolLike: Boolean,
  val prominent: Boolean,
  val status: ActivityStatus?,
  val lifecycle: Lifecycle,
  val displayFailure: Boolean,
  val action: ToolAction,
  val files: List<String>,
  val command: String?,
  val questionAnswer: QuestionAnswerView?,
  private val input: JsonTree?,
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
        )
        .also { settledCopy = it }
  }

  private var cachedRowLabel: String? = null
  val rowLabel: String
    get() = cachedRowLabel ?: computeRowLabel().also { cachedRowLabel = it }

  private fun computeRowLabel(): String {
    if (item is TurnItem.Fork) return summary
    questionAnswer?.heading?.let { if (it.isNotEmpty()) return FeedLabels.compact(it) }
    if (!command.isNullOrBlank()) return FeedLabels.compact(FeedLabels.commandDisplayText(command))
    commandlessLabel(Lifecycle.Completed)?.let { return it }
    if (item is TurnItem.FileSearch) return summary
    if (action == ToolAction.CodeSearch || action == ToolAction.Search) {
      if (item is TurnItem.DynamicTool) searchLabel(input)?.let { return it }
    }
    if (action == ToolAction.Read && item is TurnItem.DynamicTool) {
      val first = files.firstOrNull() ?: return "Read file"
      return readLabel(first, files.size - 1)
    }
    val isSearch = action == ToolAction.CodeSearch || action == ToolAction.Search || action == ToolAction.FileSearch
    val preview =
      command
        ?: (if (isSearch) null else workDetail)
        ?: when (files.size) {
          0 -> null
          1 -> files[0]
          else -> "${files[0]} +${files.size - 1} more"
        }
    return preview?.let { FeedLabels.compact(it).ifEmpty { summary } } ?: summary
  }

  private val workDetail: String?
    get() =
      when (item) {
        is TurnItem.CommandExecution, is TurnItem.FileChange, is TurnItem.DynamicTool, is TurnItem.Checkpoint -> null
        else -> detail
      }

  fun commandlessLabel(status: Lifecycle): String? {
    if (item !is TurnItem.CommandExecution || item.input.isNotBlank()) return null
    val title = item.header.title
    return if (title == null || title in GENERIC_COMMAND_TITLES) genericCommandLabel(status) else null
  }

  fun liveSummary(presentTense: Boolean): String {
    val status = liveStatus(presentTense)
    if (isReasoning) {
      val text = thoughtHead?.trim().orEmpty()
      return FeedLabels.compact(text.ifEmpty { if (status == Lifecycle.InProgress) "Thinking" else "Thought" })
    }
    val command = command?.trim()
    if (!command.isNullOrEmpty()) {
      val program = FeedLabels.commandProgramName(command) ?: return genericCommandLabel(status)
      return when (status) {
        Lifecycle.InProgress -> "Running $program"
        Lifecycle.Failed -> "Failed $program"
        Lifecycle.Declined -> "Declined $program"
        Lifecycle.Stopped -> "Stopped $program"
        else -> "Ran $program"
      }
    }
    return commandlessLabel(status) ?: FeedLabels.compact(detail ?: summary)
  }

  fun singleCallLabel(): String {
    if (isReasoning) return FeedLabels.compact(thoughtHead.orEmpty()).ifEmpty { "Thought" }
    val command = command?.trim()
    return if (!command.isNullOrEmpty()) FeedLabels.truncate(command, FeedLabels.LABEL_MAX_LENGTH) else summary
  }

  private fun liveStatus(presentTense: Boolean): Lifecycle =
    when (lifecycle) {
      Lifecycle.Failed, Lifecycle.Declined, Lifecycle.Stopped, Lifecycle.Idle -> lifecycle
      else -> if (presentTense || lifecycle == Lifecycle.InProgress) Lifecycle.InProgress else Lifecycle.Completed
    }

  companion object {
    const val LIVE_THOUGHT_CHARS = 4_000
    private val GENERIC_COMMAND_TITLES = setOf("Ran command", "Run command", "Command")

    fun genericCommandLabel(status: Lifecycle): String =
      when (status) {
        Lifecycle.InProgress -> "Running command"
        Lifecycle.Failed -> "Failed command"
        Lifecycle.Declined -> "Declined command"
        Lifecycle.Stopped -> "Stopped command"
        else -> "Ran command"
      }

    fun readLabel(path: String, extra: Int): String {
      val trimmed = path.trim()
      if (trimmed.isEmpty()) return if (extra > 0) "Read file +$extra more" else "Read file"
      return if (extra > 0) "Read $trimmed +$extra more" else "Read $trimmed"
    }

    private val QUERY_KEYS = listOf("pattern", "query", "searchTerm", "regex", "grep", "needle")
    private val GLOB_KEYS = listOf("glob", "globPattern", "include", "filePattern")
    private val TARGET_KEYS = listOf("path", "directory", "dir", "cwd", "root")

    fun searchLabel(input: JsonTree?): String? {
      val record = input as? JsonTree.Obj ?: return null
      val query = QUERY_KEYS.firstNotNullOfOrNull { record.string(it)?.trim()?.takeIf(String::isNotEmpty) }
      val glob = GLOB_KEYS.firstNotNullOfOrNull { record.string(it)?.trim()?.takeIf(String::isNotEmpty) }
      val target = TARGET_KEYS.firstNotNullOfOrNull { record.string(it)?.trim()?.takeIf(String::isNotEmpty) }
      return when {
        query != null && target != null -> "Searched $query in $target"
        glob != null && target != null -> "Searched files $glob in $target"
        glob != null -> "Searched files $glob"
        query != null -> "Searched $query"
        target != null -> "Searched in $target"
        else -> null
      }
    }

    private val PATH_KEYS = setOf("path", "file_path", "filePath", "filename", "file", "paths", "files", "notebook_path", "target_file")

    fun collectPaths(input: JsonTree?): List<String> {
      val out = ArrayList<String>()
      collect(input, out, 0)
      return out
    }

    private fun collect(element: JsonTree?, out: MutableList<String>, depth: Int) {
      if (element == null || depth > 3) return
      when (element) {
        is JsonTree.Obj ->
          for ((key, value) in element.members) {
            if (key in PATH_KEYS) {
              when (value) {
                is JsonTree.Str -> if (value.value.isNotBlank() && value.value !in out) out.add(value.value)
                is JsonTree.Arr ->
                  value.items.forEach {
                    if (it is JsonTree.Str && it.value.isNotBlank() && it.value !in out) out.add(it.value)
                  }
                else -> {}
              }
            } else if (value is JsonTree.Obj || value is JsonTree.Arr) {
              collect(value, out, depth + 1)
            }
          }
        is JsonTree.Arr -> element.items.forEach { collect(it, out, depth + 1) }
        else -> {}
      }
    }
  }
}

internal class QuestionAnswerView(val heading: String, val answerText: String)

internal object ActivityFactory {
  private val TOOL_NAME_SEPARATORS = Regex("[_\\s-]")
  private val GREP_WORD = Regex("\\bgrep\\b", RegexOption.IGNORE_CASE)
  private val CODE_SEARCH_TOOLS = setOf("find", "grep", "glob", "rg", "ls")

  fun create(key: String, itemId: ItemId, item: TurnItem): Activity {
    val header = item.header
    val toolLike = isToolLike(item)
    val prominent = isProminent(item) || (item is TurnItem.Error && header.status == ItemStatus.Failed)
    val lifecycle = lifecycle(item)
    val command = (item as? TurnItem.CommandExecution)?.input
    val input = (item as? TurnItem.DynamicTool)?.let { JsonTree.parse(it.input) }
    val dynamicClass = (item as? TurnItem.DynamicTool)?.let { classifyDynamic(it, input) }
    val files =
      when (item) {
        is TurnItem.FileChange -> item.paths
        is TurnItem.DynamicTool -> if (dynamicClass == ToolAction.Read || dynamicClass == ToolAction.Edit) Activity.collectPaths(input) else emptyList()
        else -> emptyList()
      }
    val displayFailure = displayFailure(item, lifecycle)
    val baseStatus = baseStatus(item, toolLike)
    val usageLimit = item is TurnItem.Error && item.failureClass == "usage_limit"
    val status = if (!usageLimit && displayFailure) ActivityStatus.Failure else baseStatus
    val questionAnswer =
      (item as? TurnItem.UserInputRequest)?.answer?.let { answer -> (JsonTree.parse(answer) as? JsonTree.Obj)?.let { questionAnswerView(it, item.questions) } }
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

  private fun classifyDynamic(item: TurnItem.DynamicTool, input: JsonTree?): ToolAction {
    val kind = (input as? JsonTree.Obj)?.string("kind")?.lowercase()
    val name = item.toolName?.trim()?.takeIf { it.isNotEmpty() && !it.contains("__") && !it.contains('.') && !it.contains('/') }
      ?.replace(TOOL_NAME_SEPARATORS, "")?.lowercase()
    return when {
      kind == "execute" -> ToolAction.Command
      kind == "edit" || kind == "move" || kind == "delete" || kind == "write" -> ToolAction.Edit
      kind == "search" || name in CODE_SEARCH_TOOLS -> ToolAction.CodeSearch
      kind == "read" -> ToolAction.Read
      name == "terminal" || name == "bash" || name == "shell" -> ToolAction.Command
      name == "read" || name == "readfile" -> ToolAction.Read
      name == "edit" || name == "write" || name == "multiedit" || name == "applypatch" -> ToolAction.Edit
      else -> ToolAction.Other
    }
  }

  private fun action(item: TurnItem, dynamicClass: ToolAction?, files: List<String>): ToolAction =
    when (item) {
      is TurnItem.ThreadCreated -> ToolAction.ThreadCreate
      is TurnItem.ApprovalRequest -> if (item.requestKind == RequestKind.FileRead) ToolAction.Read else ToolAction.Other
      is TurnItem.UserInputRequest -> ToolAction.Other
      is TurnItem.CommandExecution -> ToolAction.Command
      is TurnItem.FileChange -> ToolAction.Edit
      is TurnItem.WebSearch -> if (item.header.title?.contains(GREP_WORD) == true) ToolAction.CodeSearch else ToolAction.Search
      is TurnItem.FileSearch -> ToolAction.CodeSearch
      is TurnItem.DynamicTool -> dynamicClass ?: ToolAction.Other
      is TurnItem.Reasoning, is TurnItem.Subagent -> ToolAction.Other
      else -> if (files.isNotEmpty()) ToolAction.Edit else ToolAction.Update
    }

  private fun kind(item: TurnItem, dynamicClass: ToolAction?): WorkKind =
    when (item) {
      is TurnItem.Reasoning -> WorkKind.Reasoning
      is TurnItem.CommandExecution -> WorkKind.Command
      is TurnItem.FileChange -> WorkKind.Edit
      is TurnItem.FileSearch -> WorkKind.Search
      is TurnItem.WebSearch -> WorkKind.Web
      is TurnItem.DynamicTool ->
        when (dynamicClass) {
          ToolAction.Read -> WorkKind.Read
          ToolAction.CodeSearch, ToolAction.Search -> WorkKind.Search
          ToolAction.Command -> WorkKind.Command
          ToolAction.Edit -> WorkKind.Edit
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

  private fun summary(item: TurnItem, dynamicClass: ToolAction?, files: List<String>, input: JsonTree?): String {
    when (item) {
      is TurnItem.Notification -> return item.summary
      is TurnItem.SystemNotice -> return item.message
      is TurnItem.Compaction -> return compactionLabel(item)
      else -> {}
    }
    val title = item.header.title
    if (item is TurnItem.Subagent) return FeedLabels.formatSubagentTitle(title ?: "Subagent")
    if (title != null) return title.replaceFirstChar { it.uppercaseChar() }
    return when (item) {
      is TurnItem.Reasoning -> "Thinking"
      is TurnItem.CommandExecution -> "Command"
      is TurnItem.FileChange -> if (item.paths.size > 1) "Changed ${item.paths.size} files" else "Changed ${item.fileName}"
      is TurnItem.FileSearch -> item.pattern?.let { "Searched files $it" } ?: "Searched files"
      is TurnItem.WebSearch -> "Searched the web"
      is TurnItem.ApprovalRequest -> "Approval requested"
      is TurnItem.UserInputRequest -> "Input requested"
      is TurnItem.Checkpoint -> "Checkpoint captured"
      is TurnItem.RunInterruptRequest -> "Interrupt requested"
      is TurnItem.RunInterruptResult -> "Run interrupted"
      is TurnItem.Error -> if (item.failureClass == "usage_limit") "Usage limit reached" else "Provider error"
      is TurnItem.Handoff -> "Context handed off"
      is TurnItem.Fork -> "Thread forked"
      is TurnItem.ThreadCreated -> "Thread created"
      is TurnItem.SecretRequest -> item.label
      is TurnItem.FeedbackRequest -> "Feedback request"
      is TurnItem.HandoffRequest -> "Move this thread"
      is TurnItem.LinkRequest -> "Link account"
      is TurnItem.DynamicTool ->
        when (dynamicClass) {
          ToolAction.Read -> Activity.readLabel(files.firstOrNull() ?: "", 0)
          ToolAction.CodeSearch, ToolAction.Search -> Activity.searchLabel(input) ?: item.toolName ?: "Tool call"
          else -> item.toolName ?: "Tool call"
        }
      is TurnItem.ProposedPlan -> "Proposed plan"
      is TurnItem.TodoList -> "Plan updated"
      is TurnItem.UserMessage -> "User message"
      is TurnItem.AssistantMessage -> "Assistant message"
      is TurnItem.Unknown -> item.type.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
      is TurnItem.Notification, is TurnItem.SystemNotice, is TurnItem.Compaction, is TurnItem.Subagent -> ""
    }
  }

  fun compactionLabel(item: TurnItem.Compaction): String =
    when {
      item.header.status == ItemStatus.Failed -> "Context compaction failed"
      item.header.status == ItemStatus.Cancelled || item.header.status == ItemStatus.Interrupted -> "Context compaction stopped"
      item.header.status.isActive -> "Compacting context"
      item.beforeTokens != null && item.afterTokens != null ->
        "Context compacted ${FeedLabels.formatTokens(item.beforeTokens)} → ${FeedLabels.formatTokens(item.afterTokens)} tokens"
      else -> "Context compacted"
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
      is TurnItem.Checkpoint -> if (item.fileCount == 1) "1 changed file" else "${item.fileCount} changed files"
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
      is TurnItem.ProposedPlan -> null
      is TurnItem.TodoList -> "${item.steps.count { it.status == TodoStepStatus.Completed }}/${item.steps.size} completed"
      is TurnItem.UserMessage -> item.text.ifEmpty { null }
      is TurnItem.AssistantMessage -> null
      is TurnItem.Unknown -> null
    }

  private fun questionAnswerView(answer: JsonTree.Obj, questions: List<Question>): QuestionAnswerView {
    val texts = answer.obj("questionTextById")
    val heading =
      texts?.members?.values?.mapNotNull { (it as? JsonTree.Str)?.value?.let(FeedLabels::collapseWhitespace) }
        ?.filter { it.isNotEmpty() }?.joinToString(" · ")
        ?: questions.joinToString(" · ") { it.question }
    val answers = answer.obj("answers")
    val answerText =
      answers?.members?.entries?.joinToString("\n") { (questionId, value) ->
        val question = questions.firstOrNull { it.id == questionId }?.question
        val rendered =
          when (value) {
            is JsonTree.Arr -> value.items.mapNotNull(::scalarText).joinToString(", ")
            else -> scalarText(value) ?: ""
          }
        if (question != null) "$question\n$rendered" else rendered
      } ?: ""
    return QuestionAnswerView(heading, answerText)
  }

  private fun scalarText(value: JsonTree): String? =
    when (value) {
      is JsonTree.Str -> value.value
      is JsonTree.Num -> value.text
      is JsonTree.Bool -> value.value.toString()
      JsonTree.Null -> "null"
      else -> null
    }
}
