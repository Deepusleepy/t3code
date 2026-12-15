package dev.deepu.fast.core.domain

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId

enum class ItemStatus {
  Idle,
  Pending,
  Running,
  Waiting,
  Completed,
  Failed,
  Cancelled,
  Interrupted,
  Unknown;

  val isActive: Boolean
    get() = this == Pending || this == Running || this == Waiting
}

/**
 * Collapsed work the server left out behind its anchor item. A work page without the expected
 * acknowledgement reloads without deferral, and a repeated cursor is rejected.
 */
data class DeferredWork(val cursor: String, val itemCount: Int, val lastOrdinal: Long, val deferredTurn: Boolean, val load: LoadState)

data class ItemHeader(
  val id: ItemId,
  val runId: RunId?,
  val nodeId: String?,
  val providerTurnId: String?,
  val parentItemId: ItemId?,
  val ordinal: Long,
  val status: ItemStatus,
  val title: String?,
  val startedAt: Timestamp,
  val updatedAt: Timestamp,
  val completedAt: Timestamp,
  val declined: Boolean,
  val deferred: DeferredWork?,
)

data class Question(
  val id: String,
  val header: String?,
  val question: String,
  val options: List<QuestionOption>,
  val multiSelect: Boolean,
  val minSelections: Int,
  val required: Boolean?,
  val allowCustomAnswer: Boolean,
  val initialAnswer: String?,
)

data class QuestionOption(val label: String, val description: String?, val value: String?)

data class ApprovalOption(val decision: String, val label: String?, val warning: String?)

enum class TodoStepStatus {
  Pending,
  Running,
  Completed,
  Unknown,
}

data class TodoStep(val text: String, val status: TodoStepStatus)

enum class InputIntent {
  TurnStart,
  Steer,
  QueuedTurn,
  PromotedQueuedToSteer,
  Unknown,
}

enum class AssistantPhase {
  Commentary,
  PartialAnswer,
  FinalAnswer,
  Unknown,
}

enum class NoticeLevel {
  Info,
  Warning,
  Error,
  Unknown,
}

sealed interface TurnItem {
  val header: ItemHeader

  fun withHeader(header: ItemHeader): TurnItem

  data class Notification(
    override val header: ItemHeader,
    val sourceKind: String?,
    val outcome: String,
    val summary: String,
    val detail: String?,
    val detailTruncated: Boolean,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class UserMessage(
    override val header: ItemHeader,
    val messageId: MessageId,
    val text: String,
    val attachments: List<Attachment>,
    val inputIntent: InputIntent,
    val createdBy: String,
    val creationSource: String,
    val freshContext: Boolean,
    val modelSwitchTo: String?,
  ) : TurnItem {
    val isQueuedTurn: Boolean
      get() = inputIntent == InputIntent.QueuedTurn

    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class AssistantMessage(
    override val header: ItemHeader,
    val messageId: MessageId,
    val text: TextChunks,
    val streaming: Boolean,
    val phase: AssistantPhase?,
    val asyncDelivery: Boolean,
    val attachmentCount: Int,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Reasoning(override val header: ItemHeader, val text: TextChunks, val streaming: Boolean, val detail: Detail) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class ProposedPlan(override val header: ItemHeader, val planId: String, val markdown: TextChunks, val streaming: Boolean) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class TodoList(override val header: ItemHeader, val planId: String, val steps: List<TodoStep>) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class UserInputRequest(
    override val header: ItemHeader,
    val requestId: RuntimeRequestId,
    val questions: List<Question>,
    val messageResponseMode: Boolean,
    val answer: RawJson?,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  /** The server never sends diff bodies on streams, so [detail] is clipped until a fill replaces it. */
  data class FileChange(
    override val header: ItemHeader,
    val fileName: String,
    val additions: Int?,
    val deletions: Int?,
    val paths: List<String>,
    val detail: Detail,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class CommandExecution(
    override val header: ItemHeader,
    val input: String,
    val exitCode: Int?,
    val outputIndicatesFailure: Boolean,
    val detail: Detail,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class FileSearch(override val header: ItemHeader, val pattern: String?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class WebSearch(override val header: ItemHeader, val patterns: List<String>) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class ApprovalRequest(
    override val header: ItemHeader,
    val requestId: RuntimeRequestId,
    val requestKind: RequestKind,
    val prompt: String?,
    val reason: String?,
    val appName: String?,
    val options: List<ApprovalOption>?,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Checkpoint(
    override val header: ItemHeader,
    val checkpointId: String,
    val files: List<CheckpointFile>,
    val total: FileTotals?,
    val detail: Detail,
  ) : TurnItem {
    val fileCount: Int
      get() = total?.count ?: files.size

    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class RunInterruptRequest(override val header: ItemHeader, val message: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class RunInterruptResult(override val header: ItemHeader, val message: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class SystemNotice(override val header: ItemHeader, val message: String, val level: NoticeLevel?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Error(override val header: ItemHeader, val failureClass: String, val message: String, val code: String?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Compaction(override val header: ItemHeader, val beforeTokens: Long?, val afterTokens: Long?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Handoff(override val header: ItemHeader, val summary: String?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Fork(override val header: ItemHeader, val targetThreadId: ThreadId) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class ThreadCreated(override val header: ItemHeader, val targetThreadId: ThreadId) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class SecretRequest(override val header: ItemHeader, val label: String, val reason: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class LinkRequest(override val header: ItemHeader, val reason: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class FeedbackRequest(override val header: ItemHeader, val subject: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class HandoffRequest(override val header: ItemHeader, val label: String?) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class Subagent(
    override val header: ItemHeader,
    val subagentId: String,
    val origin: String,
    val providerInstanceId: String,
    val childThreadId: ThreadId?,
    val prompt: String,
    val promptDetail: Detail,
    val progress: String?,
    val result: String?,
    val resultDetail: Detail,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class DynamicTool(
    override val header: ItemHeader,
    val toolName: String?,
    val input: RawJson?,
    val detail: Detail,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  /** A variant this build does not know. It keeps its place in the timeline as an unsupported row. */
  data class Unknown(override val header: ItemHeader, val type: String) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }
}
