package dev.deepu.fast.core.wire

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.Checkpoint
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Plan
import dev.deepu.fast.core.domain.PlanKind
import dev.deepu.fast.core.domain.PlanStatus
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadMeta
import dev.deepu.fast.core.domain.Timestamp

/**
 * Wire literals of one enum. A literal this build does not know reads as [unknown], and so does any
 * upstream literal named only in [ignoring], which keeps the drift test honest about the full set.
 */
internal class Tokens<E>(private val unknown: E, vararg literals: Pair<String, E>) : KeyTable() {
  private val values = literals.map { (literal, value) -> value.also { key(literal) } }

  fun ignoring(vararg literals: String): Tokens<E> = apply { skip(*literals) }

  fun readFrom(reader: JsonReader): E {
    val index = reader.readToken(this)
    return if (index < 0) unknown else values[index]
  }

  fun readOrNull(reader: JsonReader): E? = if (reader.readNull()) null else readFrom(reader)
}

internal object WireTokens {
  val runStatus =
    Tokens(
      RunStatus.Unknown,
      "idle" to RunStatus.Idle, "preparing" to RunStatus.Preparing, "queued" to RunStatus.Queued, "starting" to RunStatus.Starting,
      "running" to RunStatus.Running, "waiting" to RunStatus.Waiting, "completed" to RunStatus.Completed,
      "interrupted" to RunStatus.Interrupted, "failed" to RunStatus.Failed, "cancelled" to RunStatus.Cancelled,
      "rolled_back" to RunStatus.RolledBack,
    )
  val itemStatus =
    Tokens(
      ItemStatus.Unknown,
      "idle" to ItemStatus.Idle, "pending" to ItemStatus.Pending, "running" to ItemStatus.Running, "waiting" to ItemStatus.Waiting,
      "completed" to ItemStatus.Completed, "failed" to ItemStatus.Failed, "cancelled" to ItemStatus.Cancelled,
      "interrupted" to ItemStatus.Interrupted,
    )
  val attemptStatus =
    Tokens(
      AttemptStatus.Unknown,
      "pending" to AttemptStatus.Pending, "running" to AttemptStatus.Running, "completed" to AttemptStatus.Completed,
      "failed" to AttemptStatus.Failed, "interrupted" to AttemptStatus.Interrupted, "cancelled" to AttemptStatus.Cancelled,
      "superseded" to AttemptStatus.Superseded,
    )
  val role = Tokens(MessageRole.Unknown, "user" to MessageRole.User, "assistant" to MessageRole.Assistant, "system" to MessageRole.System)
  val requestStatus =
    Tokens(
      RequestStatus.Unknown,
      "pending" to RequestStatus.Pending, "resolved" to RequestStatus.Resolved, "expired" to RequestStatus.Expired,
      "cancelled" to RequestStatus.Cancelled,
    )
  val requestKind =
    Tokens(
      RequestKind.Unknown,
      "command" to RequestKind.Command, "file-change" to RequestKind.FileChange, "file-read" to RequestKind.FileRead,
      "permission" to RequestKind.Permission, "mcp-elicitation" to RequestKind.McpElicitation, "user_input" to RequestKind.UserInput,
      "dynamic_tool_call" to RequestKind.DynamicToolCall, "auth_refresh" to RequestKind.AuthRefresh,
    )
  val capability = Tokens(CapabilityType.Unknown, "live" to CapabilityType.Live, "message" to CapabilityType.Message, "not_resumable" to CapabilityType.NotResumable)
  val planKind = Tokens(PlanKind.Unknown, "proposed_plan" to PlanKind.ProposedPlan, "todo_list" to PlanKind.TodoList)
  val planStatus =
    Tokens(PlanStatus.Unknown, "draft" to PlanStatus.Draft, "active" to PlanStatus.Active, "completed" to PlanStatus.Completed, "superseded" to PlanStatus.Superseded)
  val runtimeMode =
    Tokens(
      RuntimeMode.Unknown,
      "approval-required" to RuntimeMode.ApprovalRequired, "auto-accept-edits" to RuntimeMode.AutoAcceptEdits, "auto" to RuntimeMode.Auto,
      "full-access" to RuntimeMode.FullAccess,
    )
  val interactionMode = Tokens(InteractionMode.Unknown, "default" to InteractionMode.Default, "plan" to InteractionMode.Plan)
  val settledOverride = Tokens(SettledOverride.Unknown, "active" to SettledOverride.Active, "settled" to SettledOverride.Settled)
  val image = Tokens(false, "image" to true).ignoring("file")
  val notLoaded = Tokens(false, "not_loaded" to true).ignoring("active", "archived", "closed", "error", "idle")
}

