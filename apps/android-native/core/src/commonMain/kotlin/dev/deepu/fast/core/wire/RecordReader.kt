package dev.deepu.fast.core.wire

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.Checkpoint
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.Omission
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Plan
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadMeta
import dev.deepu.fast.core.domain.Timestamp

/** Wire literals of one enum. A literal this build does not know reads as [unknown]. */
internal class Tokens<E>(private val unknown: E, vararg literals: Pair<String, E>) : KeyTable() {
  private val values = literals.map { (literal, value) -> value.also { key(literal) } }

  fun read(reader: JsonReader): E {
    val index = reader.readToken(this)
    return if (index < 0) unknown else values[index]
  }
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
  val role = Tokens(MessageRole.Unknown, "user" to MessageRole.User, "assistant" to MessageRole.Assistant, "system" to MessageRole.System)
  val requestStatus =
    Tokens(
      RequestStatus.Unknown,
      "pending" to RequestStatus.Pending, "resolved" to RequestStatus.Resolved, "expired" to RequestStatus.Expired,
      "cancelled" to RequestStatus.Cancelled,
    )
  val capability =
    Tokens(
      ResponseCapability.Unknown,
      "live" to ResponseCapability.Live, "message" to ResponseCapability.Message, "not_resumable" to ResponseCapability.NotResumable,
    )
  val superseded = Tokens(false, "superseded" to true)
}

internal object ThreadKeys : KeyTable() {
  val id = key("id")
  val projectId = key("projectId")
  val title = key("title")
  val providerInstanceId = key("providerInstanceId")
  val modelSelection = key("modelSelection")
  val runtimeMode = key("runtimeMode")
  val interactionMode = key("interactionMode")
  val branch = key("branch")
  val worktreePath = key("worktreePath")
  val activeProviderThreadId = key("activeProviderThreadId")
  val lineage = key("lineage")
  val createdAt = key("createdAt")
  val updatedAt = key("updatedAt")
  val archivedAt = key("archivedAt")
  val settledAt = key("settledAt")
  val settledOverride = key("settledOverride")
  val lastVisitedAt = key("lastVisitedAt")
  val deletedAt = key("deletedAt")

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

internal object ModelSelectionKeys : KeyTable() {
  val instanceId = key("instanceId")
  val model = key("model")

  init {
    skip("options", "provider")
  }
}

internal object LineageKeys : KeyTable() {
  val parentThreadId = key("parentThreadId")
  val relationshipToParent = key("relationshipToParent")
  val rootThreadId = key("rootThreadId")

  init {
    skip("sideChat", "workflowStep")
  }
}

internal object RunKeys : KeyTable() {
  val id = key("id")
  val ordinal = key("ordinal")
  val status = key("status")
  val userMessageId = key("userMessageId")
  val providerInstanceId = key("providerInstanceId")
  val requestedAt = key("requestedAt")
  val startedAt = key("startedAt")
  val completedAt = key("completedAt")

  init {
    skip(
      "activeAttemptId", "checkpointId", "contextHandoffId", "delegatedCompletion", "delegatedTaskId", "explicitQueue",
      "freshContext", "manualContinuationOfRunId", "modelSelection", "output", "outputSchema", "providerThreadId", "queueHeld",
      "queuePosition", "restartCancelledBackgroundWork", "restartContinuationOfRunId", "rootNodeId", "sourcePlanRef",
      "steerWhenReadyRunId", "threadId", "usageLimitContinuationOfRunId", "workStartedAt", "workspacePreparation",
    )
  }
}

internal object AttemptKeys : KeyTable() {
  val id = key("id")
  val runId = key("runId")
  val rootNodeId = key("rootNodeId")
  val status = key("status")

  init {
    skip(
      "attemptOrdinal", "completedAt", "nativeThreadId", "providerInstanceId", "providerThreadId", "providerTurnId", "reason",
      "startedAt", "startedModes",
    )
  }
}

internal object MessageKeys : KeyTable() {
  val id = key("id")
  val runId = key("runId")
  val role = key("role")
  val text = key("text")
  val streaming = key("streaming")
  val attachments = key("attachments")
  val createdAt = key("createdAt")
  val updatedAt = key("updatedAt")

  init {
    skip(
      "context", "createdBy", "creationSource", "delegatedCompletion", "followsThreadSelection", "idleCompaction", "linkedSender",
      "nodeId", "notification", "scheduledTaskId", "senderThreadId", "threadId", "workflowScript",
    )
  }
}

internal object AttachmentKeys : KeyTable() {
  val id = key("id")
  val name = key("name")
  val mimeType = key("mimeType")
  val type = key("type")

