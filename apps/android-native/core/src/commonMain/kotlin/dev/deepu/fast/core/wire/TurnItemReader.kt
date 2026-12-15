package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.AssistantPhase
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.DeferredWork
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.InputIntent
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.LoadState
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

/**
 * The members of one turn item variant. Every variant table starts with the same header keys, so a
 * header key has one index in all of them and the variant's own keys follow.
 */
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
    required("type")
    skip("nativeItemRef", "providerThreadId", "threadId", "toolIcon", "toolSource", "toolSurface")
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
    const val TYPE = 13
    const val HEADER_KEYS = 14
  }
}

/** A variant this build does not know: only its header is read, leniently. */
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

  init {
    skip("context", "idleCompaction", "linkedSender", "scheduledTaskId", "senderThreadId", "workflowScript")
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
  val questionAnswer = key("questionAnswer")
}

internal object FileChangeFields : ItemFields("file_change") {
  val fileName = required("fileName")
  val additions = key("additions")
  val deletions = key("deletions")
  val changes = key("changes")

  init {
    skip("diffStr", "newStr", "oldStr")
  }
}

internal object CommandExecutionFields : ItemFields("command_execution") {
  val input = required("input")
  val exitCode = key("exitCode")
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

  init {
    skip("fullAccessOverride", "pushHooks")
  }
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

  init {
    skip("unresponsiveAt")
  }
}

internal object RunInterruptResultFields : ItemFields("run_interrupt_result") {
  val message = required("message")
}

internal object SystemNoticeFields : ItemFields("system_notice") {
  val message = required("message")
  val level = key("level")

  init {
    skip("mcpSignIn")
  }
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