/** The capability type literal; the [ResponseCapability] it reads as also depends on its other members. */
internal enum class CapabilityType {
  Live,
  Message,
  NotResumable,
  Unknown,
}

internal object ThreadKeys : KeyTable("thread") {
  val id = required("id")
  val projectId = required("projectId")
  val title = required("title")
  val providerInstanceId = required("providerInstanceId")
  val modelSelection = required("modelSelection")
  val runtimeMode = required("runtimeMode")
  val interactionMode = required("interactionMode")
  val branch = required("branch")
  val worktreePath = required("worktreePath")
  val activeProviderThreadId = required("activeProviderThreadId")
  val lineage = required("lineage")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")
  val archivedAt = time("archivedAt")
  val settledAt = key("settledAt")
  val settledOverride = key("settledOverride")
  val lastVisitedAt = key("lastVisitedAt")
  val deletedAt = time("deletedAt")

  init {
    skip(
      "activeOrderAt", "activeOrderKey", "autoSettleDisabledAt", "branchPullRequest", "createdBy", "creationSource", "delegatedFrom",
      "forkedFrom", "group", "guestShare", "handoff", "historyOrigin", "issues", "lastSnoozeWakeAt", "lastTitleRegeneration",
      "limitRecovery", "linkOrigin", "linkedPullRequest", "movedSubagentBranches", "opens", "pinOrderKey", "pinnedAt", "pullRequests",
      "rollbackFailure", "rollbackRequestId", "rollbackUnrestored", "snoozedAt", "snoozedUntil", "tags", "titleRegeneration",
      "titleRenamed", "toolOverrides", "unsettledAt", "workflowRun",
    )
  }
}

internal object ModelSelectionKeys : KeyTable("modelSelection") {
  val instanceId = key("instanceId")
  val model = required("model")

  init {
    skip("options", "provider")
  }
}

internal object LineageKeys : KeyTable("lineage") {
  val parentThreadId = required("parentThreadId")
  val relationshipToParent = required("relationshipToParent")
  val rootThreadId = required("rootThreadId")

  init {
    skip("sideChat", "workflowStep")
  }
}

internal object CompactLineageKeys : KeyTable("lineage") {
  val parentThreadId = key("parentThreadId")
  val relationshipToParent = key("relationshipToParent")
  val rootThreadId = key("rootThreadId")

  init {
    check(parentThreadId == LineageKeys.parentThreadId && relationshipToParent == LineageKeys.relationshipToParent && rootThreadId == LineageKeys.rootThreadId)
  }
}

internal object RunKeys : KeyTable("run") {
  val id = required("id")
  val ordinal = required("ordinal")
  val status = required("status")
  val userMessageId = required("userMessageId")
  val providerInstanceId = required("providerInstanceId")
  val threadId = required("threadId")
  val requestedAt = time("requestedAt")
  val startedAt = time("startedAt")
  val completedAt = time("completedAt")

  init {
    skip(
      "activeAttemptId", "checkpointId", "contextHandoffId", "delegatedCompletion", "delegatedTaskId", "explicitQueue",
      "freshContext", "manualContinuationOfRunId", "modelSelection", "output", "outputSchema", "providerThreadId", "queueHeld",
      "queuePosition", "restartCancelledBackgroundWork", "restartContinuationOfRunId", "rootNodeId", "sourcePlanRef",
      "steerWhenReadyRunId", "usageLimitContinuationOfRunId", "workStartedAt", "workspacePreparation",
    )
  }
}