  init {
    skip("fullSizeBytes", "sizeBytes", "source")
  }
}

internal object RequestKeys : KeyTable() {
  val id = key("id")
  val kind = key("kind")
  val status = key("status")
  val responseCapability = key("responseCapability")
  val providerTurnId = key("providerTurnId")
  val createdAt = key("createdAt")

  init {
    skip("answers", "decision", "feedback", "nativeRequestRef", "nodeId", "resolvedAt")
  }
}

internal object CapabilityKeys : KeyTable() {
  val type = key("type")

  init {
    skip("providerSessionId", "reason", "supportsFeedback")
  }
}

internal object SubagentKeys : KeyTable() {
  val id = key("id")
  val title = key("title")
  val status = key("status")
  val childThreadId = key("childThreadId")
  val prompt = key("prompt")
  val promptOmitted = key("promptOmitted")
  val result = key("result")
  val resultOmitted = key("resultOmitted")

  init {
    skip(
      "cancelledRunId", "completedAt", "completionDelivery", "completionWake", "createdBy", "driver", "executedModel", "model",
      "modelSelection", "nativeTaskRef", "origin", "parentNodeId", "parked", "progress", "providerInstanceId", "providerThreadId",
      "remoteChild", "runId", "startedAt", "threadId", "updatedAt", "workflow",
    )
  }
}

internal object PlanKeys : KeyTable() {
  val id = key("id")
  val kind = key("kind")
  val status = key("status")
  val markdown = key("markdown")

  init {
    skip("detailInTurnItem", "explanation", "nodeId", "reportedByRunId", "runId", "steps", "threadId")
  }
}

internal object CheckpointKeys : KeyTable() {
  val id = key("id")
  val files = key("files")
  val filesTotal = key("filesTotal")

  init {
    skip(
      "appRunOrdinal", "capturedAt", "conversationOnly", "nodeId", "ordinalWithinScope", "parentCheckpointId", "ref", "runId",
      "scopeId", "status", "threadId",
    )
  }
}

internal object CheckpointFileKeys : KeyTable() {
  val path = key("path")
  val kind = key("kind")
  val additions = key("additions")
  val deletions = key("deletions")
}

internal object FileTotalsKeys : KeyTable() {
  val count = key("count")
  val additions = key("additions")
  val deletions = key("deletions")
}

internal object ProviderThreadKeys : KeyTable() {
  val id = key("id")
  val appThreadId = key("appThreadId")
  val status = key("status")
  val firstRunOrdinal = key("firstRunOrdinal")
  val nativeThreadRef = key("nativeThreadRef")
  val providerSessionId = key("providerSessionId")

  init {
    skip(
      "contextUsage", "createdAt", "driver", "forkedFrom", "goal", "handoffIds", "lastRunOrdinal", "nativeConversationHeadRef",
      "nativeMetadata", "ownerNodeId", "pendingBackgroundTasks", "providerInstanceId", "updatedAt",
    )
  }
}

/**
 * Reads typed records off a [JsonReader] in one pass. [ids] is the envelope's id table when the
 * compact-id form is in use: at record level a number under an id key is an index into it.
 */
internal class RecordReader(val reader: JsonReader) {
  val pool = StringPool(1024)
  var ids: Array<String?>? = null

  /** Set by [subagent]: the [Omission] bits of the bodies the record left blank. */
  var omitted: Int = 0

  fun missing(what: String): Nothing = throw WireFault("missing $what")

  fun id(): String {
    if (!reader.isNumber()) return reader.readPooled(pool)
    val table = ids ?: throw WireFault("id index without an id table", OptIn.ThreadCompactIds)
    val index = reader.readLong()
    if (index < 0 || index >= table.size) throw WireFault("id index $index outside the table", OptIn.ThreadCompactIds)
    return table[index.toInt()] ?: throw WireFault("id table entry $index is not a string", OptIn.ThreadCompactIds)
  }

  fun idOrNull(): String? = if (reader.readNull()) null else id()

  fun pooled(): String = reader.readPooled(pool)

  fun pooledOrNull(): String? = if (reader.readNull()) null else reader.readPooled(pool)

  fun idTable(): Array<String?> {
    val entries = ArrayList<String?>()
    reader.beginArray()
    while (reader.nextElement()) {
      if (reader.isString()) entries.add(reader.readString())
      else {
        reader.skipValue()
        entries.add(null)
      }
    }
    return entries.toTypedArray()
  }

