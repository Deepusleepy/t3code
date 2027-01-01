package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.modelOptions
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.BackgroundKind
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.Checkpoint
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.GuestAuthor
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LinkedSender
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageOrigin
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.MessageSender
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
  val preparesWorktree = Tokens(false, "worktree" to true).ignoring("root", "existing_worktree")
  val image = Tokens(false, "image" to true).ignoring("file")
  val notLoaded = Tokens(false, "not_loaded" to true).ignoring("active", "archived", "closed", "error", "idle")
  val subagent = Tokens(false, "subagent" to true).ignoring("fork")
  val byProvider = Tokens(false, "provider" to true).ignoring("web", "mobile", "mcp", "server")
  val backgroundKind =
    Tokens(BackgroundKind.Task, "command" to BackgroundKind.Command, "monitor" to BackgroundKind.Monitor, "subagent" to BackgroundKind.Subagent, "background_task" to BackgroundKind.Task)
  val liveActivity = Tokens(false, "preparing" to true, "starting" to true, "running" to true, "waiting" to true)
}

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
  val guestShare = key("guestShare")
  val movedFrom = key("movedFrom")
  val launchedFrom = key("launchedFrom")

  init {
    skip(
      "activeOrderAt", "activeOrderKey", "autoSettleDisabledAt", "branchPullRequest", "createdBy", "creationSource", "delegatedFrom",
      "forkedFrom", "group", "handoff", "historyOrigin", "issues", "lastSnoozeWakeAt", "lastTitleRegeneration",
      "limitRecovery", "linkOrigin", "linkedPullRequest", "movedSubagentBranches", "opens", "pinOrderKey", "pinnedAt", "pullRequests",
      "rollbackFailure", "rollbackRequestId", "rollbackUnrestored", "snoozedAt", "snoozedUntil", "tags", "titleRegeneration",
      "titleRenamed", "toolOverrides", "unsettledAt", "workflowRun",
    )
  }
}

internal object GuestShareKeys : KeyTable("guestShare") {
  val expiresAt = required("expiresAt")

  init {
    skip("createdAt", "guestName", "host", "id", "messages")
  }
}

internal object ModelSelectionKeys : KeyTable("modelSelection") {
  val instanceId = key("instanceId")
  val model = required("model")

  val options = key("options")
  val provider = key("provider")
}

internal object LineageKeys : KeyTable("lineage") {
  val parentThreadId = required("parentThreadId")
  val relationshipToParent = required("relationshipToParent")
  val rootThreadId = required("rootThreadId")
  val sideChat = key("sideChat")
  val workflowStep = key("workflowStep")

  init {
    skip("sideChatContextThreadId")
  }
}

internal object CompactLineageKeys : KeyTable("lineage") {
  val parentThreadId = key("parentThreadId")
  val relationshipToParent = key("relationshipToParent")
  val rootThreadId = key("rootThreadId")
  val sideChat = key("sideChat")
  val workflowStep = key("workflowStep")

  init {
    check(
      parentThreadId == LineageKeys.parentThreadId && relationshipToParent == LineageKeys.relationshipToParent && rootThreadId == LineageKeys.rootThreadId &&
        sideChat == LineageKeys.sideChat && workflowStep == LineageKeys.workflowStep
    )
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
  val queuePosition = key("queuePosition")
  val activeAttemptId = defaulted("activeAttemptId")
  val queueHeld = key("queueHeld")
  val workspacePreparation = key("workspacePreparation")
  val modelSelection = required("modelSelection")

  init {
    skip(
      "checkpointId", "contextHandoffId", "delegatedCompletion", "delegatedTaskId", "explicitQueue",
      "freshContext", "manualContinuationOfRunId", "output", "outputSchema", "providerThreadId",
      "restartCancelledBackgroundWork", "restartContinuationOfRunId", "rootNodeId", "sourcePlanRef",
      "steerWhenReadyRunId", "usageLimitContinuationOfRunId", "workStartedAt",
    )
  }
}

internal object WorkspacePreparationKeys : KeyTable("workspacePreparation") {
  val type = required("type")