internal object AttemptKeys : KeyTable("attempt") {
  val id = required("id")
  val runId = required("runId")
  val rootNodeId = required("rootNodeId")
  val status = required("status")

  init {
    skip(
      "attemptOrdinal", "completedAt", "nativeThreadId", "providerInstanceId", "providerThreadId", "providerTurnId", "reason",
      "startedAt", "startedModes",
    )
  }
}

internal object MessageKeys : KeyTable("message") {
  val id = required("id")
  val runId = required("runId")
  val role = required("role")
  val text = required("text")
  val streaming = required("streaming")
  val attachments = required("attachments")
  val threadId = required("threadId")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")

  init {
    skip(
      "context", "createdBy", "creationSource", "delegatedCompletion", "followsThreadSelection", "idleCompaction", "linkedSender",
      "nodeId", "notification", "scheduledTaskId", "senderThreadId", "workflowScript",
    )
  }
}

internal object AttachmentKeys : KeyTable("attachment") {
  val id = required("id")
  val name = required("name")
  val mimeType = required("mimeType")
  val type = required("type")

  init {
    skip("fullSizeBytes", "sizeBytes", "source")
  }
}

internal object RequestKeys : KeyTable("request") {
  val id = required("id")
  val kind = required("kind")
  val status = required("status")
  val responseCapability = required("responseCapability")
  val providerTurnId = required("providerTurnId")
  val createdAt = time("createdAt")

  init {
    skip("answers", "decision", "feedback", "nativeRequestRef", "nodeId", "resolvedAt")
  }
}

internal object CapabilityKeys : KeyTable("capability") {
  val type = required("type")
  val supportsFeedback = key("supportsFeedback")

  init {
    skip("providerSessionId", "reason")
  }
}

internal object SubagentKeys : KeyTable("subagent") {
  val id = required("id")
  val title = required("title")
  val status = required("status")
  val childThreadId = required("childThreadId")
  val prompt = required("prompt")
  val promptOmitted = key("promptOmitted")
  val result = required("result")
  val resultOmitted = key("resultOmitted")
  val threadId = required("threadId")

  init {
    skip(
      "cancelledRunId", "completedAt", "completionDelivery", "completionWake", "createdBy", "driver", "executedModel", "model",
      "modelSelection", "nativeTaskRef", "origin", "parentNodeId", "parked", "progress", "providerInstanceId", "providerThreadId",
      "remoteChild", "runId", "startedAt", "updatedAt", "workflow",
    )
  }
}

internal object PlanKeys : KeyTable("plan") {
  val id = required("id")
  val kind = required("kind")
  val status = required("status")
  val markdown = key("markdown")
  val threadId = required("threadId")

  init {
    skip("detailInTurnItem", "explanation", "nodeId", "reportedByRunId", "runId", "steps")
  }
}

internal object CheckpointKeys : KeyTable("checkpoint") {
  val id = required("id")
  val files = required("files")
  val filesTotal = key("filesTotal")
  val threadId = required("threadId")

  init {
    skip(
      "appRunOrdinal", "capturedAt", "conversationOnly", "nodeId", "ordinalWithinScope", "parentCheckpointId", "ref", "runId",
      "scopeId", "status",
    )
  }
}

internal object CheckpointFileKeys : KeyTable("checkpointFile") {
  val path = required("path")
  val kind = required("kind")
  val additions = required("additions")
  val deletions = required("deletions")
}

internal object FileTotalsKeys : KeyTable("fileTotals") {
  val count = required("count")
  val additions = required("additions")
  val deletions = required("deletions")
}

internal object ProviderThreadKeys : KeyTable("providerThread") {
  val id = required("id")
  val appThreadId = required("appThreadId")
  val status = required("status")
  val firstRunOrdinal = required("firstRunOrdinal")
  val nativeThreadRef = required("nativeThreadRef")
  val providerSessionId = required("providerSessionId")