  fun strings(): List<String> {
    if (!reader.isArray()) return emptyList<Nothing>().also { reader.skipValue() }
    reader.beginArray()
    var out: ArrayList<String>? = null
    while (reader.nextElement()) {
      if (reader.isString()) (out ?: ArrayList<String>().also { out = it }).add(reader.readString()) else reader.skipValue()
    }
    return out ?: emptyList()
  }

  fun threadMeta(): ThreadMeta {
    val r = reader
    var id: String? = null
    var projectId: String? = null
    var title: String? = null
    var providerInstanceId: String? = null
    var selectionInstanceId: String? = null
    var model: String? = null
    var runtimeMode = "full-access"
    var interactionMode = "default"
    var branch: String? = null
    var worktreePath: String? = null
    var activeProviderThreadId: String? = null
    var lineage: Lineage? = null
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    var archivedAt = Timestamp.None
    var settledAt = Timestamp.None
    var settledOverride: String? = null
    var lastVisitedAt = Timestamp.None
    var deletedAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(ThreadKeys)) {
        JsonReader.END -> break
        ThreadKeys.id -> id = id()
        ThreadKeys.projectId -> projectId = id()
        ThreadKeys.title -> title = r.readString()
        ThreadKeys.providerInstanceId -> providerInstanceId = idOrNull()
        ThreadKeys.modelSelection ->
          if (!r.readNull()) {
            r.beginObject()
            while (true) {
              when (r.nextKey(ModelSelectionKeys)) {
                JsonReader.END -> break
                ModelSelectionKeys.instanceId -> selectionInstanceId = pooledOrNull()
                ModelSelectionKeys.model -> model = pooledOrNull()
                else -> r.skipValue()
              }
            }
          }
        ThreadKeys.runtimeMode -> runtimeMode = pooled()
        ThreadKeys.interactionMode -> interactionMode = pooled()
        ThreadKeys.branch -> branch = r.readStringOrNull()
        ThreadKeys.worktreePath -> worktreePath = r.readStringOrNull()
        ThreadKeys.activeProviderThreadId -> activeProviderThreadId = idOrNull()
        ThreadKeys.lineage -> lineage = if (r.readNull()) null else lineage(null)
        ThreadKeys.createdAt -> createdAt = r.readTimestamp()
        ThreadKeys.updatedAt -> updatedAt = r.readTimestamp()
        ThreadKeys.archivedAt -> archivedAt = r.readTimestamp()
        ThreadKeys.settledAt -> settledAt = r.readTimestamp()
        ThreadKeys.settledOverride -> settledOverride = pooledOrNull()
        ThreadKeys.lastVisitedAt -> lastVisitedAt = r.readTimestamp()
        ThreadKeys.deletedAt -> deletedAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    val threadId = ThreadId(id ?: missing("thread.id"))
    return ThreadMeta(
      id = threadId,
      projectId = ProjectId(projectId ?: missing("thread.projectId")),
      title = title ?: missing("thread.title"),
      providerInstanceId = providerInstanceId ?: selectionInstanceId,
      model = model,
      runtimeMode = runtimeMode,
      interactionMode = interactionMode,
      branch = branch,
      worktreePath = worktreePath,
      activeProviderThreadId = activeProviderThreadId,
      lineage = lineage ?: Lineage(null, null, threadId),
      createdAt = createdAt,
      updatedAt = updatedAt.orElse(createdAt),
      archivedAt = archivedAt,
      settledAt = settledAt,
      settledOverride = settledOverride,
      lastVisitedAt = lastVisitedAt,
      deletedAt = deletedAt,
    )
  }