  init {
    skip("baseRef", "branch", "discoveredOptional", "repositories", "startFromOrigin", "worktreePath")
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
  val createdBy = required("createdBy")
  val creationSource = required("creationSource")
  val senderThreadId = key("senderThreadId")
  val linkedSender = key("linkedSender")
  val scheduledTaskId = key("scheduledTaskId")
  val context = key("context")
  val delegatedCompletion = key("delegatedCompletion")
  val notification = key("notification")
  val followsThreadSelection = key("followsThreadSelection")

  init {
    skip("idleCompaction", "mediaSizes", "nodeId", "workflowScript")
  }
}

internal object LinkedSenderKeys : KeyTable("linkedSender") {
  val environmentId = required("environmentId")
  val threadId = required("threadId")
  val title = required("title")
}

internal object MessageContextKeys : KeyTable("messageContext") {
  val guest = key("guest")

  init {
    skip("version", "records")
  }
}

internal object GuestKeys : KeyTable("guest") {
  val name = required("name")
  val text = required("text")

  init {
    skip("guestMessageId", "shareId")
  }
}

internal object AttachmentKeys : KeyTable("attachment") {
  val id = required("id")
  val name = required("name")
  val mimeType = required("mimeType")
  val type = required("type")
  val sizeBytes = required("sizeBytes")