  init {
    skip(
      "contextUsage", "createdAt", "driver", "forkedFrom", "goal", "handoffIds", "lastRunOrdinal", "nativeConversationHeadRef",
      "nativeMetadata", "ownerNodeId", "pendingBackgroundTasks", "providerInstanceId", "updatedAt",
    )
  }
}

/** A lineage as read. A compact shell row leaves out a root equal to its own thread, which may come later in the row. */
internal class LineageRead(private val parent: ThreadId?, private val relationship: String?, private val root: ThreadId?) {
  fun rootedAt(self: ThreadId?): Lineage = Lineage(parent, relationship, root ?: self ?: throw WireFault("missing lineage.rootThreadId"))
}

/**
 * Reads typed records off a [JsonReader] in one pass. [ids] is the envelope's id table when the
 * compact-id form is in use: at record level a number under an id key is an index into it.
 */
internal class RecordReader(val reader: JsonReader, val pool: StringPool, private val ids: Array<String?>?) {
  /**
   * The thread that owns the record read last, as the record's own `threadId` names it. A codec clears it
   * before an event payload and compares it with the event's thread afterwards.
   */
  var owner: String? = null

  fun missing(what: String): Nothing = throw WireFault("missing $what")

  /** An entity id: a non-blank string, or under the compact-id form an index into the envelope's table. */
  fun id(): String {
    val id =
      if (reader.isNumber()) {
        val table = ids ?: throw WireFault("id index without an id table", OptIn.ThreadCompactIds)
        val index = reader.readLong()
        if (index < 0 || index >= table.size) throw WireFault("id index $index outside the table", OptIn.ThreadCompactIds)
        table[index.toInt()] ?: throw WireFault("id table entry $index is not a string", OptIn.ThreadCompactIds)
      } else reader.readPooled(pool)
    if (id.isBlank()) reader.fail("blank id")
    return id
  }

  fun idOrNull(): String? = if (reader.readNull()) null else id()

  /** An id, or null when the value cannot be one. For records whose shape this build does not know. */
  fun idIfUsable(): String? {
    val r = reader
    if (r.isString()) return r.readPooled(pool).ifBlank { null }
    val index = r.readWholeOrNull() ?: return null
    val table = ids ?: return null
    return if (index >= 0 && index < table.size) table[index.toInt()] else null
  }

  fun pooled(): String = reader.readPooled(pool)

  fun pooledOrNull(): String? = if (reader.readNull()) null else reader.readPooled(pool)

  fun strings(): List<String> {
    val r = reader
    r.beginArray()
    var out: ArrayList<String>? = null
    while (r.nextElement()) (out ?: ArrayList<String>().also { out = it }).add(r.readString())
    return out ?: emptyList()
  }

