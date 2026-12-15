package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.DeferredWork
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Omission
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.QuestionOption
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TodoStep
import dev.deepu.fast.core.domain.TurnItem

internal object ItemKeys : KeyTable() {
  val id = key("id")
  val runId = key("runId")
  val nodeId = key("nodeId")
  val providerTurnId = key("providerTurnId")
  val parentItemId = key("parentItemId")
  val ordinal = key("ordinal")
  val status = key("status")
  val title = key("title")
  val startedAt = key("startedAt")
  val updatedAt = key("updatedAt")
  val completedAt = key("completedAt")
  val toolNonExecutionKind = key("toolNonExecutionKind")
  val deferredWork = key("deferredWork")
  val type = key("type")
  val messageId = key("messageId")
  val text = key("text")
  val textOmitted = key("textOmitted")
  val streaming = key("streaming")
  val attachments = key("attachments")
  val inputIntent = key("inputIntent")
  val createdBy = key("createdBy")
  val creationSource = key("creationSource")
  val freshContext = key("freshContext")
  val modelSwitch = key("modelSwitch")
  val phase = key("phase")
  val delivery = key("delivery")
  val planId = key("planId")
  val markdown = key("markdown")
  val steps = key("steps")
  val requestId = key("requestId")
  val questions = key("questions")
  val responseMode = key("responseMode")
  val questionAnswer = key("questionAnswer")
  val fileName = key("fileName")
  val additions = key("additions")
  val deletions = key("deletions")
  val changes = key("changes")
  val input = key("input")
  val exitCode = key("exitCode")
  val outputIndicatesFailure = key("outputIndicatesFailure")
  val outputOmitted = key("outputOmitted")
  val pattern = key("pattern")
  val patterns = key("patterns")
  val requestKind = key("requestKind")
  val prompt = key("prompt")
  val promptOmitted = key("promptOmitted")
  val reason = key("reason")
  val appName = key("appName")
  val options = key("options")
  val checkpointId = key("checkpointId")
  val files = key("files")
  val filesTotal = key("filesTotal")
  val filesOmitted = key("filesOmitted")
  val message = key("message")
  val level = key("level")
  val failure = key("failure")
  val beforeTokenCount = key("beforeTokenCount")
  val afterTokenCount = key("afterTokenCount")
  val summary = key("summary")
  val targetThreadId = key("targetThreadId")
  val label = key("label")
  val acceptedLabel = key("acceptedLabel")
  val preview = key("preview")
  val subagentId = key("subagentId")
  val origin = key("origin")
  val providerInstanceId = key("providerInstanceId")
  val childThreadId = key("childThreadId")
  val progress = key("progress")
  val result = key("result")
  val resultOmitted = key("resultOmitted")
  val toolName = key("toolName")
  val source = key("source")
  val outcome = key("outcome")
  val detail = key("detail")
  val detailTruncated = key("detailTruncated")

  init {
    skip(
      "acceptedEnvironmentId", "acceptedHandoffId", "completionWake", "context", "contextHandoffId", "continuationPrompt",
      "conversationTrace", "diffStr", "driver", "environmentId", "explanation", "feedbackStatus", "fields", "fromModelSelections",
      "fromProviderInstanceIds", "fromProviderThreadIds", "fullAccessOverride", "handoffStatus", "hint", "idleCompaction",
      "linkStatus", "linkedAccess", "linkedEnvironmentId", "linkedLabel", "linkedSender", "mcpSignIn", "monitor", "nativeItemRef",
      "newStr", "oldStr", "output", "placeholder", "projectId", "providerThreadId", "pushHooks", "remoteChild", "requestedAccess",
      "results", "retry", "scheduledTaskId", "scopeId", "secretStatus", "senderThreadId", "sourceRunId", "strategy", "targetModel",
      "targetProviderInstanceId", "targetRunId", "threadId", "toModel", "toProviderInstanceId", "toProviderThreadId", "toolIcon",
      "toolSource", "toolSurface", "unresponsiveAt", "url", "viewedImagePath", "workflowScript",
    )
  }
}

