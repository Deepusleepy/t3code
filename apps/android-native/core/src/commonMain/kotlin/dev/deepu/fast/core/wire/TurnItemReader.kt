package dev.deepu.fast.core.wire

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.GuestAuthor
import dev.deepu.fast.core.domain.LinkedSender
import dev.deepu.fast.core.domain.MessageSender
import dev.deepu.fast.core.domain.PushHookCommand
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.AssistantPhase
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.DeferredWork
import dev.deepu.fast.core.domain.FileAction
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.InputIntent
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.domain.NoticeLevel
import dev.deepu.fast.core.domain.Omission
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.QuestionOption
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TodoStep
import dev.deepu.fast.core.domain.TodoStepStatus
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.wire.RecordReader.Companion.clipped

internal abstract class ItemFields(val type: String) : KeyTable(type) {
  init {
    required("id")
    required("runId")
    required("nodeId")
    required("providerTurnId")
    required("parentItemId")
    required("ordinal")
    required("status")
    required("title")
    time("startedAt")
    time("updatedAt")
    time("completedAt")
    key("toolNonExecutionKind")
    key("deferredWork")
    required("threadId")
    required("type")
    if (type != "subagent") skip("nativeItemRef")
    if (type != "system_notice") skip("providerThreadId")
    skip(*SKIPPED_HEADER)
  }

  companion object {
    const val ID = 0
    const val RUN_ID = 1
    const val NODE_ID = 2
    const val PROVIDER_TURN_ID = 3
    const val PARENT_ITEM_ID = 4
    const val ORDINAL = 5
    const val STATUS = 6
    const val TITLE = 7
    const val STARTED_AT = 8
    const val UPDATED_AT = 9
    const val COMPLETED_AT = 10
    const val TOOL_NON_EXECUTION_KIND = 11
    const val DEFERRED_WORK = 12
    const val THREAD_ID = 13
    const val TYPE = 14
    const val HEADER_KEYS = 15
    val SKIPPED_HEADER = arrayOf("toolIcon", "toolSource", "toolSurface")
  }
}

internal object UnknownItemFields : ItemFields("item")

internal object NotificationFields : ItemFields("notification") {
  val source = required("source")
  val outcome = required("outcome")
  val summary = required("summary")
  val detail = key("detail")
  val detailTruncated = key("detailTruncated")

  init {
    skip("sourceRunId")
  }
}

internal object UserMessageFields : ItemFields("user_message") {
  val messageId = required("messageId")
  val text = required("text")
  val textOmitted = key("textOmitted")
  val attachments = required("attachments")
  val inputIntent = required("inputIntent")
  val createdBy = required("createdBy")
  val creationSource = required("creationSource")
  val freshContext = key("freshContext")
  val modelSwitch = key("modelSwitch")
  val senderThreadId = key("senderThreadId")
  val linkedSender = key("linkedSender")
  val scheduledTaskId = key("scheduledTaskId")
  val context = key("context")

  init {
    skip("idleCompaction", "workflowScript")
  }
}

internal object AssistantMessageFields : ItemFields("assistant_message") {
  val messageId = required("messageId")
  val text = required("text")
  val textOmitted = key("textOmitted")
  val streaming = required("streaming")
  val phase = key("phase")
  val delivery = key("delivery")
  val attachments = key("attachments")

  init {
    skip("mediaSizes")
  }
}

internal object ReasoningFields : ItemFields("reasoning") {
  val text = required("text")
  val textOmitted = key("textOmitted")
  val streaming = required("streaming")
}

internal object ProposedPlanFields : ItemFields("proposed_plan") {
  val planId = required("planId")
  val markdown = required("markdown")
  val streaming = required("streaming")
}

internal object TodoListFields : ItemFields("todo_list") {
  val planId = required("planId")
  val steps = required("steps")

  init {
    skip("explanation")
  }
}

internal object UserInputRequestFields : ItemFields("user_input_request") {
  val requestId = required("requestId")
  val questions = required("questions")
  val responseMode = key("responseMode")
  val answeredBy = key("answeredBy")
  val questionAnswer = key("questionAnswer")
}

internal object FileChangeFields : ItemFields("file_change") {
  val fileName = required("fileName")
  val additions = key("additions")
  val deletions = key("deletions")
  val changes = key("changes")
  val operation = key("operation")

  init {
    skip("diffStr", "newStr", "oldStr")
  }
}

internal object CommandExecutionFields : ItemFields("command_execution") {
  val input = required("input")
  val description = key("description")
  val exitCode = key("exitCode")
  val savedOutputPath = key("savedOutputPath")
  val outputIndicatesFailure = key("outputIndicatesFailure")
  val outputOmitted = key("outputOmitted")

  init {
    skip("completionWake", "monitor", "output")
  }
}

internal object FileSearchFields : ItemFields("file_search") {
  val pattern = key("pattern")

  init {
    skip("results")
  }
}

internal object WebSearchFields : ItemFields("web_search") {
  val patterns = key("patterns")

  init {
    skip("results")
  }
}

internal object ApprovalRequestFields : ItemFields("approval_request") {
  val requestId = required("requestId")
  val requestKind = required("requestKind")
  val prompt = key("prompt")
  val reason = key("reason")
  val appName = key("appName")
  val options = key("options")
  val fullAccessOverride = key("fullAccessOverride")
  val pushHooks = key("pushHooks")
}

internal object CheckpointFields : ItemFields("checkpoint") {
  val checkpointId = required("checkpointId")
  val files = required("files")
  val filesTotal = key("filesTotal")
  val filesOmitted = key("filesOmitted")

  init {
    skip("scopeId")
  }
}

internal object RunInterruptRequestFields : ItemFields("run_interrupt_request") {
  val message = required("message")
  val stoppedBy = key("stoppedBy")
  val unresponsiveAt = key("unresponsiveAt")
}

internal object RunInterruptResultFields : ItemFields("run_interrupt_result") {
  val message = required("message")
}

internal object SystemNoticeFields : ItemFields("system_notice") {
  val message = required("message")
  val level = key("level")

  val providerThreadId = required("providerThreadId")
  val mcpSignIn = key("mcpSignIn")
}