  /** Reads a lineage whose root falls back to [self], the way the compact shell form omits it. */
  fun lineage(self: ThreadId?, resolve: (JsonReader) -> String? = { it.readStringOrNull() }): Lineage {
    val r = reader
    var parent: String? = null
    var relationship: String? = null
    var root: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(LineageKeys)) {
        JsonReader.END -> break
        LineageKeys.parentThreadId -> parent = resolve(r)
        LineageKeys.relationshipToParent -> relationship = pooledOrNull()
        LineageKeys.rootThreadId -> root = resolve(r)
        else -> r.skipValue()
      }
    }
    return Lineage(parent?.let(::ThreadId), relationship, root?.let(::ThreadId) ?: self ?: missing("lineage.rootThreadId"))
  }

  fun run(): Run {
    val r = reader
    var id: String? = null
    var ordinal = 0L
    var status = RunStatus.Unknown
    var userMessageId: String? = null
    var providerInstanceId: String? = null
    var requestedAt = Timestamp.None
    var startedAt = Timestamp.None
    var completedAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(RunKeys)) {
        JsonReader.END -> break
        RunKeys.id -> id = id()
        RunKeys.ordinal -> ordinal = r.readLong()
        RunKeys.status -> status = WireTokens.runStatus.read(r)
        RunKeys.userMessageId -> userMessageId = idOrNull()
        RunKeys.providerInstanceId -> providerInstanceId = idOrNull()
        RunKeys.requestedAt -> requestedAt = r.readTimestamp()
        RunKeys.startedAt -> startedAt = r.readTimestamp()
        RunKeys.completedAt -> completedAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    return Run(RunId(id ?: missing("run.id")), ordinal, status, userMessageId?.let(::MessageId), providerInstanceId, requestedAt, startedAt, completedAt)
  }

  fun attempt(): Attempt {
    val r = reader
    var id: String? = null
    var runId: String? = null
    var rootNodeId: String? = null
    var superseded = false
    r.beginObject()
    while (true) {
      when (r.nextKey(AttemptKeys)) {
        JsonReader.END -> break
        AttemptKeys.id -> id = id()
        AttemptKeys.runId -> runId = id()
        AttemptKeys.rootNodeId -> rootNodeId = idOrNull()
        AttemptKeys.status -> superseded = WireTokens.superseded.read(r)
        else -> r.skipValue()
      }
    }
    return Attempt(id ?: missing("attempt.id"), RunId(runId ?: missing("attempt.runId")), rootNodeId, superseded)
  }

  fun message(): Message {
    val r = reader
    var id: String? = null
    var runId: String? = null
    var role = MessageRole.Unknown
    var text: String? = null
    var streaming = false
    var attachments: List<Attachment> = emptyList()
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(MessageKeys)) {
        JsonReader.END -> break
        MessageKeys.id -> id = id()
        MessageKeys.runId -> runId = idOrNull()
        MessageKeys.role -> role = WireTokens.role.read(r)
        MessageKeys.text -> text = r.readString()
        MessageKeys.streaming -> streaming = r.readBoolean()
        MessageKeys.attachments -> attachments = attachments()
        MessageKeys.createdAt -> createdAt = r.readTimestamp()
        MessageKeys.updatedAt -> updatedAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    return Message(
      id = MessageId(id ?: missing("message.id")),
      runId = runId?.let(::RunId),
      role = role,
      text = TextChunks.of(text ?: missing("message.text")),
      complete = !streaming,
      attachments = attachments,
      createdAt = createdAt,
      updatedAt = updatedAt,
    )
  }

  fun attachments(): List<Attachment> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    var out: ArrayList<Attachment>? = null
    while (r.nextElement()) {
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      var id = ""
      var name = ""
      var mimeType = ""
      var image = false
      r.beginObject()
      while (true) {
        when (r.nextKey(AttachmentKeys)) {
          JsonReader.END -> break
          AttachmentKeys.id -> id = r.readStringOrNull().orEmpty()
          AttachmentKeys.name -> name = r.readStringOrNull().orEmpty()
          AttachmentKeys.mimeType -> mimeType = pooledOrNull().orEmpty()
          AttachmentKeys.type -> image = pooledOrNull() == "image"
          else -> r.skipValue()
        }
      }
      (out ?: ArrayList<Attachment>().also { out = it }).add(Attachment(id, name, mimeType, image))
    }
    return out ?: emptyList()
  }

  fun request(): RuntimeRequest {
    val r = reader
    var id: String? = null
    var kind: String? = null
    var status = RequestStatus.Unknown
    var capability = ResponseCapability.Unknown
    var providerTurnId: String? = null
    var createdAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(RequestKeys)) {
        JsonReader.END -> break
        RequestKeys.id -> id = id()
        RequestKeys.kind -> kind = pooled()
        RequestKeys.status -> status = WireTokens.requestStatus.read(r)
        RequestKeys.responseCapability ->
          if (!r.readNull()) {
            r.beginObject()
            while (true) {
              when (r.nextKey(CapabilityKeys)) {
                JsonReader.END -> break
                CapabilityKeys.type -> capability = WireTokens.capability.read(r)
                else -> r.skipValue()
              }
            }
          }
        RequestKeys.providerTurnId -> providerTurnId = idOrNull()
        RequestKeys.createdAt -> createdAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    return RuntimeRequest(RuntimeRequestId(id ?: missing("request.id")), kind ?: missing("request.kind"), status, capability, providerTurnId, createdAt)
  }

  fun subagent(): Subagent {
    val r = reader
    var id: String? = null
    var title: String? = null
    var status = ""
    var childThreadId: String? = null
    var prompt = ""
    var promptOmitted = false
    var result: String? = null
    var resultOmitted = false
    r.beginObject()
    while (true) {
      when (r.nextKey(SubagentKeys)) {
        JsonReader.END -> break
        SubagentKeys.id -> id = id()
        SubagentKeys.title -> title = r.readStringOrNull()
        SubagentKeys.status -> status = pooled()
        SubagentKeys.childThreadId -> childThreadId = idOrNull()
        SubagentKeys.prompt -> prompt = r.readStringOrNull().orEmpty()
        SubagentKeys.promptOmitted -> promptOmitted = r.readBoolean()
        SubagentKeys.result -> result = r.readStringOrNull()
        SubagentKeys.resultOmitted -> resultOmitted = r.readBoolean()
        else -> r.skipValue()
      }
    }
    omitted = (if (promptOmitted && prompt.isEmpty()) Omission.PROMPT else 0) or (if (resultOmitted && result == null) Omission.RESULT else 0)
    return Subagent(
      id = id ?: missing("subagent.id"),
      title = title,
      status = status,
      childThreadId = childThreadId?.let(::ThreadId),
      prompt = prompt,
      promptDetail = if (promptOmitted) Detail.ClippedIdle else Detail.Full,
      result = result,
      resultDetail = if (resultOmitted) Detail.ClippedIdle else Detail.Full,
    )
  }

  fun plan(): Plan {
    val r = reader
    var id: String? = null
    var kind = ""
    var status = ""
    var markdown = ""
    r.beginObject()
    while (true) {
      when (r.nextKey(PlanKeys)) {
        JsonReader.END -> break
        PlanKeys.id -> id = id()
        PlanKeys.kind -> kind = pooled()
        PlanKeys.status -> status = pooled()
        PlanKeys.markdown -> markdown = r.readStringOrNull().orEmpty()
        else -> r.skipValue()
      }
    }
    return Plan(id ?: missing("plan.id"), kind, status, TextChunks.of(markdown))
  }

  fun checkpoint(): Checkpoint {
    val r = reader
    var id: String? = null
    var files: List<CheckpointFile> = emptyList()
    var total: FileTotals? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(CheckpointKeys)) {
        JsonReader.END -> break
        CheckpointKeys.id -> id = id()
        CheckpointKeys.files -> files = checkpointFiles()
        CheckpointKeys.filesTotal -> total = fileTotals()
        else -> r.skipValue()
      }
    }
    return Checkpoint(id ?: missing("checkpoint.id"), files, total)
  }

  fun checkpointFiles(): List<CheckpointFile> {
    val r = reader
    if (!r.isArray()) return emptyList<Nothing>().also { r.skipValue() }
    r.beginArray()
    var out: ArrayList<CheckpointFile>? = null
    while (r.nextElement()) {
      var path = ""
      var kind = ""
      var additions = 0
      var deletions = 0
      r.beginObject()
      while (true) {
        when (r.nextKey(CheckpointFileKeys)) {
          JsonReader.END -> break
          CheckpointFileKeys.path -> path = r.readString()
          CheckpointFileKeys.kind -> kind = pooled()
          CheckpointFileKeys.additions -> additions = r.readInt()
          CheckpointFileKeys.deletions -> deletions = r.readInt()
          else -> r.skipValue()
        }
      }
      (out ?: ArrayList<CheckpointFile>().also { out = it }).add(CheckpointFile(path, kind, additions, deletions))
    }
    return out ?: emptyList()
  }

  fun fileTotals(): FileTotals? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var count = 0
    var additions = 0
    var deletions = 0
    r.beginObject()
    while (true) {
      when (r.nextKey(FileTotalsKeys)) {
        JsonReader.END -> break
        FileTotalsKeys.count -> count = r.readInt()
        FileTotalsKeys.additions -> additions = r.readInt()
        FileTotalsKeys.deletions -> deletions = r.readInt()
        else -> r.skipValue()
      }
    }
    return FileTotals(count, additions, deletions)
  }
}