  fun threadMeta(): ThreadMeta {
    val r = reader
    var id = ""
    var projectId = ""
    var title = ""
    var providerInstanceId = ""
    var model = ""
    var runtimeMode = RuntimeMode.Unknown
    var interactionMode = InteractionMode.Unknown
    var branch: String? = null
    var worktreePath: String? = null
    var activeProviderThreadId: String? = null
    var lineage: Lineage? = null
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    var archivedAt = Timestamp.None
    var settledAt = Timestamp.None
    var settledOverride: SettledOverride? = null
    var lastVisitedAt = Timestamp.None
    var deletedAt = Timestamp.None
    r.readMembers(ThreadKeys) { key ->
      when (key) {
        ThreadKeys.id -> id = id()
        ThreadKeys.projectId -> projectId = id()
        ThreadKeys.title -> title = r.readString()
        ThreadKeys.providerInstanceId -> providerInstanceId = id()
        ThreadKeys.modelSelection -> model = modelSelection()
        ThreadKeys.runtimeMode -> runtimeMode = WireTokens.runtimeMode.readFrom(r)
        ThreadKeys.interactionMode -> interactionMode = WireTokens.interactionMode.readFrom(r)
        ThreadKeys.branch -> branch = r.readStringOrNull()
        ThreadKeys.worktreePath -> worktreePath = r.readStringOrNull()
        ThreadKeys.activeProviderThreadId -> activeProviderThreadId = idOrNull()
        ThreadKeys.lineage -> lineage = lineage(LineageKeys) { idOrNull() }.rootedAt(null)
        ThreadKeys.createdAt -> createdAt = r.readTimestamp()
        ThreadKeys.updatedAt -> updatedAt = r.readTimestamp()
        ThreadKeys.archivedAt -> archivedAt = r.readTimestamp()
        ThreadKeys.settledAt -> settledAt = r.readTimestamp()
        ThreadKeys.settledOverride -> settledOverride = WireTokens.settledOverride.readOrNull(r)
        ThreadKeys.lastVisitedAt -> lastVisitedAt = r.readTimestamp()
        ThreadKeys.deletedAt -> deletedAt = r.readTimestamp()
      }
    }
    return ThreadMeta(
      id = ThreadId(id),
      projectId = ProjectId(projectId),
      title = title,
      providerInstanceId = providerInstanceId,
      model = model,
      runtimeMode = runtimeMode,
      interactionMode = interactionMode,
      branch = branch,
      worktreePath = worktreePath,
      activeProviderThreadId = activeProviderThreadId,
      lineage = lineage!!,
      createdAt = createdAt,
      updatedAt = updatedAt.orElse(createdAt),
      archivedAt = archivedAt,
      settledAt = settledAt,
      settledOverride = settledOverride,
      lastVisitedAt = lastVisitedAt,
      deletedAt = deletedAt,
    )
  }

  /** The model a selection names. */
  fun modelSelection(): String {
    var model = ""
    reader.readMembers(ModelSelectionKeys) { key ->
      when (key) {
        ModelSelectionKeys.instanceId -> reader.skipValue()
        ModelSelectionKeys.model -> model = pooled()
      }
    }
    return model
  }

  /**
   * Reads a lineage under [keys]: [LineageKeys] for a full record, or [CompactLineageKeys] for a compact
   * shell row, which leaves out null links and a root equal to the row's own thread.
   */
  fun lineage(keys: KeyTable, resolve: () -> String?): LineageRead {
    var parent: String? = null
    var relationship: String? = null
    var root: String? = null
    reader.readMembers(keys) { key ->
      when (key) {
        LineageKeys.parentThreadId -> parent = resolve()
        LineageKeys.relationshipToParent -> relationship = pooledOrNull()
        LineageKeys.rootThreadId -> root = resolve()
      }
    }
    return LineageRead(parent?.let(::ThreadId), relationship, root?.let(::ThreadId))
  }

  fun run(): Run {
    val r = reader
    var id = ""
    var ordinal = 0L
    var status = RunStatus.Unknown
    var userMessageId = ""
    var providerInstanceId = ""
    var requestedAt = Timestamp.None
    var startedAt = Timestamp.None
    var completedAt = Timestamp.None
    r.readMembers(RunKeys) { key ->
      when (key) {
        RunKeys.id -> id = id()
        RunKeys.ordinal -> ordinal = r.readCount()
        RunKeys.status -> status = WireTokens.runStatus.readFrom(r)
        RunKeys.userMessageId -> userMessageId = id()
        RunKeys.providerInstanceId -> providerInstanceId = id()
        RunKeys.threadId -> owner = id()
        RunKeys.requestedAt -> requestedAt = r.readTimestamp()
        RunKeys.startedAt -> startedAt = r.readTimestamp()
        RunKeys.completedAt -> completedAt = r.readTimestamp()
      }
    }
    return Run(RunId(id), ordinal, status, MessageId(userMessageId), providerInstanceId, requestedAt, startedAt, completedAt)
  }