internal object ItemTypes : KeyTable() {
  val notification = key("notification")
  val userMessage = key("user_message")
  val assistantMessage = key("assistant_message")
  val reasoning = key("reasoning")
  val proposedPlan = key("proposed_plan")
  val todoList = key("todo_list")
  val userInputRequest = key("user_input_request")
  val fileChange = key("file_change")
  val commandExecution = key("command_execution")
  val fileSearch = key("file_search")
  val webSearch = key("web_search")
  val approvalRequest = key("approval_request")
  val checkpoint = key("checkpoint")
  val runInterruptRequest = key("run_interrupt_request")
  val runInterruptResult = key("run_interrupt_result")
  val systemNotice = key("system_notice")
  val error = key("error")
  val compaction = key("compaction")
  val handoff = key("handoff")
  val fork = key("fork")
  val threadCreated = key("thread_created")
  val secretRequest = key("secret_request")
  val linkRequest = key("link_request")
  val feedbackRequest = key("feedback_request")
  val handoffRequest = key("handoff_request")
  val subagent = key("subagent")
  val dynamicTool = key("dynamic_tool")
}

internal object DeferredKeys : KeyTable() {
  val cursor = key("cursor")
  val itemCount = key("itemCount")
  val lastOrdinal = key("lastOrdinal")
  val deferredTurn = key("deferredTurn")
}

internal object ModelSwitchKeys : KeyTable() {
  val to = key("to")

  init {
    skip("from")
  }
}

internal object StepKeys : KeyTable() {
  val text = key("text")
  val status = key("status")

  init {
    skip("durationAnchorAt", "durationMs", "id")
  }
}

internal object QuestionKeys : KeyTable() {
  val id = key("id")
  val header = key("header")
  val question = key("question")
  val options = key("options")
  val multiSelect = key("multiSelect")
  val minSelections = key("minSelections")
  val required = key("required")
  val allowCustomAnswer = key("allowCustomAnswer")
  val initialAnswer = key("initialAnswer")
}

internal object QuestionOptionKeys : KeyTable() {
  val label = key("label")
  val description = key("description")
  val value = key("value")

  init {
    skip("preview")
  }
}

internal object ApprovalOptionKeys : KeyTable() {
  val decision = key("decision")
  val label = key("label")
  val warning = key("warning")
}

internal object ChangeKeys : KeyTable() {
  val path = key("path")

  init {
    skip("fileType", "mimeType", "oldPath", "operation")
  }
}

internal object FailureKeys : KeyTable() {
  val failureClass = key("class")
  val message = key("message")
  val code = key("code")

  init {
    skip("resetAt", "retryable", "verificationUrl")
  }
}

internal object PreviewKeys : KeyTable() {
  val subject = key("subject")

  init {
    skip("actual", "expected", "kind", "trace", "workaround")
  }
}

internal object SourceKeys : KeyTable() {
  val kind = key("kind")

  init {
    skip(
      "childThreadId", "nodeId", "otherPullRequests", "providerThreadId", "providerTurnId", "pullRequest", "runId", "taskIds",
      "threadId", "type", "work",
    )
  }
}

internal val itemStatus =
  Tokens(
    ItemStatus.Unknown,
    "idle" to ItemStatus.Idle, "pending" to ItemStatus.Pending, "running" to ItemStatus.Running, "waiting" to ItemStatus.Waiting,
    "completed" to ItemStatus.Completed, "failed" to ItemStatus.Failed, "cancelled" to ItemStatus.Cancelled,
    "interrupted" to ItemStatus.Interrupted,
  )

/**
 * Reads one turn item of any variant in a single pass and any key order: every member lands in a
 * reused scratch field, and the variant is built once the object closes and its `type` is known.
 */
internal class TurnItemReader(private val records: RecordReader) {
  private val reader = records.reader

  /** The [Omission] bits of the bodies the last item left blank for its caller to restore. */
  var omitted: Int = 0
    private set