  init {
    skip("fullSizeBytes", "source")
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

internal class LineageRead(private val parent: ThreadId?, private val root: ThreadId?, private val kind: LineageKind) {
  fun rootedAt(self: ThreadId?): Lineage = Lineage(parent, root ?: self ?: throw WireFault("missing lineage.rootThreadId"), kind)
}

internal class RecordReader(val reader: JsonReader, val pool: StringPool, private val ids: Array<String?>?) {
  fun withReader(source: JsonReader) = RecordReader(source, pool, ids)

  var ownerOfLastRecord: String? = null

  fun missing(what: String): Nothing = throw WireFault("missing $what")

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

  private object ReferenceKeys : KeyTable("thread reference") {
    val threadId = required("threadId")
    val environmentId = key("environmentId")
    val title = key("title")
  }

  fun reference(readId: () -> String? = ::idOrNull): ThreadReference? {
    if (reader.readNull()) return null
    var thread: String? = null
    var environment: String? = null
    var title: String? = null
    reader.readMembers(ReferenceKeys) { key ->
      when (key) {
        ReferenceKeys.threadId -> thread = readId()
        ReferenceKeys.environmentId -> environment = readId()
        ReferenceKeys.title -> title = reader.readStringOrNull()
      }
    }
    return ThreadReference(ThreadId(thread ?: missing("threadId")), environment?.let(::EnvironmentId), title)
  }

  fun threadMeta(): ThreadMeta {
    val r = reader
    var id = ""
    var projectId = ""
    var title = ""
    var providerInstanceId = ""
    lateinit var selection: ModelSelection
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
    var guestLinkUntil = Timestamp.None
    var movedFrom: ThreadReference? = null
    var launchedFrom: ThreadReference? = null
    r.readMembers(ThreadKeys) { key ->
      when (key) {
        ThreadKeys.id -> id = id()
        ThreadKeys.projectId -> projectId = id()
        ThreadKeys.title -> title = r.readString()
        ThreadKeys.providerInstanceId -> providerInstanceId = id()
        ThreadKeys.modelSelection -> selection = this.selection()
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
        ThreadKeys.movedFrom -> movedFrom = reference()
        ThreadKeys.launchedFrom -> launchedFrom = reference()
        ThreadKeys.guestShare -> guestLinkUntil = guestLinkUntil()
      }
    }
    return ThreadMeta(
      id = ThreadId(id),
      movedFrom = movedFrom,
      launchedFrom = launchedFrom,
      projectId = ProjectId(projectId),
      title = title,
      providerInstanceId = providerInstanceId,
      model = selection.model,
      selectionInstanceId = selection.instanceId,
      options = selection.options,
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
      guestLinkUntil = guestLinkUntil,
    )
  }

  private fun guestLinkUntil(): Timestamp {
    var until = Timestamp.None
    if (!reader.readNull()) reader.readMembers(GuestShareKeys) { until = reader.readTimestamp() }
    return until
  }

  fun selection(resolve: (() -> String?)? = null): ModelSelection {
    var instance: String? = null
    var legacy: String? = null
    var options: List<ModelOption>? = null
    var model = ""
    reader.readMembers(ModelSelectionKeys) { key ->
      when (key) {
        ModelSelectionKeys.instanceId -> instance = if (resolve == null) idOrNull() else resolve()
        ModelSelectionKeys.provider -> legacy = if (resolve == null) idOrNull() else resolve()
        ModelSelectionKeys.options -> options = reader.modelOptions()
        ModelSelectionKeys.model -> model = if (resolve == null) pooled() else resolve() ?: reader.fail("null model")
      }
    }
    return ModelSelection(instance ?: legacy, model, options)
  }

  fun modelSelection(): String {
    var model = ""
    reader.readMembers(ModelSelectionKeys) { key ->
      when (key) {
        ModelSelectionKeys.model -> model = pooled()
        else -> reader.skipValue()
      }
    }
    return model
  }

  fun lineage(keys: KeyTable, resolve: () -> String?): LineageRead {
    var parent: String? = null
    var root: String? = null
    var subagent = false
    var sideChat = false
    var workflowStep = false
    reader.readMembers(keys) { key ->
      when (key) {
        LineageKeys.parentThreadId -> parent = resolve()
        LineageKeys.relationshipToParent -> subagent = WireTokens.subagent.readOrNull(reader) == true
        LineageKeys.rootThreadId -> root = resolve()
        LineageKeys.sideChat -> sideChat = !reader.readNull() && reader.readBoolean()
        LineageKeys.workflowStep -> workflowStep = !reader.readNull() && reader.readBoolean()
      }
    }
    val kind =
      when {
        sideChat -> LineageKind.SideChat
        subagent -> LineageKind.Subagent
        workflowStep -> LineageKind.WorkflowStep
        else -> LineageKind.Listed
      }
    return LineageRead(parent?.let(::ThreadId), root?.let(::ThreadId), kind)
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
    var queuePosition = 0
    var queueHeld = false
    var preparesWorktree = false
    var model: String? = null
    var activeAttemptId: String? = null
    r.readMembers(RunKeys) { key ->
      when (key) {
        RunKeys.activeAttemptId -> activeAttemptId = idOrNull()
        RunKeys.id -> id = id()
        RunKeys.ordinal -> ordinal = r.readCount()
        RunKeys.status -> status = WireTokens.runStatus.readFrom(r)
        RunKeys.userMessageId -> userMessageId = id()
        RunKeys.providerInstanceId -> providerInstanceId = id()
        RunKeys.threadId -> ownerOfLastRecord = id()
        RunKeys.requestedAt -> requestedAt = r.readTimestamp()
        RunKeys.startedAt -> startedAt = r.readTimestamp()
        RunKeys.completedAt -> completedAt = r.readTimestamp()
        RunKeys.queuePosition -> queuePosition = if (r.readNull()) 0 else r.readCount().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        RunKeys.queueHeld -> if (!r.readNull()) queueHeld = r.readBoolean()
        RunKeys.workspacePreparation -> if (!r.readNull()) r.readMembers(WorkspacePreparationKeys) { preparesWorktree = WireTokens.preparesWorktree.readFrom(r) }
        RunKeys.modelSelection -> model = modelSelection()
      }
    }
    return Run(RunId(id), ordinal, status, MessageId(userMessageId), providerInstanceId, requestedAt, startedAt, completedAt, queuePosition, queueHeld, preparesWorktree, model, activeAttemptId)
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
    var createdBy = ""
    var creationSource = ""
    var senderThreadId: String? = null
    var linked: LinkedSender? = null
    var scheduledTaskId: String? = null
    var guest: GuestAuthor? = null
    var automatic = false
    var followsThreadModel = false
    r.readMembers(MessageKeys) { key ->
      when (key) {
        MessageKeys.id -> id = id()
        MessageKeys.runId -> runId = idOrNull()
        MessageKeys.role -> role = WireTokens.role.readFrom(r)
        MessageKeys.text -> text = r.readString()
        MessageKeys.streaming -> streaming = r.readBoolean()
        MessageKeys.attachments -> attachments = attachments()
        MessageKeys.threadId -> ownerOfLastRecord = id()
        MessageKeys.createdAt -> createdAt = r.readTimestamp()
        MessageKeys.updatedAt -> updatedAt = r.readTimestamp()
        MessageKeys.createdBy -> createdBy = pooled()
        MessageKeys.creationSource -> creationSource = pooled()
        MessageKeys.senderThreadId -> senderThreadId = idOrNull()
        MessageKeys.linkedSender -> linked = linkedSenderOrNull()
        MessageKeys.scheduledTaskId -> scheduledTaskId = idOrNull()
        MessageKeys.context -> guest = contextGuestOrNull()
        MessageKeys.delegatedCompletion, MessageKeys.notification ->
          if (!r.readNull()) {
            automatic = true
            r.skipValue()
          }
        MessageKeys.followsThreadSelection -> followsThreadModel = !r.readNull() && r.readBoolean()
      }
    }
    val sender = MessageSender.of(senderThreadId, linked, scheduledTaskId, guest)
    return Message(MessageId(id), runId?.let(::RunId), role, text, !streaming, attachments, createdAt, updatedAt, MessageOrigin.of(role, createdBy, creationSource, sender), automatic, followsThreadModel)
  }

  fun linkedSenderOrNull(): LinkedSender? {
    val r = reader
    if (r.readNull()) return null
    var environmentId = ""
    var threadId = ""
    var title = ""
    r.readMembers(LinkedSenderKeys) { key ->
      when (key) {
        LinkedSenderKeys.environmentId -> environmentId = id()
        LinkedSenderKeys.threadId -> threadId = id()
        LinkedSenderKeys.title -> title = r.readString()
      }
    }
    return LinkedSender(EnvironmentId(environmentId), ThreadId(threadId), title)
  }

  fun contextGuestOrNull(): GuestAuthor? {
    val r = reader
    if (r.readNull()) return null
    var guest: GuestAuthor? = null
    r.readMembers(MessageContextKeys) {
      if (r.readNull()) return@readMembers
      var name = ""
      var text = ""
      r.readMembers(GuestKeys) { key ->
        when (key) {
          GuestKeys.name -> name = r.readString()
          GuestKeys.text -> text = r.readString()
        }
      }
      guest = GuestAuthor(name, text)
    }
    return guest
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
      var sizeBytes = 0L
      r.readMembers(AttachmentKeys) { key ->
        when (key) {
          AttachmentKeys.id -> id = r.readString()
          AttachmentKeys.name -> name = r.readString()
          AttachmentKeys.mimeType -> mimeType = pooled()
          AttachmentKeys.type -> image = WireTokens.image.readFrom(r)
          AttachmentKeys.sizeBytes -> sizeBytes = r.readLong()
        }
      }
      (out ?: ArrayList<Attachment>().also { out = it }).add(Attachment(id, name, mimeType, image, sizeBytes))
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
        SubagentKeys.threadId -> ownerOfLastRecord = id()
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
        PlanKeys.threadId -> ownerOfLastRecord = id()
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
        CheckpointKeys.threadId -> ownerOfLastRecord = id()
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

    fun idTable(reader: JsonReader): Array<String?> {
      val entries = ArrayList<String?>(64)
      reader.beginArray()
      while (reader.nextElement()) entries.add(if (reader.isString()) reader.readString() else null.also { reader.skipValue() })
      return entries.toTypedArray()
    }
  }
}
