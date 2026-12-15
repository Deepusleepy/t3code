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
  val userMessageId: MessageId,
  val providerInstanceId: String,
  val requestedAt: Timestamp,
  val startedAt: Timestamp,
  val completedAt: Timestamp,
) {
  val isHeld: Boolean
    get() = status == RunStatus.Queued || (status == RunStatus.Cancelled && !startedAt.isPresent)
}

enum class AttemptStatus {
  Pending,
  Running,
  Completed,
  Failed,
  Interrupted,
  Cancelled,
  Superseded,
  Unknown,
}

data class Attempt(val id: String, val runId: RunId, val rootNodeId: String?, val status: AttemptStatus)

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

/** How a pending request can still be answered. Only a live provider session can take a decline with feedback. */
sealed interface ResponseCapability {
  data class Live(val supportsFeedback: Boolean) : ResponseCapability

  data object Message : ResponseCapability

  data object NotResumable : ResponseCapability

  data object Unknown : ResponseCapability
}

enum class RequestKind {
  Command,
  FileChange,
  FileRead,
  Permission,
  McpElicitation,
  UserInput,
  DynamicToolCall,
  AuthRefresh,
  Unknown,
}

data class RuntimeRequest(
  val id: RuntimeRequestId,
  val kind: RequestKind,
  val status: RequestStatus,
  val capability: ResponseCapability,
  val providerTurnId: String?,
  val createdAt: Timestamp,
)

data class Subagent(
  val id: String,
  val title: String?,
  val status: ItemStatus,
  val childThreadId: ThreadId?,
  val prompt: String,
  val promptDetail: Detail,
  val result: String?,
  val resultDetail: Detail,
)

enum class PlanKind {
  ProposedPlan,
  TodoList,
  Unknown,
}

enum class PlanStatus {
  Draft,
  Active,
  Completed,
  Superseded,
  Unknown,
}

data class Plan(val id: String, val kind: PlanKind, val status: PlanStatus, val markdown: TextChunks) {
  val acceptsDeltas: Boolean
    get() = kind == PlanKind.ProposedPlan && (status == PlanStatus.Draft || status == PlanStatus.Active)
}

data class CheckpointFile(val path: String, val kind: String, val additions: Int, val deletions: Int)

data class FileTotals(val count: Int, val additions: Int, val deletions: Int)

data class Checkpoint(val id: String, val files: List<CheckpointFile>, val total: FileTotals?)

data class Lineage(val parent: ThreadId?, val relationship: String?, val root: ThreadId)

/** The permission mode. [Unknown] is a mode this build cannot name, so no surface may treat it as full access. */
enum class RuntimeMode {
  ApprovalRequired,
  AutoAcceptEdits,
  Auto,
  FullAccess,
  Unknown,
}

enum class InteractionMode {
  Default,
  Plan,
  Unknown,
}

enum class SettledOverride {
  Active,
  Settled,
  Unknown,
}

/** The thread record as detail streams carry it. */
data class ThreadMeta(
  val id: ThreadId,
  val projectId: ProjectId,
  val title: String,
  val providerInstanceId: String,
  val model: String,
  val runtimeMode: RuntimeMode,
  val interactionMode: InteractionMode,
  val branch: String?,
  val worktreePath: String?,
  val activeProviderThreadId: String?,
  val lineage: Lineage,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val archivedAt: Timestamp,
  val settledAt: Timestamp,
  val settledOverride: SettledOverride?,
  val lastVisitedAt: Timestamp,
  val deletedAt: Timestamp,
)