  private var id: String? = null
  private var runId: String? = null
  private var nodeId: String? = null
  private var providerTurnId: String? = null
  private var parentItemId: String? = null
  private var ordinal = NO_ORDINAL
  private var status = ItemStatus.Unknown
  private var title: String? = null
  private var startedAt = Timestamp.None
  private var updatedAt = Timestamp.None
  private var completedAt = Timestamp.None
  private var declined = false
  private var deferred: DeferredWork? = null
  private var type = JsonReader.UNKNOWN
  private var typeStart = 0
  private var messageId: String? = null
  private var text: String? = null
  private var textOmitted = false
  private var streaming = false
  private var attachments: List<Attachment> = emptyList()
  private var inputIntent: String? = null
  private var createdBy: String? = null
  private var creationSource: String? = null
  private var freshContext = false
  private var modelSwitchTo: String? = null
  private var phase: String? = null
  private var delivery: String? = null
  private var planId: String? = null
  private var markdown: String? = null
  private var steps: List<TodoStep> = emptyList()
  private var requestId: String? = null
  private var questions: List<Question> = emptyList()
  private var responseMode: String? = null
  private var questionAnswer: String? = null
  private var fileName: String? = null
  private var additions: Int? = null
  private var deletions: Int? = null
  private var paths: List<String> = emptyList()
  private var inputStart = NO_INPUT
  private var inputEnd = NO_INPUT
  private var exitCode: Int? = null
  private var outputIndicatesFailure = false
  private var outputOmitted = false
  private var pattern: String? = null
  private var patterns: List<String> = emptyList()
  private var requestKind: String? = null
  private var prompt: String? = null
  private var promptOmitted = false
  private var reason: String? = null
  private var appName: String? = null
  private var options: List<ApprovalOption>? = null
  private var checkpointId: String? = null
  private var files: List<CheckpointFile> = emptyList()
  private var filesTotal: FileTotals? = null
  private var filesOmitted = false
  private var message: String? = null
  private var level: String? = null
  private var failureClass: String? = null
  private var failureMessage: String? = null
  private var failureCode: String? = null
  private var beforeTokens: Long? = null
  private var afterTokens: Long? = null
  private var summary: String? = null
  private var targetThreadId: String? = null
  private var label: String? = null
  private var acceptedLabel: String? = null
  private var previewSubject: String? = null
  private var subagentId: String? = null
  private var origin: String? = null
  private var providerInstanceId: String? = null
  private var childThreadId: String? = null
  private var progress: String? = null
  private var result: String? = null
  private var resultOmitted = false
  private var toolName: String? = null
  private var sourceKind: String? = null
  private var outcome: String? = null
  private var detail: String? = null
  private var detailTruncated = false

  private fun clear() {
    id = null
    runId = null
    nodeId = null
    providerTurnId = null
    parentItemId = null
    ordinal = NO_ORDINAL
    status = ItemStatus.Unknown
    title = null
    startedAt = Timestamp.None
    updatedAt = Timestamp.None
    completedAt = Timestamp.None
    declined = false
    deferred = null
    type = JsonReader.UNKNOWN
    typeStart = 0
    messageId = null
    text = null
    textOmitted = false
    streaming = false
    attachments = emptyList()
    inputIntent = null
    createdBy = null
    creationSource = null
    freshContext = false
    modelSwitchTo = null
    phase = null
    delivery = null
    planId = null
    markdown = null
    steps = emptyList()
    requestId = null
    questions = emptyList()
    responseMode = null
    questionAnswer = null
    fileName = null
    additions = null
    deletions = null
    paths = emptyList()
    inputStart = NO_INPUT
    inputEnd = NO_INPUT
    exitCode = null
    outputIndicatesFailure = false
    outputOmitted = false
    pattern = null
    patterns = emptyList()
    requestKind = null
    prompt = null
    promptOmitted = false
    reason = null
    appName = null
    options = null
    checkpointId = null
    files = emptyList()
    filesTotal = null
    filesOmitted = false
    message = null
    level = null
    failureClass = null
    failureMessage = null
    failureCode = null
    beforeTokens = null
    afterTokens = null
    summary = null
    targetThreadId = null
    label = null
    acceptedLabel = null
    previewSubject = null
    subagentId = null
    origin = null
    providerInstanceId = null
    childThreadId = null
    progress = null
    result = null
    resultOmitted = false
    toolName = null
    sourceKind = null
    outcome = null
    detail = null
    detailTruncated = false
  }