  fun attempt(): Attempt {
    val r = reader
    var id = ""
    var runId = ""
    var rootNodeId: String? = null
    var status = AttemptStatus.Unknown
    r.readMembers(AttemptKeys) { key ->
      when (key) {
        AttemptKeys.id -> id = id()
        AttemptKeys.runId -> runId = id()
        AttemptKeys.rootNodeId -> rootNodeId = idOrNull()
        AttemptKeys.status -> status = WireTokens.attemptStatus.readFrom(r)
      }
    }
    return Attempt(id, RunId(runId), rootNodeId, status)
  }

  fun message(): Message {
    val r = reader
    var id = ""
    var runId: String? = null
    var role = MessageRole.Unknown
    var text = ""
    var streaming = false
    var attachments: List<Attachment> = emptyList()
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    r.readMembers(MessageKeys) { key ->
      when (key) {
        MessageKeys.id -> id = id()
        MessageKeys.runId -> runId = idOrNull()
        MessageKeys.role -> role = WireTokens.role.readFrom(r)
        MessageKeys.text -> text = r.readString()
        MessageKeys.streaming -> streaming = r.readBoolean()
        MessageKeys.attachments -> attachments = attachments()
        MessageKeys.threadId -> owner = id()
        MessageKeys.createdAt -> createdAt = r.readTimestamp()
        MessageKeys.updatedAt -> updatedAt = r.readTimestamp()
      }
    }
    return Message(MessageId(id), runId?.let(::RunId), role, TextChunks.of(text), !streaming, attachments, createdAt, updatedAt)
  }

  fun attachments(): List<Attachment> {
    val r = reader
    r.beginArray()
    var out: ArrayList<Attachment>? = null
    while (r.nextElement()) {
      var id = ""
      var name = ""
      var mimeType = ""
      var image = false
      r.readMembers(AttachmentKeys) { key ->
        when (key) {
          AttachmentKeys.id -> id = r.readString()
          AttachmentKeys.name -> name = r.readString()
          AttachmentKeys.mimeType -> mimeType = pooled()
          AttachmentKeys.type -> image = WireTokens.image.readFrom(r)
        }
      }
      (out ?: ArrayList<Attachment>().also { out = it }).add(Attachment(id, name, mimeType, image))
    }
    return out ?: emptyList()
  }

  fun request(): RuntimeRequest {
    val r = reader
    var id = ""
    var kind = RequestKind.Unknown
    var status = RequestStatus.Unknown
    var capability: ResponseCapability = ResponseCapability.Unknown
    var providerTurnId: String? = null
    var createdAt = Timestamp.None
    r.readMembers(RequestKeys) { key ->
      when (key) {
        RequestKeys.id -> id = id()
        RequestKeys.kind -> kind = WireTokens.requestKind.readFrom(r)
        RequestKeys.status -> status = WireTokens.requestStatus.readFrom(r)
        RequestKeys.responseCapability -> capability = capability()
        RequestKeys.providerTurnId -> providerTurnId = idOrNull()
        RequestKeys.createdAt -> createdAt = r.readTimestamp()
      }
    }
    return RuntimeRequest(RuntimeRequestId(id), kind, status, capability, providerTurnId, createdAt)
  }

  private fun capability(): ResponseCapability {
    val r = reader
    var type = CapabilityType.Unknown
    var supportsFeedback = false
    r.readMembers(CapabilityKeys) { key ->
      when (key) {
        CapabilityKeys.type -> type = WireTokens.capability.readFrom(r)
        CapabilityKeys.supportsFeedback -> supportsFeedback = !r.readNull() && r.readBoolean()
      }
    }
    return when (type) {
      CapabilityType.Live -> ResponseCapability.Live(supportsFeedback)
      CapabilityType.Message -> ResponseCapability.Message
      CapabilityType.NotResumable -> ResponseCapability.NotResumable
      CapabilityType.Unknown -> ResponseCapability.Unknown
    }
  }

