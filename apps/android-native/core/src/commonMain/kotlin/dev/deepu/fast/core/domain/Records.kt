package dev.deepu.fast.core.domain

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId

enum class RunStatus {
  Idle,
  Preparing,
  Queued,
  Starting,
  Running,
  Waiting,
  Completed,
  Interrupted,
  Failed,
  Cancelled,
  RolledBack,
  Unknown;

  val isExecuting: Boolean
    get() = this == Preparing || this == Starting || this == Running || this == Waiting

  val isActive: Boolean
    get() = isExecuting || this == Queued

  val isTerminal: Boolean
    get() = this == Completed || this == Interrupted || this == Failed || this == Cancelled || this == RolledBack
}

data class Run(
  val id: RunId,
  val ordinal: Long,
  val status: RunStatus,
  val userMessageId: MessageId?,
  val providerInstanceId: String?,
  val requestedAt: Timestamp,
  val startedAt: Timestamp,
  val completedAt: Timestamp,
) {
  val isHeld: Boolean
    get() = status == RunStatus.Queued || (status == RunStatus.Cancelled && !startedAt.isPresent)
}

data class Attempt(val id: String, val runId: RunId, val rootNodeId: String?, val superseded: Boolean)

enum class MessageRole {
  User,
  Assistant,
  System,
  Unknown,
}

data class Attachment(val id: String, val name: String, val mimeType: String, val isImage: Boolean)

data class Message(
  val id: MessageId,
  val runId: RunId?,
  val role: MessageRole,
  val text: TextChunks,
  val complete: Boolean,
  val attachments: List<Attachment>,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
)

enum class RequestStatus {
  Pending,
  Resolved,
  Expired,
  Cancelled,
  Unknown,
}

enum class ResponseCapability {
  Live,
  Message,
  NotResumable,
  Unknown,
}

data class RuntimeRequest(
  val id: RuntimeRequestId,
  val kind: String,
  val status: RequestStatus,
  val capability: ResponseCapability,
  val providerTurnId: String?,
  val createdAt: Timestamp,
)

data class Subagent(
  val id: String,
  val title: String?,
  val status: String,
  val childThreadId: ThreadId?,
  val prompt: String,
  val promptDetail: Detail,
  val result: String?,
  val resultDetail: Detail,
)

data class Plan(val id: String, val kind: String, val status: String, val markdown: TextChunks) {
  val acceptsDeltas: Boolean
    get() = kind == "proposed_plan" && (status == "draft" || status == "active")
}

data class CheckpointFile(val path: String, val kind: String, val additions: Int, val deletions: Int)

data class FileTotals(val count: Int, val additions: Int, val deletions: Int)

data class Checkpoint(val id: String, val files: List<CheckpointFile>, val total: FileTotals?)

data class Lineage(val parent: ThreadId?, val relationship: String?, val root: ThreadId)

/** The thread record as detail streams carry it. */
data class ThreadMeta(
  val id: ThreadId,
  val projectId: ProjectId,
  val title: String,
  val providerInstanceId: String?,
  val model: String?,
  val runtimeMode: String,
  val interactionMode: String,
  val branch: String?,
  val worktreePath: String?,
  val activeProviderThreadId: String?,
  val lineage: Lineage,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val archivedAt: Timestamp,
  val settledAt: Timestamp,
  val settledOverride: String?,
  val lastVisitedAt: Timestamp,
  val deletedAt: Timestamp,
)