  fun read(): TurnItem {
    val r = reader
    val records = records
    clear()
    r.beginObject()
    while (true) {
      when (r.nextKey(ItemKeys)) {
        JsonReader.END -> break
        ItemKeys.id -> id = records.id()
        ItemKeys.runId -> runId = records.idOrNull()
        ItemKeys.nodeId -> nodeId = records.idOrNull()
        ItemKeys.providerTurnId -> providerTurnId = records.idOrNull()
        ItemKeys.parentItemId -> parentItemId = records.idOrNull()
        ItemKeys.ordinal -> ordinal = r.readLong()
        ItemKeys.status -> status = itemStatus.read(r)
        ItemKeys.title -> title = r.readStringOrNull()?.trim()?.ifEmpty { null }
        ItemKeys.startedAt -> startedAt = r.readTimestamp()
        ItemKeys.updatedAt -> updatedAt = r.readTimestamp()
        ItemKeys.completedAt -> completedAt = r.readTimestamp()
        ItemKeys.toolNonExecutionKind -> declined = records.pooledOrNull() == "declined"
        ItemKeys.deferredWork -> deferred = deferredWork()
        ItemKeys.type -> {
          r.peek()
          typeStart = r.pos
          type = r.readToken(ItemTypes)
        }
        ItemKeys.messageId -> messageId = ident()
        ItemKeys.text -> text = str()
        ItemKeys.textOmitted -> textOmitted = bool()
        ItemKeys.streaming -> streaming = bool()
        ItemKeys.attachments -> attachments = records.attachments()
        ItemKeys.inputIntent -> inputIntent = token()
        ItemKeys.createdBy -> createdBy = token()
        ItemKeys.creationSource -> creationSource = token()
        ItemKeys.freshContext -> freshContext = bool()
        ItemKeys.modelSwitch -> modelSwitchTo = modelSwitchTarget()
        ItemKeys.phase -> phase = token()
        ItemKeys.delivery -> delivery = token()
        ItemKeys.planId -> planId = ident()
        ItemKeys.markdown -> markdown = str()
        ItemKeys.steps -> steps = steps()
        ItemKeys.requestId -> requestId = ident()
        ItemKeys.questions -> questions = questions()
        ItemKeys.responseMode -> responseMode = token()
        ItemKeys.questionAnswer -> questionAnswer = if (r.isObject()) r.readRaw() else null.also { r.skipValue() }
        ItemKeys.fileName -> fileName = str()
        ItemKeys.additions -> additions = intOrNull()
        ItemKeys.deletions -> deletions = intOrNull()
        ItemKeys.changes -> paths = changePaths()
        ItemKeys.input -> {
          r.peek()
          inputStart = r.pos
          r.skipValue()
          inputEnd = r.pos
        }
        ItemKeys.exitCode -> exitCode = intOrNull()
        ItemKeys.outputIndicatesFailure -> outputIndicatesFailure = bool()
        ItemKeys.outputOmitted -> outputOmitted = bool()
        ItemKeys.pattern -> pattern = str()
        ItemKeys.patterns -> patterns = records.strings()
        ItemKeys.requestKind -> requestKind = token()
        ItemKeys.prompt -> prompt = str()
        ItemKeys.promptOmitted -> promptOmitted = bool()
        ItemKeys.reason -> reason = str()
        ItemKeys.appName -> appName = str()
        ItemKeys.options -> options = approvalOptions()
        ItemKeys.checkpointId -> checkpointId = ident()
        ItemKeys.files -> files = records.checkpointFiles()
        ItemKeys.filesTotal -> filesTotal = records.fileTotals()
        ItemKeys.filesOmitted -> filesOmitted = bool()
        ItemKeys.message -> message = str()
        ItemKeys.level -> level = token()
        ItemKeys.failure -> failure()
        ItemKeys.beforeTokenCount -> beforeTokens = longOrNull()
        ItemKeys.afterTokenCount -> afterTokens = longOrNull()
        ItemKeys.summary -> summary = str()
        ItemKeys.targetThreadId -> targetThreadId = ident()
        ItemKeys.label -> label = str()
        ItemKeys.acceptedLabel -> acceptedLabel = str()
        ItemKeys.preview -> previewSubject = previewSubject()
        ItemKeys.subagentId -> subagentId = ident()
        ItemKeys.origin -> origin = token()
        ItemKeys.providerInstanceId -> providerInstanceId = ident()
        ItemKeys.childThreadId -> childThreadId = ident()
        ItemKeys.progress -> progress = str()
        ItemKeys.result -> result = str()
        ItemKeys.resultOmitted -> resultOmitted = bool()
        ItemKeys.toolName -> toolName = token()
        ItemKeys.source -> sourceKind = sourceKind()
        ItemKeys.outcome -> outcome = token()
        ItemKeys.detail -> detail = str()
        ItemKeys.detailTruncated -> detailTruncated = bool()
        else -> r.skipValue()
      }
    }
    return build(r.pos)
  }