  fun subagent(): Subagent {
    val r = reader
    var id = ""
    var title: String? = null
    var status = ItemStatus.Unknown
    var childThreadId: String? = null
    var prompt = ""
    var promptOmitted = false
    var result: String? = null
    var resultOmitted = false
    r.readMembers(SubagentKeys) { key ->
      when (key) {
        SubagentKeys.id -> id = id()
        SubagentKeys.title -> title = r.readStringOrNull()
        SubagentKeys.status -> status = WireTokens.itemStatus.readFrom(r)
        SubagentKeys.childThreadId -> childThreadId = idOrNull()
        SubagentKeys.prompt -> prompt = r.readString()
        SubagentKeys.promptOmitted -> promptOmitted = r.readBoolean()
        SubagentKeys.result -> result = r.readStringOrNull()
        SubagentKeys.resultOmitted -> resultOmitted = r.readBoolean()
        SubagentKeys.threadId -> owner = id()
      }
    }
    return Subagent(id, title, status, childThreadId?.let(::ThreadId), prompt, clipped(promptOmitted), result, clipped(resultOmitted))
  }

  fun plan(): Plan {
    val r = reader
    var id = ""
    var kind = PlanKind.Unknown
    var status = PlanStatus.Unknown
    var markdown = ""
    r.readMembers(PlanKeys) { key ->
      when (key) {
        PlanKeys.id -> id = id()
        PlanKeys.kind -> kind = WireTokens.planKind.readFrom(r)
        PlanKeys.status -> status = WireTokens.planStatus.readFrom(r)
        PlanKeys.markdown -> markdown = r.readString()
        PlanKeys.threadId -> owner = id()
      }
    }
    return Plan(id, kind, status, TextChunks.of(markdown))
  }

  fun checkpoint(): Checkpoint {
    var id = ""
    var files: List<CheckpointFile> = emptyList()
    var total: FileTotals? = null
    reader.readMembers(CheckpointKeys) { key ->
      when (key) {
        CheckpointKeys.id -> id = id()
        CheckpointKeys.files -> files = checkpointFiles()
        CheckpointKeys.filesTotal -> total = fileTotals()
        CheckpointKeys.threadId -> owner = id()
      }
    }
    return Checkpoint(id, files, total)
  }

  fun checkpointFiles(): List<CheckpointFile> {
    val r = reader
    r.beginArray()
    var out: ArrayList<CheckpointFile>? = null
    while (r.nextElement()) {
      var path = ""
      var kind = ""
      var additions = 0
      var deletions = 0
      r.readMembers(CheckpointFileKeys) { key ->
        when (key) {
          CheckpointFileKeys.path -> path = r.readString()
          CheckpointFileKeys.kind -> kind = pooled()
          CheckpointFileKeys.additions -> additions = r.readIndex()
          CheckpointFileKeys.deletions -> deletions = r.readIndex()
        }
      }
      (out ?: ArrayList<CheckpointFile>().also { out = it }).add(CheckpointFile(path, kind, additions, deletions))
    }
    return out ?: emptyList()
  }

  fun fileTotals(): FileTotals {
    val r = reader
    var count = 0
    var additions = 0
    var deletions = 0
    r.readMembers(FileTotalsKeys) { key ->
      when (key) {
        FileTotalsKeys.count -> count = r.readIndex()
        FileTotalsKeys.additions -> additions = r.readIndex()
        FileTotalsKeys.deletions -> deletions = r.readIndex()
      }
    }
    return FileTotals(count, additions, deletions)
  }

  companion object {
    fun clipped(omitted: Boolean): Detail = if (omitted) Detail.ClippedIdle else Detail.Full

    /** Reads the `ids` table of an envelope. Each entry is a string, or a placeholder that faults only if an id names it. */
    fun idTable(reader: JsonReader): Array<String?> {
      val entries = ArrayList<String?>(64)
      reader.beginArray()
      while (reader.nextElement()) entries.add(if (reader.isString()) reader.readString() else null.also { reader.skipValue() })
      return entries.toTypedArray()
    }
  }
}