private object McpSignInFields : KeyTable("mcpSignIn") {
  val server = required("server")
  val requested = key("requested")
}

internal object ErrorFields : ItemFields("error") {
  val failure = required("failure")

  init {
    skip("retry")
  }
}

internal object CompactionFields : ItemFields("compaction") {
  val beforeTokenCount = key("beforeTokenCount")
  val afterTokenCount = key("afterTokenCount")

  init {
    skip("driver", "summary")
  }
}

internal object HandoffFields : ItemFields("handoff") {
  val summary = key("summary")

  init {
    skip(
      "contextHandoffId", "fromModelSelections", "fromProviderInstanceIds", "fromProviderThreadIds", "strategy", "toModel",
      "toProviderInstanceId", "toProviderThreadId",
    )
  }
}

internal object ForkFields : ItemFields("fork") {
  val targetThreadId = required("targetThreadId")

  init {
    skip("source")
  }
}

internal object ThreadCreatedFields : ItemFields("thread_created") {
  val targetThreadId = required("targetThreadId")

  init {
    skip("targetModel", "targetProviderInstanceId", "targetRunId")
  }
}

internal object SecretRequestFields : ItemFields("secret_request") {
  val label = required("label")
  val reason = required("reason")

  init {
    skip("delivery", "fields", "placeholder", "secretStatus", "url")
  }
}

internal object LinkRequestFields : ItemFields("link_request") {
  val reason = required("reason")

  val environmentId = key("environmentId")
  val linkStatus = required("linkStatus")
  val requestedAccess = key("requestedAccess")
  val hint = key("hint")
  val url = key("url")

  init {
    skip("failure", "label", "linkedAccess", "linkedEnvironmentId", "linkedLabel")
  }
}

internal object FeedbackRequestFields : ItemFields("feedback_request") {
  val preview = required("preview")

  init {
    skip("conversationTrace", "feedbackStatus")
  }
}

internal object HandoffRequestFields : ItemFields("handoff_request") {
  val label = key("label")
  val acceptedLabel = key("acceptedLabel")

  init {
    skip("acceptedEnvironmentId", "acceptedHandoffId", "continuationPrompt", "environmentId", "failure", "handoffStatus", "projectId")
  }
}

internal object SubagentFields : ItemFields("subagent") {
  val subagentId = required("subagentId")
  val nativeItemRef = required("nativeItemRef")
  val origin = required("origin")
  val providerInstanceId = required("providerInstanceId")
  val childThreadId = required("childThreadId")
  val prompt = required("prompt")
  val promptOmitted = key("promptOmitted")
  val progress = key("progress")
  val result = required("result")
  val resultOmitted = key("resultOmitted")

  init {
    skip("driver", "remoteChild")
  }
}

internal object DynamicToolFields : ItemFields("dynamic_tool") {
  val emptyInput: RawJson? = RawJson("{}")
  val toolName = required("toolName")
  val input = defaulted("input")
  val outputExpired = key("outputExpired")
  val outputOmitted = key("outputOmitted")

  init {
    skip("output", "viewedImagePath")
  }
}

internal object ItemTypes : KeyTable() {
  val variants: List<ItemFields> =
    listOf(
      NotificationFields, UserMessageFields, AssistantMessageFields, ReasoningFields, ProposedPlanFields, TodoListFields,
      UserInputRequestFields, FileChangeFields, CommandExecutionFields, FileSearchFields, WebSearchFields, ApprovalRequestFields,
      CheckpointFields, RunInterruptRequestFields, RunInterruptResultFields, SystemNoticeFields, ErrorFields, CompactionFields,
      HandoffFields, ForkFields, ThreadCreatedFields, SecretRequestFields, LinkRequestFields, FeedbackRequestFields,
      HandoffRequestFields, SubagentFields, DynamicToolFields,
    )

  init {
    for (variant in variants) key(variant.type)
  }
}

internal object DeferredKeys : KeyTable("deferredWork") {
  val cursor = required("cursor")
  val itemCount = required("itemCount")
  val lastOrdinal = required("lastOrdinal")
  val deferredTurn = key("deferredTurn")
}

internal object ModelSwitchKeys : KeyTable("modelSwitch") {
  val to = required("to")

  init {
    skip("from")
  }
}

internal object StepKeys : KeyTable("step") {
  val text = required("text")
  val status = required("status")

  init {
    skip("durationAnchorAt", "durationMs", "id")
  }
}

internal object QuestionKeys : KeyTable("question") {
  val id = required("id")
  val header = required("header")
  val question = required("question")
  val options = required("options")
  val multiSelect = key("multiSelect")
  val minSelections = key("minSelections")
  val maxSelections = key("maxSelections")
  val required = key("required")
  val allowCustomAnswer = key("allowCustomAnswer")
  val initialAnswer = key("initialAnswer")
}

internal object QuestionOptionKeys : KeyTable("questionOption") {
  val label = required("label")
  val description = required("description")
  val value = key("value")

  init {
    skip("preview")
  }
}

internal object PushHooksKeys : KeyTable("pushHooks") {
  val branch = required("branch")
  val files = required("files")
  val commands = required("commands")
}

internal object PushHookCommandKeys : KeyTable("pushHookCommand") {
  val name = required("name")
  val command = required("command")
}

internal object ApprovalOptionKeys : KeyTable("approvalOption") {
  val decision = required("decision")
  val label = required("label")
  val warning = key("warning")
  val scope = key("scope")
}

internal object ChangeKeys : KeyTable("change") {
  val path = required("path")
  val operation = required("operation")
  val oldPath = key("oldPath")

  init {
    skip("fileType", "mimeType")
  }
}

internal object FailureKeys : KeyTable("failure") {
  val failureClass = required("class")
  val message = required("message")
  val code = required("code")

  init {
    skip("resetAt", "retryable", "verificationUrl")
  }
}

internal object PreviewKeys : KeyTable("preview") {
  val subject = required("subject")

  init {
    skip("actual", "expected", "kind", "trace", "workaround")
  }
}

internal object SourceKeys : KeyTable("source") {
  val kind = key("kind")

  init {
    skip(
      "childThreadId", "launchedThreadId", "nodeId", "otherPullRequests", "providerThreadId", "providerTurnId", "pullRequest", "runId", "taskIds",
      "threadId", "type", "work",
    )
  }
}