  private fun build(resume: Int): TurnItem {
    val itemId = id ?: records.missing("item.id")
    if (ordinal == NO_ORDINAL) records.missing("item.ordinal")
    if (typeStart == 0) records.missing("item.type")
    val header =
      ItemHeader(
        id = ItemId(itemId),
        runId = runId?.let(::RunId),
        nodeId = nodeId,
        providerTurnId = providerTurnId,
        parentItemId = parentItemId?.let(::ItemId),
        ordinal = ordinal,
        status = status,
        title = title,
        startedAt = startedAt,
        updatedAt = updatedAt,
        completedAt = completedAt,
        declined = declined,
        deferred = deferred,
      )
    omitted = 0
    return when (type) {
      ItemTypes.notification -> TurnItem.Notification(header, sourceKind, outcome, summary.orEmpty(), detail, detailTruncated)
      ItemTypes.userMessage -> {
        if (textOmitted) omitted = Omission.TEXT
        TurnItem.UserMessage(
          header,
          messageId = MessageId(messageId ?: itemId),
          text = text.orEmpty(),
          attachments = attachments,
          inputIntent = inputIntent ?: TurnItem.UserMessage.TURN_START,
          createdBy = createdBy,
          creationSource = creationSource,
          freshContext = freshContext,
          modelSwitchTo = modelSwitchTo,
        )
      }
      ItemTypes.assistantMessage -> {
        if (textOmitted) omitted = Omission.TEXT
        TurnItem.AssistantMessage(
          header,
          messageId = MessageId(messageId ?: itemId),
          text = TextChunks.of(text.orEmpty()),
          streaming = streaming,
          phase = phase,
          asyncDelivery = delivery == "async",
          attachmentCount = attachments.size,
        )
      }
      ItemTypes.reasoning -> TurnItem.Reasoning(header, TextChunks.of(text.orEmpty()), streaming, clipped(textOmitted))
      ItemTypes.proposedPlan -> TurnItem.ProposedPlan(header, planId ?: itemId, TextChunks.of(markdown.orEmpty()), streaming)
      ItemTypes.todoList -> TurnItem.TodoList(header, planId, steps)
      ItemTypes.userInputRequest ->
        TurnItem.UserInputRequest(
          header,
          requestId = RuntimeRequestId(requestId.orEmpty()),
          questions = questions,
          messageResponseMode = responseMode == "message",
          answer = questionAnswer?.let(::RawJson),
        )
      ItemTypes.fileChange -> {
        val name = fileName.orEmpty()
        TurnItem.FileChange(
          header,
          fileName = name,
          additions = additions,
          deletions = deletions,
          paths = paths.ifEmpty { if (name.isEmpty()) emptyList() else listOf(name) },
          detail = Detail.ClippedIdle,
        )
      }
      ItemTypes.commandExecution ->
        TurnItem.CommandExecution(header, inputString(resume), exitCode, outputIndicatesFailure, clipped(outputOmitted))
      ItemTypes.fileSearch -> TurnItem.FileSearch(header, pattern)
      ItemTypes.webSearch -> TurnItem.WebSearch(header, patterns)
      ItemTypes.approvalRequest ->
        TurnItem.ApprovalRequest(header, RuntimeRequestId(requestId.orEmpty()), requestKind ?: "command", prompt, reason, appName, options)
      ItemTypes.checkpoint -> {
        if (filesOmitted) omitted = Omission.FILES
        val total = filesTotal
        val partial = filesOmitted || (total != null && files.size < total.count)
        TurnItem.Checkpoint(header, checkpointId ?: itemId, files, total, clipped(partial))
      }
      ItemTypes.runInterruptRequest -> TurnItem.RunInterruptRequest(header, message)
      ItemTypes.runInterruptResult -> TurnItem.RunInterruptResult(header, message)
      ItemTypes.systemNotice -> TurnItem.SystemNotice(header, message.orEmpty(), level)
      ItemTypes.error -> TurnItem.Error(header, failureClass, failureMessage.orEmpty(), failureCode)
      ItemTypes.compaction -> TurnItem.Compaction(header, beforeTokens, afterTokens)
      ItemTypes.handoff -> TurnItem.Handoff(header, summary)
      ItemTypes.fork -> TurnItem.Fork(header, targetThreadId?.let(::ThreadId))
      ItemTypes.threadCreated -> TurnItem.ThreadCreated(header, targetThreadId?.let(::ThreadId))
      ItemTypes.secretRequest -> TurnItem.SecretRequest(header, label, reason)
      ItemTypes.linkRequest -> TurnItem.LinkRequest(header, reason)
      ItemTypes.feedbackRequest -> TurnItem.FeedbackRequest(header, previewSubject)
      ItemTypes.handoffRequest -> TurnItem.HandoffRequest(header, acceptedLabel ?: label)
      ItemTypes.subagent -> {
        val body = prompt.orEmpty()
        omitted = (if (promptOmitted && body.isEmpty()) Omission.PROMPT else 0) or (if (resultOmitted && result == null) Omission.RESULT else 0)
        TurnItem.Subagent(
          header,
          subagentId = subagentId ?: itemId,
          origin = origin,
          providerInstanceId = providerInstanceId,
          childThreadId = childThreadId?.let(::ThreadId),
          prompt = body,
          promptDetail = clipped(promptOmitted),
          progress = progress,
          result = result,
          resultDetail = clipped(resultOmitted),
        )
      }
      ItemTypes.dynamicTool -> TurnItem.DynamicTool(header, toolName, inputRaw(), outputIndicatesFailure, clipped(outputOmitted))
      else -> TurnItem.Unknown(header, typeName(resume))
    }
  }