  init {
    skip(
      "environmentId", "failure", "hint", "label", "linkStatus", "linkedAccess", "linkedEnvironmentId", "linkedLabel", "requestedAccess",
      "url",
    )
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
  val toolName = required("toolName")
  val input = required("input")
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

private object HeaderScanKeys : KeyTable() {
  init {
    key("id")
    key("runId")
    key("nodeId")
    key("providerTurnId")
    key("parentItemId")
    key("ordinal")
    key("status")
    key("title")
    key("startedAt")
    key("updatedAt")
    key("completedAt")
    key("toolNonExecutionKind")
    key("deferredWork")
    key("type")
    key("nativeItemRef")
    key("providerThreadId")
    key("threadId")
    key("toolIcon")
    key("toolSource")
    key("toolSurface")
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

internal object ApprovalOptionKeys : KeyTable("approvalOption") {
  val decision = required("decision")
  val label = required("label")
  val warning = key("warning")
}

internal object ChangeKeys : KeyTable("change") {
  val path = required("path")

  init {
    skip("fileType", "mimeType", "oldPath", "operation")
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
      "childThreadId", "nodeId", "otherPullRequests", "providerThreadId", "providerTurnId", "pullRequest", "runId", "taskIds",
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
  val declined = Tokens(false, "declined" to true)
}

/** One decoded item and the bodies it arrived without, which its caller restores from the records it holds. */
internal class ItemRead(val item: TurnItem, val omission: Omission)

/**
 * Reads turn items. The `type` member picks the variant first, then the whole object is read once
 * against that variant's table, so a field name means what its own variant says it means.
 */
internal class TurnItemReader(private val records: RecordReader) {
  private val reader = records.reader
  private val header = Header()
  private var open = false
  private var initialSeen = 0L

  /** The item at the reader, or null for a variant this build does not know whose header is unusable. */
  fun read(): ItemRead? {
    val r = reader
    r.peek()
    val start = r.pos
    header.reset()
    r.beginObject()
    var headerSeen = 0L
    var badHeader = false
    var sawNonHeader = false
    while (true) {
      val key = r.nextKey(HeaderScanKeys)
      if (key == ItemFields.TYPE) break
      if (key == JsonReader.END) records.missing("item.type")
      if (key < 0) {
        sawNonHeader = true
        r.skipValue()
      } else if (key >= ItemFields.HEADER_KEYS) {
        r.skipValue()
      } else if (key == ItemFields.DEFERRED_WORK) {
        sawNonHeader = true
        r.skipValue()
      } else if (header.readSoft(key)) {
        headerSeen = headerSeen or (1L shl key)
      } else {
        badHeader = true
      }
    }
    r.peek()
    val typeStart = r.pos
    val type = r.readToken(ItemTypes)
    if (type < 0) {
      r.pos = start
      return unknown(typeStart)
    }
    if (badHeader || sawNonHeader) {
      r.pos = start
      header.reset()
      open = false
      initialSeen = 0L
    } else {
      open = true
      initialSeen = headerSeen or (1L shl ItemFields.TYPE)
    }
    return when (ItemTypes.variants[type]) {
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
      RunInterruptRequestFields -> plain(messageItem(RunInterruptRequestFields) { h, message -> TurnItem.RunInterruptRequest(h, message) })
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
  }

  private fun plain(item: TurnItem) = ItemRead(item, Omission.None)

  private inline fun readVariant(fields: ItemFields, member: (key: Int) -> Unit) {
    val h = header
    val r = reader
    var seen =
      if (open) {
        open = false
        initialSeen
      } else {
        r.beginObject()
        0L
      }
    while (true) {
      val key = r.nextKey(fields)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      if (key < Long.SIZE_BITS) seen = seen or (1L shl key)
      if (key < ItemFields.HEADER_KEYS) h.read(key) else member(key)
    }
    fields.checkRequired(seen)
  }

  private inner class Header {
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
    var declined = false
    var deferred: DeferredWork? = null

    fun reset() {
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
      declined = false
      deferred = null
    }

    fun readSoft(key: Int): Boolean {
      val r = reader
      return when (key) {
        ItemFields.ID -> {
          val value = records.readIdSoft() ?: return false
          id = value
          true
        }
        ItemFields.RUN_ID ->
          if (r.readNull()) {
            runId = null
            true
          } else {
            val value = records.readIdSoft() ?: return false
            runId = value
            true
          }
        ItemFields.NODE_ID ->
          if (r.readNull()) {
            nodeId = null
            true
          } else {
            val value = records.readIdSoft() ?: return false
            nodeId = value
            true
          }
        ItemFields.PROVIDER_TURN_ID ->
          if (r.readNull()) {
            providerTurnId = null
            true
          } else {
            val value = records.readIdSoft() ?: return false
            providerTurnId = value
            true
          }
        ItemFields.PARENT_ITEM_ID ->
          if (r.readNull()) {
            parentItemId = null
            true
          } else {
            val value = records.readIdSoft() ?: return false
            parentItemId = value
            true
          }
        ItemFields.ORDINAL -> {
          val value = r.readCountOrInvalid()
          if (value < 0L) {
            r.skipValue()
            false
          } else {
            ordinal = value
            true
          }
        }
        ItemFields.STATUS ->
          if (r.isString()) {
            status = WireTokens.itemStatus.readFrom(r)
            true
          } else {
            r.skipValue()
            false
          }
        ItemFields.TITLE ->
          if (r.readNull()) {
            title = null
            true
          } else if (r.isString()) {
            title = r.readString().trim().ifEmpty { null }
            true
          } else {
            r.skipValue()
            false
          }
        ItemFields.STARTED_AT ->
          if (r.readNull()) {
            startedAt = Timestamp.None
            true
          } else if (r.isString()) {
            startedAt = r.readTimestamp()
            true
          } else {
            r.skipValue()
            false
          }
        ItemFields.UPDATED_AT ->
          if (r.readNull()) {
            updatedAt = Timestamp.None
            true
          } else if (r.isString()) {
            updatedAt = r.readTimestamp()
            true
          } else {
            r.skipValue()
            false
          }
        ItemFields.COMPLETED_AT ->
          if (r.readNull()) {
            completedAt = Timestamp.None
            true
          } else if (r.isString()) {
            completedAt = r.readTimestamp()
            true
          } else {
            r.skipValue()
            false
          }
        ItemFields.TOOL_NON_EXECUTION_KIND ->
          if (r.readNull()) {
            declined = false
            true
          } else if (r.isString()) {
            declined = ItemTokens.declined.readFrom(r)
            true
          } else {
            r.skipValue()
            false
          }
        else -> {
          r.skipValue()
          false
        }
      }
    }

    fun read(key: Int) {
      val r = reader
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
        ItemFields.TOOL_NON_EXECUTION_KIND -> declined = ItemTokens.declined.readOrNull(r) == true
        ItemFields.DEFERRED_WORK -> deferred = deferredWork()
        else -> r.skipValue()
      }
    }

    fun build(): ItemHeader =
      ItemHeader(
        id = ItemId(id),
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
  }

  /** A future variant keeps its place as an unsupported row when its id and ordinal are usable. */
  private fun unknown(typeStart: Int): ItemRead? {
    val r = reader
    val start = r.pos
    r.pos = typeStart
    val type = r.readString()
    r.pos = start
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
      }
    }
    val item = TurnItem.UserMessage(header.build(), MessageId(messageId), text, attachments, inputIntent, createdBy, creationSource, freshContext, modelSwitchTo)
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
    readVariant(UserInputRequestFields) { key ->
      when (key) {
        UserInputRequestFields.requestId -> requestId = records.id()
        UserInputRequestFields.questions -> questions = questions()
        UserInputRequestFields.responseMode -> messageResponseMode = ItemTokens.messageResponse.readOrNull(r) == true
        UserInputRequestFields.questionAnswer -> answer = if (r.readNull()) null else objectRaw()
      }
    }
    return TurnItem.UserInputRequest(header.build(), RuntimeRequestId(requestId), questions, messageResponseMode, answer)
  }

  private fun fileChange(): TurnItem {
    val r = reader
    var fileName = ""
    var additions: Int? = null
    var deletions: Int? = null
    var paths: List<String> = emptyList()
    readVariant(FileChangeFields) { key ->
      when (key) {
        FileChangeFields.fileName -> fileName = r.readString()
        FileChangeFields.additions -> additions = if (r.readNull()) null else r.readIndex()
        FileChangeFields.deletions -> deletions = if (r.readNull()) null else r.readIndex()
        FileChangeFields.changes -> paths = if (r.readNull()) emptyList() else changePaths()
      }
    }
    return TurnItem.FileChange(header.build(), fileName, additions, deletions, paths.ifEmpty { if (fileName.isEmpty()) emptyList() else listOf(fileName) }, Detail.ClippedIdle)
  }

  private fun commandExecution(): TurnItem {
    val r = reader
    var input = ""
    var exitCode: Int? = null
    var outputIndicatesFailure = false
    var outputOmitted = false
    readVariant(CommandExecutionFields) { key ->
      when (key) {
        CommandExecutionFields.input -> input = r.readString()
        CommandExecutionFields.exitCode -> exitCode = if (r.readNull()) null else r.readInt()
        CommandExecutionFields.outputIndicatesFailure -> outputIndicatesFailure = !r.readNull() && r.readBoolean()
        CommandExecutionFields.outputOmitted -> outputOmitted = !r.readNull() && r.readBoolean()
      }
    }
    return TurnItem.CommandExecution(header.build(), input, exitCode, outputIndicatesFailure, clipped(outputOmitted))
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
    readVariant(ApprovalRequestFields) { key ->
      when (key) {
        ApprovalRequestFields.requestId -> requestId = records.id()
        ApprovalRequestFields.requestKind -> requestKind = WireTokens.requestKind.readFrom(r)
        ApprovalRequestFields.prompt -> prompt = r.readStringOrNull()
        ApprovalRequestFields.reason -> reason = r.readStringOrNull()
        ApprovalRequestFields.appName -> appName = r.readStringOrNull()
        ApprovalRequestFields.options -> options = if (r.readNull()) null else approvalOptions()
      }
    }
    return TurnItem.ApprovalRequest(header.build(), RuntimeRequestId(requestId), requestKind, prompt, reason, appName, options)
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

  private fun systemNotice(): TurnItem {
    var message = ""
    var level: NoticeLevel? = null
    readVariant(SystemNoticeFields) { key ->
      when (key) {
        SystemNoticeFields.message -> message = reader.readString()
        SystemNoticeFields.level -> level = ItemTokens.level.readOrNull(reader)
      }
    }
    return TurnItem.SystemNotice(header.build(), message, level)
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
    readVariant(SecretRequestFields) { key ->
      when (key) {
        SecretRequestFields.label -> label = reader.readString()
        SecretRequestFields.reason -> reason = reader.readString()
      }
    }
    return TurnItem.SecretRequest(header.build(), label, reason)
  }

  private fun linkRequest(): TurnItem {
    var reason = ""
    readVariant(LinkRequestFields) { reason = reader.readString() }
    return TurnItem.LinkRequest(header.build(), reason)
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
        header.build(), subagentId, origin, providerInstanceId, childThreadId?.let(::ThreadId), prompt, clipped(promptOmitted), progress,
        result, clipped(resultOmitted),
      )
    return ItemRead(item, Omission.of(item))
  }

  private fun dynamicTool(): TurnItem {
    val r = reader
    var toolName: String? = null
    var input: RawJson? = null
    var outputOmitted = false
    readVariant(DynamicToolFields) { key ->
      when (key) {
        DynamicToolFields.toolName -> toolName = records.pooledOrNull()
        DynamicToolFields.input -> input = if (r.readNull()) null else RawJson(r.readRaw())
        DynamicToolFields.outputOmitted -> outputOmitted = !r.readNull() && r.readBoolean()
      }
    }
    return TurnItem.DynamicTool(header.build(), toolName, input, clipped(outputOmitted))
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
    var out: ArrayList<Question>? = null
    while (r.nextElement()) {
      var id = ""
      var header: String? = null
      var question = ""
      var options: List<QuestionOption> = emptyList()
      var multiSelect = false
      var minSelections = 0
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
          QuestionKeys.minSelections -> minSelections = if (r.readNull()) 0 else r.readIndex()
          QuestionKeys.required -> required = if (r.readNull()) null else r.readBoolean()
          QuestionKeys.allowCustomAnswer -> allowCustomAnswer = r.readNull() || r.readBoolean()
          QuestionKeys.initialAnswer -> initialAnswer = r.readStringOrNull()
        }
      }
      (out ?: ArrayList<Question>().also { out = it }).add(Question(id, header, question, options, multiSelect, minSelections, required, allowCustomAnswer, initialAnswer))
    }
    return out ?: emptyList()
  }

  private fun questionOptions(): List<QuestionOption> {
    val r = reader
    r.beginArray()
    var out: ArrayList<QuestionOption>? = null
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
      (out ?: ArrayList<QuestionOption>().also { out = it }).add(QuestionOption(label, description, value))
    }
    return out ?: emptyList()
  }

  private fun approvalOptions(): List<ApprovalOption> {
    val r = reader
    r.beginArray()
    var out: ArrayList<ApprovalOption>? = null
    while (r.nextElement()) {
      var decision = ""
      var label: String? = null
      var warning: String? = null
      r.readMembers(ApprovalOptionKeys) { key ->
        when (key) {
          ApprovalOptionKeys.decision -> decision = records.pooled()
          ApprovalOptionKeys.label -> label = r.readStringOrNull()?.trim()?.ifEmpty { null }
          ApprovalOptionKeys.warning -> warning = r.readStringOrNull()?.trim()?.ifEmpty { null }
        }
      }
      (out ?: ArrayList<ApprovalOption>().also { out = it }).add(ApprovalOption(decision, label, warning))
    }
    return out ?: emptyList()
  }

  private fun changePaths(): List<String> {
    val r = reader
    r.beginArray()
    var out: ArrayList<String>? = null
    while (r.nextElement()) {
      r.readMembers(ChangeKeys) { (out ?: ArrayList<String>().also { out = it }).add(r.readString()) }
    }
    return out ?: emptyList()
  }

  private fun sourceKind(): String? {
    var kind: String? = null
    reader.readMembers(SourceKeys) { kind = records.pooledOrNull() }
    return kind
  }
}