internal object ItemTokens {
  val inputIntent =
    Tokens(
      InputIntent.Unknown,
      "turn_start" to InputIntent.TurnStart, "steer" to InputIntent.Steer, "queued_turn" to InputIntent.QueuedTurn,
      "promoted_queued_to_steer" to InputIntent.PromotedQueuedToSteer,
    )
  val phase =
    Tokens(AssistantPhase.Unknown, "commentary" to AssistantPhase.Commentary, "partial_answer" to AssistantPhase.PartialAnswer, "final_answer" to AssistantPhase.FinalAnswer)
  val level = Tokens(NoticeLevel.Unknown, "info" to NoticeLevel.Info, "warning" to NoticeLevel.Warning, "error" to NoticeLevel.Error)
  val stepStatus = Tokens(TodoStepStatus.Unknown, "pending" to TodoStepStatus.Pending, "running" to TodoStepStatus.Running, "completed" to TodoStepStatus.Completed)
  val asyncDelivery = Tokens(false, "async" to true).ignoring("file")
  val messageResponse = Tokens(false, "message" to true)
  val nonExecution = Tokens(0, "declined" to 1, "awaiting-approval" to 2)
  val fileAction = Tokens<FileAction?>(null, "create" to FileAction.Create, "edit" to FileAction.Edit).ignoring("delete", "move")
  val changeAction =
    Tokens<FileAction?>(
      null,
      "add" to FileAction.Create, "added" to FileAction.Create, "create" to FileAction.Create,
      "modify" to FileAction.Edit, "modified" to FileAction.Edit, "update" to FileAction.Edit, "edit" to FileAction.Edit,
    )
  val projectScope = Tokens(false, "project" to true)
  val fullAccessOverride = Tokens<FullAccessOverride?>(null, "ask_rule" to FullAccessOverride.AskRule, "provider_check" to FullAccessOverride.ProviderCheck)
}

private object ItemTypeKey : KeyTable("item") {
  init {
    key("type")
  }
}

private object PreHeaderKeys : ItemFields("pre_item") {
  val providerThreadId = key("providerThreadId")
  val nativeItemRef = key("nativeItemRef")
  val toolIcon = key("toolIcon")
  val toolSource = key("toolSource")
  val toolSurface = key("toolSurface")
}

internal class ItemRead(val item: TurnItem, val omission: Omission)

internal class TurnItemReader(private val records: RecordReader) {
  private val reader = records.reader
  private val header = Header()
  private var objectAlreadyOpen = false
  private var objectStart = 0

  fun read(): ItemRead? {
    val r = reader
    r.peek()
    val open = r.pos
    objectStart = open
    header.reset()
    var sawProviderThreadId = false
    var sawNativeItemRef = false
    var type = JsonReader.UNKNOWN
    var fastMatched = false
    try {
      r.beginObject()
      while (true) {
        val key = r.nextKey(PreHeaderKeys)
        if (key == JsonReader.END || key < 0) break
        if (key < ItemFields.HEADER_KEYS) {
          if (key == ItemFields.TYPE) {
            if (r.isString()) type = r.readToken(ItemTypes)
            if (type >= 0) fastMatched = true
            break
          }
          header.read(key)
        } else {
          when (key) {
            PreHeaderKeys.providerThreadId -> sawProviderThreadId = true
            PreHeaderKeys.nativeItemRef -> sawNativeItemRef = true
          }
          r.skipValue()
        }
      }
    } catch (_: WireFault) {
      fastMatched = false
    }
    if (fastMatched) {
      val variant = ItemTypes.variants[type]
      if ((variant === SubagentFields && sawNativeItemRef) || (variant === SystemNoticeFields && sawProviderThreadId)) {
        r.pos = open
        header.reset()
        return dispatch(variant)
      }
      objectAlreadyOpen = true
      return dispatch(variant)
    }
    r.pos = open
    return readSlow()
  }

  private fun readSlow(): ItemRead? {
    val r = reader
    var tagged = false
    var type = JsonReader.UNKNOWN
    var futureType: String? = null
    r.prescan(ItemTypeKey) {
      tagged = true
      if (r.isString()) {
        val start = r.pos
        type = r.readToken(ItemTypes)
        if (type < 0) {
          r.pos = start
          futureType = r.readString()
        }
      }
      true
    }
    if (!tagged) records.missing("item.type")
    if (type < 0) {
      val name = futureType
      if (name != null) return unknown(name)
      r.skipValue()
      return null
    }
    header.reset()
    objectAlreadyOpen = false
    objectStart = r.pos
    return dispatch(ItemTypes.variants[type])
  }

  private fun dispatch(variant: ItemFields): ItemRead =
    when (variant) {
      NotificationFields -> plain(notification())
      UserMessageFields -> userMessage()
      AssistantMessageFields -> assistantMessage()
      ReasoningFields -> plain(reasoning())
      ProposedPlanFields -> plain(proposedPlan())
      TodoListFields -> plain(todoList())
      UserInputRequestFields -> plain(userInputRequest())
      FileChangeFields -> plain(fileChange())
      CommandExecutionFields -> plain(commandExecution())
      FileSearchFields -> plain(fileSearch())
      WebSearchFields -> plain(webSearch())
      ApprovalRequestFields -> plain(approvalRequest())
      CheckpointFields -> checkpoint()
      RunInterruptRequestFields -> plain(interruptRequest())
      RunInterruptResultFields -> plain(messageItem(RunInterruptResultFields) { h, message -> TurnItem.RunInterruptResult(h, message) })
      SystemNoticeFields -> plain(systemNotice())
      ErrorFields -> plain(error())
      CompactionFields -> plain(compaction())
      HandoffFields -> plain(handoff())
      ForkFields -> plain(fork())
      ThreadCreatedFields -> plain(threadCreated())
      SecretRequestFields -> plain(secretRequest())
      LinkRequestFields -> plain(linkRequest())
      FeedbackRequestFields -> plain(feedbackRequest())
      HandoffRequestFields -> plain(handoffRequest())
      SubagentFields -> subagent()
      else -> plain(dynamicTool())
    }