  private fun clipped(omitted: Boolean): Detail = if (omitted) Detail.ClippedIdle else Detail.Full

  private fun inputString(resume: Int): String {
    if (inputStart == NO_INPUT || reader.text[inputStart] != '"') return ""
    reader.pos = inputStart
    return reader.readString().also { reader.pos = resume }
  }

  private fun inputRaw(): RawJson? {
    if (inputStart == NO_INPUT || reader.text.startsWith("null", inputStart)) return null
    return RawJson(reader.text.substring(inputStart, inputEnd))
  }

  private fun typeName(resume: Int): String {
    reader.pos = typeStart
    return reader.readString().also { reader.pos = resume }
  }

  private fun str(): String? = if (reader.isString()) reader.readString() else null.also { reader.skipValue() }

  private fun token(): String? = if (reader.isString()) records.pooled() else null.also { reader.skipValue() }

  private fun ident(): String? = if (reader.isString() || reader.isNumber()) records.id() else null.also { reader.skipValue() }

  private fun bool(): Boolean {
    val char = reader.peek()
    if (char == 't'.code || char == 'f'.code) return reader.readBoolean()
    reader.skipValue()
    return false
  }

  private fun longOrNull(): Long? = if (reader.isNumber()) reader.readLong() else null.also { reader.skipValue() }

  private fun intOrNull(): Int? = longOrNull()?.toInt()

  private fun deferredWork(): DeferredWork? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var cursor: String? = null
    var itemCount = 0
    var lastOrdinal = 0L
    var deferredTurn = false
    r.beginObject()
    while (true) {
      when (r.nextKey(DeferredKeys)) {
        JsonReader.END -> break
        DeferredKeys.cursor -> cursor = r.readString()
        DeferredKeys.itemCount -> itemCount = r.readInt()
        DeferredKeys.lastOrdinal -> lastOrdinal = r.readLong()
        DeferredKeys.deferredTurn -> deferredTurn = r.readBoolean()
        else -> r.skipValue()
      }
    }
    return DeferredWork(cursor ?: records.missing("deferredWork.cursor"), itemCount, lastOrdinal, deferredTurn, LoadState.Idle)
  }

  private fun modelSwitchTarget(): String? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var model: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ModelSwitchKeys)) {
        JsonReader.END -> break
        ModelSwitchKeys.to ->
          if (r.isObject()) {
            r.beginObject()
            while (true) {
              when (r.nextKey(ModelSelectionKeys)) {
                JsonReader.END -> break
                ModelSelectionKeys.model -> model = records.pooledOrNull()
                else -> r.skipValue()
              }
            }
          } else r.skipValue()
        else -> r.skipValue()
      }
    }
    return model
  }

  private fun steps(): List<TodoStep> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    var out: ArrayList<TodoStep>? = null
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      var text = ""
      var status = ""
      r.beginObject()
      while (true) {
        when (r.nextKey(StepKeys)) {
          JsonReader.END -> break
          StepKeys.text -> text = r.readStringOrNull().orEmpty()
          StepKeys.status -> status = records.pooledOrNull().orEmpty()
          else -> r.skipValue()
        }
      }
      (out ?: ArrayList<TodoStep>().also { out = it }).add(TodoStep(text, status))
    }
    return out ?: emptyList()
  }

  private fun questions(): List<Question> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    val out = ArrayList<Question>()
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      var id = ""
      var header: String? = null
      var question = ""
      var options: List<QuestionOption> = emptyList()
      var multiSelect = false
      var minSelections = 0
      var required: Boolean? = null
      var allowCustomAnswer = true
      var initialAnswer: String? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(QuestionKeys)) {
          JsonReader.END -> break
          QuestionKeys.id -> id = r.readStringOrNull().orEmpty()
          QuestionKeys.header -> header = r.readStringOrNull()
          QuestionKeys.question -> question = r.readStringOrNull().orEmpty()
          QuestionKeys.options -> options = questionOptions()
          QuestionKeys.multiSelect -> multiSelect = r.readBoolean()
          QuestionKeys.minSelections -> minSelections = r.readInt()
          QuestionKeys.required -> required = r.readBoolean()
          QuestionKeys.allowCustomAnswer -> allowCustomAnswer = r.readBoolean()
          QuestionKeys.initialAnswer -> initialAnswer = r.readStringOrNull()
          else -> r.skipValue()
        }
      }
      out.add(Question(id, header, question, options, multiSelect, minSelections, required, allowCustomAnswer, initialAnswer))
    }
    return out
  }

  private fun questionOptions(): List<QuestionOption> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    val out = ArrayList<QuestionOption>()
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      var label = ""
      var description: String? = null
      var value: String? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(QuestionOptionKeys)) {
          JsonReader.END -> break
          QuestionOptionKeys.label -> label = r.readStringOrNull().orEmpty()
          QuestionOptionKeys.description -> description = r.readStringOrNull()
          QuestionOptionKeys.value -> value = r.readStringOrNull()
          else -> r.skipValue()
        }
      }
      out.add(QuestionOption(label, description, value))
    }
    return out
  }

  private fun approvalOptions(): List<ApprovalOption>? {
    val r = reader
    if (!r.isArray()) return null.also { r.skipValue() }
    r.beginArray()
    val out = ArrayList<ApprovalOption>()
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      var decision: String? = null
      var label: String? = null
      var warning: String? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(ApprovalOptionKeys)) {
          JsonReader.END -> break
          ApprovalOptionKeys.decision -> decision = records.pooledOrNull()
          ApprovalOptionKeys.label -> label = r.readStringOrNull()?.trim()?.ifEmpty { null }
          ApprovalOptionKeys.warning -> warning = r.readStringOrNull()?.trim()?.ifEmpty { null }
          else -> r.skipValue()
        }
      }
      if (decision != null) out.add(ApprovalOption(decision, label, warning))
    }
    return out
  }

  private fun changePaths(): List<String> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    var out: ArrayList<String>? = null
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      r.beginObject()
      while (true) {
        when (r.nextKey(ChangeKeys)) {
          JsonReader.END -> break
          ChangeKeys.path -> r.readStringOrNull()?.let { path -> (out ?: ArrayList<String>().also { out = it }).add(path) }
          else -> r.skipValue()
        }
      }
    }
    return out ?: emptyList()
  }

  private fun failure() {
    val r = reader
    if (!r.isObject()) return r.skipValue()
    r.beginObject()
    while (true) {
      when (r.nextKey(FailureKeys)) {
        JsonReader.END -> break
        FailureKeys.failureClass -> failureClass = records.pooledOrNull()
        FailureKeys.message -> failureMessage = r.readStringOrNull()
        FailureKeys.code -> failureCode = if (r.isString()) r.readString() else null.also { r.skipValue() }
        else -> r.skipValue()
      }
    }
  }

  private fun previewSubject(): String? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var subject: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(PreviewKeys)) {
        JsonReader.END -> break
        PreviewKeys.subject -> subject = r.readStringOrNull()
        else -> r.skipValue()
      }
    }
    return subject
  }

  private fun sourceKind(): String? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var kind: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(SourceKeys)) {
        JsonReader.END -> break
        SourceKeys.kind -> kind = records.pooledOrNull()
        else -> r.skipValue()
      }
    }
    return kind
  }

  private companion object {
    const val NO_ORDINAL = Long.MIN_VALUE
    const val NO_INPUT = -1
  }
}