  private fun plain(item: TurnItem) = ItemRead(item, Omission.None)

  private inline fun readVariant(fields: ItemFields, member: (key: Int) -> Unit) {
    val h = header
    val r = reader
    var seen = 1L shl ItemFields.TYPE
    if (objectAlreadyOpen) {
      objectAlreadyOpen = false
    } else {
      r.beginObject()
    }
    while (true) {
      val key = r.nextKey(fields)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
      } else if (key < ItemFields.HEADER_KEYS) {
        h.read(key)
      } else {
        if (key < Long.SIZE_BITS) seen = seen or (1L shl key)
        member(key)
      }
    }
    fields.checkRequired(seen or h.seen)
  }

  private inner class Header {
    var seen = 0L
    var id = ""
    var runId: String? = null
    var nodeId: String? = null
    var providerTurnId: String? = null
    var parentItemId: String? = null
    var ordinal = 0L
    var status = ItemStatus.Unknown
    var title: String? = null
    var startedAt = Timestamp.None
    var updatedAt = Timestamp.None
    var completedAt = Timestamp.None
    var nonExecution: Int? = null
    var deferred: DeferredWork? = null

    fun reset() {
      seen = 0L
      id = ""
      runId = null
      nodeId = null
      providerTurnId = null
      parentItemId = null
      ordinal = 0L
      status = ItemStatus.Unknown
      title = null
      startedAt = Timestamp.None
      updatedAt = Timestamp.None
      completedAt = Timestamp.None
      nonExecution = null
      deferred = null
    }

    fun read(key: Int) {
      val r = reader
      seen = seen or (1L shl key)
      when (key) {
        ItemFields.ID -> id = records.id()
        ItemFields.RUN_ID -> runId = records.idOrNull()
        ItemFields.NODE_ID -> nodeId = records.idOrNull()
        ItemFields.PROVIDER_TURN_ID -> providerTurnId = records.idOrNull()
        ItemFields.PARENT_ITEM_ID -> parentItemId = records.idOrNull()
        ItemFields.ORDINAL -> ordinal = r.readCount()
        ItemFields.STATUS -> status = WireTokens.itemStatus.readFrom(r)
        ItemFields.TITLE -> title = r.readStringOrNull()?.trim()?.ifEmpty { null }
        ItemFields.STARTED_AT -> startedAt = r.readTimestamp()
        ItemFields.UPDATED_AT -> updatedAt = r.readTimestamp()
        ItemFields.COMPLETED_AT -> completedAt = r.readTimestamp()
        ItemFields.TOOL_NON_EXECUTION_KIND -> nonExecution = ItemTokens.nonExecution.readOrNull(r)
        ItemFields.DEFERRED_WORK -> deferred = deferredWork()
        ItemFields.THREAD_ID -> records.ownerOfLastRecord = records.id()
        else -> r.skipValue()
      }
    }

    fun build(keepProviderTurnId: Boolean = false): ItemHeader =
      ItemHeader(
        id = ItemId(id),
        runId = runId?.let(::RunId),
        nodeId = nodeId,
        providerTurnId = if (keepProviderTurnId) providerTurnId else null,
        parentItemId = parentItemId?.let(::ItemId),
        ordinal = ordinal,
        status = status,
        title = title,
        startedAt = startedAt,
        updatedAt = updatedAt,
        completedAt = completedAt,
        declined = nonExecution == 1,
        awaitingApproval = nonExecution == 2,
        deferred = deferred,
      )
  }

  private fun unknown(type: String): ItemRead? {
    val r = reader
    var id: String? = null
    var ordinal = -1L
    var runId: String? = null
    var status = ItemStatus.Unknown
    var title: String? = null
    var startedAt = Timestamp.None
    var updatedAt = Timestamp.None
    var completedAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(UnknownItemFields)) {
        JsonReader.END -> break
        ItemFields.ID -> id = records.idIfUsable()
        ItemFields.RUN_ID -> runId = records.idIfUsable()
        ItemFields.THREAD_ID -> records.ownerOfLastRecord = records.idIfUsable()
        ItemFields.ORDINAL -> ordinal = r.readWholeOrNull() ?: -1L
        ItemFields.STATUS -> status = if (r.isString()) WireTokens.itemStatus.readFrom(r) else ItemStatus.Unknown.also { r.skipValue() }
        ItemFields.TITLE -> title = if (r.isString()) r.readString().trim().ifEmpty { null } else null.also { r.skipValue() }
        ItemFields.STARTED_AT -> startedAt = timeIfUsable()
        ItemFields.UPDATED_AT -> updatedAt = timeIfUsable()
        ItemFields.COMPLETED_AT -> completedAt = timeIfUsable()
        else -> r.skipValue()
      }
    }
    if (id == null || ordinal < 0) return null
    val itemHeader = ItemHeader(ItemId(id), runId?.let(::RunId), null, null, null, ordinal, status, title, startedAt, updatedAt, completedAt, false, null)
    return plain(TurnItem.Unknown(itemHeader, type))
  }

  private fun timeIfUsable(): Timestamp = if (reader.isString()) reader.readTimestamp() else Timestamp.None.also { reader.skipValue() }

  private fun notification(): TurnItem {
    val r = reader
    var sourceKind: String? = null
    var outcome = ""
    var summary = ""
    var detail: String? = null
    var detailTruncated = false
    readVariant(NotificationFields) { key ->
      when (key) {
        NotificationFields.source -> sourceKind = sourceKind()
        NotificationFields.outcome -> outcome = records.pooled()
        NotificationFields.summary -> summary = r.readString()
        NotificationFields.detail -> detail = r.readStringOrNull()
        NotificationFields.detailTruncated -> detailTruncated = !r.readNull() && r.readBoolean()
      }
    }
    return TurnItem.Notification(header.build(), sourceKind, outcome, summary, detail, detailTruncated)
  }

  private fun userMessage(): ItemRead {
    val r = reader
    var messageId = ""
    var text = ""
    var textOmitted = false
    var attachments: List<Attachment> = emptyList()
    var inputIntent = InputIntent.Unknown
    var createdBy = ""
    var creationSource = ""
    var freshContext = false
    var modelSwitchTo: String? = null
    var senderThreadId: String? = null
    var linked: LinkedSender? = null
    var scheduledTaskId: String? = null
    var guest: GuestAuthor? = null
    readVariant(UserMessageFields) { key ->
      when (key) {
        UserMessageFields.messageId -> messageId = records.id()
        UserMessageFields.text -> text = r.readString()
        UserMessageFields.textOmitted -> textOmitted = r.readBoolean()
        UserMessageFields.attachments -> attachments = records.attachments()
        UserMessageFields.inputIntent -> inputIntent = ItemTokens.inputIntent.readFrom(r)
        UserMessageFields.createdBy -> createdBy = records.pooled()
        UserMessageFields.creationSource -> creationSource = records.pooled()
        UserMessageFields.freshContext -> freshContext = !r.readNull() && r.readBoolean()
        UserMessageFields.modelSwitch -> modelSwitchTo = if (r.readNull()) null else modelSwitchTarget()
        UserMessageFields.senderThreadId -> senderThreadId = records.idOrNull()
        UserMessageFields.linkedSender -> linked = records.linkedSenderOrNull()
        UserMessageFields.scheduledTaskId -> scheduledTaskId = records.idOrNull()
        UserMessageFields.context -> guest = records.contextGuestOrNull()
      }
    }
    val sender = MessageSender.of(senderThreadId, linked, scheduledTaskId, guest)
    val item = TurnItem.UserMessage(header.build(), MessageId(messageId), text, attachments, inputIntent, createdBy, creationSource, freshContext, modelSwitchTo, sender)
    return ItemRead(item, if (textOmitted) Omission(Omission.TEXT) else Omission.None)
  }

  private fun assistantMessage(): ItemRead {
    val r = reader
    var messageId = ""
    var text = ""
    var textOmitted = false
    var streaming = false
    var phase: AssistantPhase? = null
    var asyncDelivery = false
    var attachmentCount = 0
    readVariant(AssistantMessageFields) { key ->
      when (key) {
        AssistantMessageFields.messageId -> messageId = records.id()
        AssistantMessageFields.text -> text = r.readString()
        AssistantMessageFields.textOmitted -> textOmitted = r.readBoolean()
        AssistantMessageFields.streaming -> streaming = r.readBoolean()
        AssistantMessageFields.phase -> phase = ItemTokens.phase.readOrNull(r)
        AssistantMessageFields.delivery -> asyncDelivery = ItemTokens.asyncDelivery.readOrNull(r) == true
        AssistantMessageFields.attachments -> attachmentCount = if (r.readNull()) 0 else records.attachments().size
      }
    }
    val item = TurnItem.AssistantMessage(header.build(), MessageId(messageId), TextChunks.of(text), streaming, phase, asyncDelivery, attachmentCount)
    return ItemRead(item, if (textOmitted) Omission(Omission.TEXT) else Omission.None)
  }

  private fun reasoning(): TurnItem {
    val r = reader
    var text = ""
    var textOmitted = false
    var streaming = false
    readVariant(ReasoningFields) { key ->
      when (key) {
        ReasoningFields.text -> text = r.readString()
        ReasoningFields.textOmitted -> textOmitted = r.readBoolean()
        ReasoningFields.streaming -> streaming = r.readBoolean()
      }
    }
    return TurnItem.Reasoning(header.build(), TextChunks.of(text), streaming, clipped(textOmitted))
  }

  private fun proposedPlan(): TurnItem {
    val r = reader
    var planId = ""
    var markdown = ""
    var streaming = false
    readVariant(ProposedPlanFields) { key ->
      when (key) {
        ProposedPlanFields.planId -> planId = records.id()
        ProposedPlanFields.markdown -> markdown = r.readString()
        ProposedPlanFields.streaming -> streaming = r.readBoolean()
      }
    }
    return TurnItem.ProposedPlan(header.build(), planId, TextChunks.of(markdown), streaming)
  }

  private fun todoList(): TurnItem {
    var planId = ""
    var steps: List<TodoStep> = emptyList()
    readVariant(TodoListFields) { key ->
      when (key) {
        TodoListFields.planId -> planId = records.id()
        TodoListFields.steps -> steps = steps()
      }
    }
    return TurnItem.TodoList(header.build(), planId, steps)
  }

  private fun userInputRequest(): TurnItem {
    val r = reader
    var requestId = ""
    var questions: List<Question> = emptyList()
    var messageResponseMode = false
    var answer: RawJson? = null
    var answeredBy: ThreadReference? = null
    readVariant(UserInputRequestFields) { key ->
      when (key) {
        UserInputRequestFields.requestId -> requestId = records.id()
        UserInputRequestFields.questions -> questions = questions()
        UserInputRequestFields.responseMode -> messageResponseMode = ItemTokens.messageResponse.readOrNull(r) == true
        UserInputRequestFields.answeredBy -> answeredBy = records.reference()
        UserInputRequestFields.questionAnswer -> answer = if (r.readNull()) null else objectRaw()
      }
    }
    return TurnItem.UserInputRequest(header.build(), RuntimeRequestId(requestId), questions, messageResponseMode, answer, answeredBy)
  }

  private fun fileChange(): TurnItem {
    val r = reader
    var fileName = ""
    var additions: Int? = null
    var deletions: Int? = null
    var operation: FileAction? = null
    var changes = Changes.NONE
    readVariant(FileChangeFields) { key ->
      when (key) {
        FileChangeFields.fileName -> fileName = r.readString()
        FileChangeFields.additions -> additions = if (r.readNull()) null else r.readIndex()
        FileChangeFields.deletions -> deletions = if (r.readNull()) null else r.readIndex()
        FileChangeFields.changes -> if (!r.readNull()) changes = changes()
        FileChangeFields.operation -> operation = ItemTokens.fileAction.readOrNull(r)
      }
    }
    val paths = changes.paths.ifEmpty { if (fileName.isEmpty()) emptyList() else listOf(fileName) }
    val action = if (changes.paths.isEmpty()) operation else changes.single
    return TurnItem.FileChange(header.build(), fileName, additions, deletions, paths, action, Detail.ClippedIdle)
  }

  private fun commandExecution(): TurnItem {
    val r = reader
    var input = ""
    var description: String? = null
    var exitCode: Int? = null
    var outputIndicatesFailure = false
    var outputOmitted = false
    var savedOutputPath: String? = null
    var preview = false
    readVariant(CommandExecutionFields) { key ->
      when (key) {
        CommandExecutionFields.input -> input = r.readString()
        CommandExecutionFields.description -> description = r.readStringOrNull()?.trim()?.ifEmpty { null }
        CommandExecutionFields.savedOutputPath -> {
          preview = true
          savedOutputPath = r.readStringOrNull()
        }
        CommandExecutionFields.exitCode -> exitCode = if (r.readNull()) null else r.readInt()
        CommandExecutionFields.outputIndicatesFailure -> outputIndicatesFailure = !r.readNull() && r.readBoolean()
        CommandExecutionFields.outputOmitted -> outputOmitted = !r.readNull() && r.readBoolean()
      }
    }
    return TurnItem.CommandExecution(header.build(), input, description, exitCode, outputIndicatesFailure, clipped(outputOmitted), savedOutputPath, preview)
  }

  private fun fileSearch(): TurnItem {
    var pattern: String? = null
    readVariant(FileSearchFields) { pattern = reader.readStringOrNull() }
    return TurnItem.FileSearch(header.build(), pattern)
  }

  private fun webSearch(): TurnItem {
    var patterns: List<String> = emptyList()
    readVariant(WebSearchFields) { patterns = if (reader.readNull()) emptyList() else records.strings() }
    return TurnItem.WebSearch(header.build(), patterns)
  }

  private fun approvalRequest(): TurnItem {
    val r = reader
    var requestId = ""
    var requestKind = RequestKind.Unknown
    var prompt: String? = null
    var reason: String? = null
    var appName: String? = null
    var options: List<ApprovalOption>? = null
    var pushHooks: PushHooks? = null
    var fullAccessOverride: FullAccessOverride? = null
    readVariant(ApprovalRequestFields) { key ->
      when (key) {
        ApprovalRequestFields.requestId -> requestId = records.id()
        ApprovalRequestFields.requestKind -> requestKind = WireTokens.requestKind.readFrom(r)
        ApprovalRequestFields.prompt -> prompt = r.readStringOrNull()
        ApprovalRequestFields.reason -> reason = r.readStringOrNull()
        ApprovalRequestFields.appName -> appName = r.readStringOrNull()
        ApprovalRequestFields.options -> options = if (r.readNull()) null else approvalOptions()
        ApprovalRequestFields.pushHooks -> pushHooks = if (r.readNull()) null else pushHooks()
        ApprovalRequestFields.fullAccessOverride -> fullAccessOverride = ItemTokens.fullAccessOverride.readOrNull(r)
      }
    }
    return TurnItem.ApprovalRequest(header.build(), RuntimeRequestId(requestId), requestKind, prompt, reason, appName, options, pushHooks, fullAccessOverride)
  }

  private fun checkpoint(): ItemRead {
    var checkpointId = ""
    var files: List<CheckpointFile> = emptyList()
    var total: FileTotals? = null
    var filesOmitted = false
    readVariant(CheckpointFields) { key ->
      when (key) {
        CheckpointFields.checkpointId -> checkpointId = records.id()
        CheckpointFields.files -> files = records.checkpointFiles()
        CheckpointFields.filesTotal -> total = records.fileTotals()
        CheckpointFields.filesOmitted -> filesOmitted = reader.readBoolean()
      }
    }
    val partial = filesOmitted || (total != null && files.size < total.count)
    val item = TurnItem.Checkpoint(header.build(), checkpointId, files, total, clipped(partial))
    return ItemRead(item, if (filesOmitted) Omission(Omission.FILES) else Omission.None)
  }

  private inline fun messageItem(fields: ItemFields, build: (ItemHeader, String) -> TurnItem): TurnItem {
    var message = ""
    readVariant(fields) { message = reader.readString() }
    return build(header.build(), message)
  }

  private fun interruptRequest(): TurnItem {
    var message = ""
    var stoppedBy: ThreadReference? = null
    var unresponsiveAt = Timestamp.None
    readVariant(RunInterruptRequestFields) { key ->
      when (key) {
        RunInterruptRequestFields.stoppedBy -> stoppedBy = records.reference()
        RunInterruptRequestFields.message -> message = reader.readString()
        RunInterruptRequestFields.unresponsiveAt -> unresponsiveAt = reader.readTimestamp()
      }
    }
    return TurnItem.RunInterruptRequest(header.build(), message, unresponsiveAt, stoppedBy)
  }

  private fun systemNotice(): TurnItem {
    var message = ""
    var level: NoticeLevel? = null
    var providerThreadId: String? = null
    var server: String? = null
    var requested = false
    readVariant(SystemNoticeFields) { key ->
      when (key) {
        SystemNoticeFields.providerThreadId -> providerThreadId = records.idOrNull()
        SystemNoticeFields.mcpSignIn -> if (!reader.readNull()) {
          reader.readMembers(McpSignInFields) { field ->
            when (field) {
              McpSignInFields.server -> server = reader.readString()
              McpSignInFields.requested -> requested = reader.readBoolean()
            }
          }
        }
        SystemNoticeFields.message -> message = reader.readString()
        SystemNoticeFields.level -> level = ItemTokens.level.readOrNull(reader)
      }
    }
    val signIn = server?.takeIf { it.isNotBlank() && it.length <= 256 }?.let {
      McpSignIn(ThreadId(checkNotNull(records.ownerOfLastRecord)), providerThreadId, it, requested)
    }
    return TurnItem.SystemNotice(header.build(), message, level, signIn)
  }

  private fun error(): TurnItem {
    val r = reader
    var failureClass = ""
    var message = ""
    var code: String? = null
    readVariant(ErrorFields) {
      r.readMembers(FailureKeys) { key ->
        when (key) {
          FailureKeys.failureClass -> failureClass = records.pooled()
          FailureKeys.message -> message = r.readString()
          FailureKeys.code -> code = r.readStringOrNull()
        }
      }
    }
    return TurnItem.Error(header.build(), failureClass, message, code)
  }

  private fun compaction(): TurnItem {
    val r = reader
    var before: Long? = null
    var after: Long? = null
    readVariant(CompactionFields) { key ->
      when (key) {
        CompactionFields.beforeTokenCount -> before = if (r.readNull()) null else r.readCount()
        CompactionFields.afterTokenCount -> after = if (r.readNull()) null else r.readCount()
      }
    }
    return TurnItem.Compaction(header.build(), before, after)
  }

  private fun handoff(): TurnItem {
    var summary: String? = null
    readVariant(HandoffFields) { summary = reader.readStringOrNull() }
    return TurnItem.Handoff(header.build(), summary)
  }

  private fun fork(): TurnItem {
    var target = ""
    readVariant(ForkFields) { target = records.id() }
    return TurnItem.Fork(header.build(), ThreadId(target))
  }

  private fun threadCreated(): TurnItem {
    var target = ""
    readVariant(ThreadCreatedFields) { target = records.id() }
    return TurnItem.ThreadCreated(header.build(), ThreadId(target))
  }

  private fun secretRequest(): TurnItem {
    var label = ""
    var reason = ""
    val start = objectStart
    readVariant(SecretRequestFields) { key ->
      when (key) {
        SecretRequestFields.label -> label = reader.readString()
        SecretRequestFields.reason -> reason = reader.readString()
      }
    }
    val request = runCatching {
      val source = JsonReader(reader.text.substring(start, reader.pos))
      val compact = records.withReader(source)
      dev.deepu.fast.core.sidechat.decodeSecretRequest(source, dev.deepu.fast.core.domain.Visibility.Local) { compact.id() }
    }.getOrNull()
    return TurnItem.SecretRequest(header.build(), label, reason, request)
  }

  private fun linkRequest(): TurnItem {
    var reason = ""
    var target: String? = null
    var access: String? = null
    var hint: String? = null
    var linkStatus: String? = null
    var hasUrl = false
    readVariant(LinkRequestFields) { key ->
      when (key) {
        LinkRequestFields.reason -> reason = reader.readString()
        LinkRequestFields.environmentId -> target = records.idOrNull()
        LinkRequestFields.requestedAccess -> access = reader.readStringOrNull()
        LinkRequestFields.hint -> hint = reader.readStringOrNull()
        LinkRequestFields.linkStatus -> linkStatus = reader.readStringOrNull()
        LinkRequestFields.url -> hasUrl = reader.readStringOrNull() != null
      }
    }
    val item = header.build()
    val request = if (linkStatus != "pending") null else PeerRequest(
      ThreadId(checkNotNull(records.ownerOfLastRecord)), item.id, reason,
      if (hasUrl) null else target?.let(::EnvironmentId), access, hint,
    )
    return TurnItem.LinkRequest(item, reason, request, linkStatus)
  }

  private fun feedbackRequest(): TurnItem {
    var subject = ""
    readVariant(FeedbackRequestFields) {
      reader.readMembers(PreviewKeys) { subject = reader.readString() }
    }
    return TurnItem.FeedbackRequest(header.build(), subject)
  }

  private fun handoffRequest(): TurnItem {
    var label: String? = null
    var acceptedLabel: String? = null
    readVariant(HandoffRequestFields) { key ->
      when (key) {
        HandoffRequestFields.label -> label = reader.readStringOrNull()
        HandoffRequestFields.acceptedLabel -> acceptedLabel = reader.readStringOrNull()
      }
    }
    return TurnItem.HandoffRequest(header.build(), acceptedLabel ?: label)
  }

  private fun subagent(): ItemRead {
    val r = reader
    var subagentId = ""
    var nativeId: String? = null
    var origin = ""
    var providerInstanceId = ""
    var childThreadId: String? = null
    var prompt = ""
    var promptOmitted = false
    var progress: String? = null
    var result: String? = null
    var resultOmitted = false
    readVariant(SubagentFields) { key ->
      when (key) {
        SubagentFields.subagentId -> subagentId = records.id()
        SubagentFields.nativeItemRef -> if (!r.readNull()) {
          r.beginObject()
          while (true) when (r.nextKeyString() ?: break) {
            "nativeId" -> nativeId = r.readStringOrNull()
            else -> r.skipValue()
          }
        }
        SubagentFields.origin -> origin = records.pooled()
        SubagentFields.providerInstanceId -> providerInstanceId = records.id()
        SubagentFields.childThreadId -> childThreadId = records.idOrNull()
        SubagentFields.prompt -> prompt = r.readString()
        SubagentFields.promptOmitted -> promptOmitted = r.readBoolean()
        SubagentFields.progress -> progress = r.readStringOrNull()
        SubagentFields.result -> result = r.readStringOrNull()
        SubagentFields.resultOmitted -> resultOmitted = r.readBoolean()
      }
    }
    val item =
      TurnItem.Subagent(
        header.build(keepProviderTurnId = true), subagentId, origin, providerInstanceId, childThreadId?.let(::ThreadId), prompt, clipped(promptOmitted), progress,
        result, clipped(resultOmitted), nativeId,
      )
    return ItemRead(item, Omission.of(item))
  }

  private fun dynamicTool(): TurnItem {
    val r = reader
    var toolName: String? = null
    var input = DynamicToolFields.emptyInput
    var outputOmitted = false
    var outputExpired = false
    readVariant(DynamicToolFields) { key ->
      when (key) {
        DynamicToolFields.toolName -> toolName = records.pooledOrNull()
        DynamicToolFields.input -> input = if (r.readNull()) null else RawJson(r.readRaw())
        DynamicToolFields.outputExpired -> outputExpired = r.readBoolean()
        DynamicToolFields.outputOmitted -> outputOmitted = !r.readNull() && r.readBoolean()
      }
    }
    return TurnItem.DynamicTool(header.build(), toolName, input, clipped(outputOmitted && !outputExpired), outputExpired)
  }

  private fun objectRaw(): RawJson {
    if (!reader.isObject()) reader.fail("expected object")
    return RawJson(reader.readRaw())
  }

  private fun deferredWork(): DeferredWork {
    val r = reader
    var cursor = ""
    var itemCount = 0
    var lastOrdinal = 0L
    var deferredTurn = false
    r.readMembers(DeferredKeys) { key ->
      when (key) {
        DeferredKeys.cursor -> cursor = r.readString()
        DeferredKeys.itemCount -> itemCount = r.readIndex()
        DeferredKeys.lastOrdinal -> lastOrdinal = r.readCount()
        DeferredKeys.deferredTurn -> deferredTurn = r.readBoolean()
      }
    }
    return DeferredWork(cursor, itemCount, lastOrdinal, deferredTurn, LoadState.Idle)
  }

  private fun modelSwitchTarget(): String {
    var model = ""
    reader.readMembers(ModelSwitchKeys) { model = records.modelSelection() }
    return model
  }

  private fun steps(): List<TodoStep> {
    val r = reader
    r.beginArray()
    var out: ArrayList<TodoStep>? = null
    while (r.nextElement()) {
      var text = ""
      var status = TodoStepStatus.Unknown
      r.readMembers(StepKeys) { key ->
        when (key) {
          StepKeys.text -> text = r.readString()
          StepKeys.status -> status = ItemTokens.stepStatus.readFrom(r)
        }
      }
      (out ?: ArrayList<TodoStep>().also { out = it }).add(TodoStep(text, status))
    }
    return out ?: emptyList()
  }

  private fun questions(): List<Question> {
    val r = reader
    r.beginArray()
    val out = ArrayList<Question>()
    while (r.nextElement()) {
      var id = ""
      var header: String? = null
      var question = ""
      var options: List<QuestionOption> = emptyList()
      var multiSelect = false
      var minSelections = 0
      var maxSelections: Int? = null
      var required: Boolean? = null
      var allowCustomAnswer = true
      var initialAnswer: String? = null
      r.readMembers(QuestionKeys) { key ->
        when (key) {
          QuestionKeys.id -> id = r.readString()
          QuestionKeys.header -> header = r.readStringOrNull()
          QuestionKeys.question -> question = r.readString()
          QuestionKeys.options -> options = questionOptions()
          QuestionKeys.multiSelect -> multiSelect = !r.readNull() && r.readBoolean()
          QuestionKeys.maxSelections -> maxSelections = if (r.readNull()) null else r.readIndex()
          QuestionKeys.minSelections -> minSelections = if (r.readNull()) 0 else r.readIndex()
          QuestionKeys.required -> required = if (r.readNull()) null else r.readBoolean()
          QuestionKeys.allowCustomAnswer -> allowCustomAnswer = r.readNull() || r.readBoolean()
          QuestionKeys.initialAnswer -> initialAnswer = r.readStringOrNull()
        }
      }
      out.add(Question(id, header, question, options, multiSelect, minSelections, required, allowCustomAnswer, initialAnswer, maxSelections))
    }
    return out
  }

  private fun questionOptions(): List<QuestionOption> {
    val r = reader
    r.beginArray()
    val out = ArrayList<QuestionOption>()
    while (r.nextElement()) {
      var label = ""
      var description: String? = null
      var value: String? = null
      r.readMembers(QuestionOptionKeys) { key ->
        when (key) {
          QuestionOptionKeys.label -> label = r.readString()
          QuestionOptionKeys.description -> description = r.readStringOrNull()
          QuestionOptionKeys.value -> value = r.readStringOrNull()
        }
      }
      out.add(QuestionOption(label, description, value))
    }
    return out
  }

  private fun pushHooks(): PushHooks {
    val r = reader
    var branch = ""
    var files: List<String> = emptyList()
    var commands: List<PushHookCommand> = emptyList()
    r.readMembers(PushHooksKeys) { key ->
      when (key) {
        PushHooksKeys.branch -> branch = r.readString()
        PushHooksKeys.files -> files = records.strings()
        PushHooksKeys.commands -> {
          val out = ArrayList<PushHookCommand>()
          r.beginArray()
          while (r.nextElement()) {
            var name = ""
            var command = ""
            r.readMembers(PushHookCommandKeys) { field ->
              when (field) {
                PushHookCommandKeys.name -> name = r.readString()
                PushHookCommandKeys.command -> command = r.readString()
              }
            }
            out.add(PushHookCommand(name, command))
          }
          commands = out
        }
      }
    }
    return PushHooks(branch, files, commands)
  }

  private fun approvalOptions(): List<ApprovalOption> {
    val r = reader
    r.beginArray()
    val out = ArrayList<ApprovalOption>()
    while (r.nextElement()) {
      var decision = ""
      var label: String? = null
      var warning: String? = null
      var projectScope = false
      r.readMembers(ApprovalOptionKeys) { key ->
        when (key) {
          ApprovalOptionKeys.decision -> decision = records.pooled()
          ApprovalOptionKeys.label -> label = r.readStringOrNull()?.trim()?.ifEmpty { null }
          ApprovalOptionKeys.warning -> warning = r.readStringOrNull()?.trim()?.ifEmpty { null }
          ApprovalOptionKeys.scope -> projectScope = ItemTokens.projectScope.readOrNull(r) == true
        }
      }
      out.add(ApprovalOption(decision, label, warning, projectScope))
    }
    return out
  }

  private class Changes(val paths: List<String>, val single: FileAction?) {
    companion object {
      val NONE = Changes(emptyList(), null)
    }
  }

  private fun changes(): Changes {
    val r = reader
    r.beginArray()
    var paths: ArrayList<String>? = null
    var single: FileAction? = null
    while (r.nextElement()) {
      var path = ""
      var oldPath: String? = null
      var action: FileAction? = null
      r.readMembers(ChangeKeys) { key ->
        when (key) {
          ChangeKeys.path -> path = r.readString()
          ChangeKeys.operation -> action = ItemTokens.changeAction.readFrom(r)
          ChangeKeys.oldPath -> oldPath = r.readStringOrNull()
        }
      }
      single = if (action == FileAction.Edit && oldPath != null && oldPath != path) null else action
      (paths ?: ArrayList<String>().also { paths = it }).add(path)
    }
    val out = paths ?: return Changes.NONE
    return Changes(out, single.takeIf { out.size == 1 })
  }

  private fun sourceKind(): String? {
    var kind: String? = null
    reader.readMembers(SourceKeys) { kind = records.pooledOrNull() }
    return kind
  }
}
