package dev.deepu.fast.core.domain

import dev.deepu.fast.core.EnvironmentId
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

class ItemHeader private constructor(
  private val flags: Int,
  private val startedAtMs: Long,
  private val updatedDelta: Int,
  private val rawId: String,
  private val rawRunId: String?,
  private val extras: Extras?,
) {
  private class Extras(
    val nodeId: String?,
    val providerTurnId: String?,
    val parentItemId: String?,
    val title: String?,
    val deferred: DeferredWork?,
    val ordinal: Long,
    val updatedAtMs: Long,
    val completedAtMs: Long,
  )

  constructor(
    id: ItemId,
    runId: RunId?,
    nodeId: String?,
    providerTurnId: String?,
    parentItemId: ItemId?,
    ordinal: Long,
    status: ItemStatus,
    title: String?,
    startedAt: Timestamp,
    updatedAt: Timestamp,
    completedAt: Timestamp,
    declined: Boolean,
    deferred: DeferredWork?,
  ) : this(
    flags = packFlags(status, declined, ordinal, startedAt, updatedAt, completedAt),
    startedAtMs = startedAt.epochMs,
    updatedDelta = packUpdatedDelta(startedAt, updatedAt),
    rawId = id.value,
    rawRunId = runId?.value,
    extras =
      if (
        nodeId != null ||
          providerTurnId != null ||
          parentItemId != null ||
          title != null ||
          deferred != null ||
          ordinal !in 0L..MAX_INLINE_ORDINAL ||
          updatedMode(startedAt, updatedAt) == MODE_EXTRAS ||
          completedMode(startedAt, updatedAt, completedAt) == MODE_EXTRAS
      ) {
        Extras(nodeId, providerTurnId, parentItemId?.value, title, deferred, ordinal, updatedAt.epochMs, completedAt.epochMs)
      } else {
        null
      },
  )

  val id: ItemId
    get() = ItemId(rawId)

  val runId: RunId?
    get() = rawRunId?.let(::RunId)

  val nodeId: String?
    get() = extras?.nodeId

  val providerTurnId: String?
    get() = extras?.providerTurnId

  val parentItemId: ItemId?
    get() = extras?.parentItemId?.let(::ItemId)

  val ordinal: Long
    get() {
      val packed = (flags ushr ORDINAL_SHIFT) and ORDINAL_MASK
      return if (packed == ORDINAL_EXTRAS) extras!!.ordinal else packed.toLong()
    }

  val status: ItemStatus
    get() = STATUSES[flags and STATUS_MASK]

  val title: String?
    get() = extras?.title

  val startedAt: Timestamp
    get() = Timestamp(startedAtMs)

  val updatedAt: Timestamp
    get() =
      when ((flags ushr UPDATED_SHIFT) and MODE_MASK) {
        MODE_SAME_STARTED -> Timestamp(startedAtMs)
        MODE_DELTA -> Timestamp(startedAtMs + updatedDelta.toLong())
        MODE_ABSENT_OR_MALFORMED -> Timestamp(if (updatedDelta == 0) Timestamp.ABSENT else Timestamp.MALFORMED)
        else -> Timestamp(extras!!.updatedAtMs)
      }

  val completedAt: Timestamp
    get() =
      when ((flags ushr COMPLETED_SHIFT) and MODE_MASK) {
        MODE_SAME_STARTED -> Timestamp(startedAtMs)
        MODE_SAME_UPDATED -> updatedAt
        MODE_ABSENT -> Timestamp.None
        else -> Timestamp(extras!!.completedAtMs)
      }

  val declined: Boolean
    get() = (flags and DECLINED_BIT) != 0

  val deferred: DeferredWork?
    get() = extras?.deferred

  fun copy(
    id: ItemId = this.id,
    runId: RunId? = this.runId,
    nodeId: String? = this.nodeId,
    providerTurnId: String? = this.providerTurnId,
    parentItemId: ItemId? = this.parentItemId,
    ordinal: Long = this.ordinal,
    status: ItemStatus = this.status,
    title: String? = this.title,
    startedAt: Timestamp = this.startedAt,
    updatedAt: Timestamp = this.updatedAt,
    completedAt: Timestamp = this.completedAt,
    declined: Boolean = this.declined,
    deferred: DeferredWork? = this.deferred,
  ): ItemHeader = ItemHeader(id, runId, nodeId, providerTurnId, parentItemId, ordinal, status, title, startedAt, updatedAt, completedAt, declined, deferred)

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ItemHeader) return false
    return rawId == other.rawId &&
      rawRunId == other.rawRunId &&
      ordinal == other.ordinal &&
      status == other.status &&
      startedAtMs == other.startedAtMs &&
      updatedAt == other.updatedAt &&
      completedAt == other.completedAt &&
      declined == other.declined &&
      nodeId == other.nodeId &&
      providerTurnId == other.providerTurnId &&
      parentItemId == other.parentItemId &&
      title == other.title &&
      deferred == other.deferred
  }

  override fun hashCode(): Int {
    var result = rawId.hashCode()
    result = 31 * result + (rawRunId?.hashCode() ?: 0)
    result = 31 * result + (nodeId?.hashCode() ?: 0)
    result = 31 * result + (providerTurnId?.hashCode() ?: 0)
    result = 31 * result + (parentItemId?.hashCode() ?: 0)
    result = 31 * result + ordinal.hashCode()
    result = 31 * result + status.hashCode()
    result = 31 * result + (title?.hashCode() ?: 0)
    result = 31 * result + startedAtMs.hashCode()
    result = 31 * result + updatedAt.hashCode()
    result = 31 * result + completedAt.hashCode()
    result = 31 * result + declined.hashCode()
    result = 31 * result + (deferred?.hashCode() ?: 0)
    return result
  }

  override fun toString(): String =
    "ItemHeader(id=$id, runId=$runId, nodeId=$nodeId, providerTurnId=$providerTurnId, parentItemId=$parentItemId, ordinal=$ordinal, status=$status, title=$title, startedAt=$startedAt, updatedAt=$updatedAt, completedAt=$completedAt, declined=$declined, deferred=$deferred)"

  private companion object {
    val STATUSES = ItemStatus.entries
    const val STATUS_MASK = 0xF
    const val DECLINED_BIT = 1 shl 4
    const val UPDATED_SHIFT = 5
    const val COMPLETED_SHIFT = 7
    const val MODE_MASK = 0x3
    const val ORDINAL_SHIFT = 9
    const val ORDINAL_MASK = 0x3FFFFF
    const val ORDINAL_EXTRAS = ORDINAL_MASK
    const val MAX_INLINE_ORDINAL = (ORDINAL_EXTRAS - 1).toLong()

    const val MODE_SAME_STARTED = 0
    const val MODE_DELTA = 1
    const val MODE_SAME_UPDATED = 1
    const val MODE_ABSENT_OR_MALFORMED = 2
    const val MODE_ABSENT = 2
    const val MODE_EXTRAS = 3

    fun updatedMode(startedAt: Timestamp, updatedAt: Timestamp): Int {
      if (updatedAt == startedAt) return MODE_SAME_STARTED
      if (!updatedAt.isPresent) return MODE_ABSENT_OR_MALFORMED
      if (startedAt.isPresent) {
        val diff = updatedAt.epochMs - startedAt.epochMs
        if (diff in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && startedAt.epochMs + diff == updatedAt.epochMs) return MODE_DELTA
      }
      return MODE_EXTRAS
    }

    fun packUpdatedDelta(startedAt: Timestamp, updatedAt: Timestamp): Int =
      when (updatedMode(startedAt, updatedAt)) {
        MODE_DELTA -> (updatedAt.epochMs - startedAt.epochMs).toInt()
        MODE_ABSENT_OR_MALFORMED -> if (updatedAt.epochMs == Timestamp.ABSENT) 0 else 1
        else -> 0
      }

    fun completedMode(startedAt: Timestamp, updatedAt: Timestamp, completedAt: Timestamp): Int =
      when {
        completedAt == startedAt -> MODE_SAME_STARTED
        completedAt == updatedAt -> MODE_SAME_UPDATED
        completedAt == Timestamp.None -> MODE_ABSENT
        else -> MODE_EXTRAS
      }

    fun packFlags(
      status: ItemStatus,
      declined: Boolean,
      ordinal: Long,
      startedAt: Timestamp,
      updatedAt: Timestamp,
      completedAt: Timestamp,
    ): Int {
      val ord = if (ordinal in 0L..MAX_INLINE_ORDINAL) ordinal.toInt() else ORDINAL_EXTRAS
      return (status.ordinal and STATUS_MASK) or
        (if (declined) DECLINED_BIT else 0) or
        (updatedMode(startedAt, updatedAt) shl UPDATED_SHIFT) or
        (completedMode(startedAt, updatedAt, completedAt) shl COMPLETED_SHIFT) or
        (ord shl ORDINAL_SHIFT)
    }
  }
}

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

/** [projectScope]: choosing it remembers the approval for the whole project, a change to the host's settings. */
data class ApprovalOption(val decision: String, val label: String?, val warning: String?, val projectScope: Boolean)

/** The repository push hooks an approval would run: hook files, and hooks Git's configuration defines. */
data class PushHooks(val branch: String, val files: List<String>, val commands: List<PushHookCommand>)

data class PushHookCommand(val name: String, val command: String)

/**
 * Who besides the user wrote a user message: the agent of [thread] on this host, the agent of a thread on a
 * [linked] host, the scheduled task [scheduledTaskId], or a [guest] whose own words the host keeps apart.
 */
data class MessageSender(val thread: ThreadId?, val linked: LinkedSender?, val scheduledTaskId: String?, val guest: GuestAuthor?) {
  companion object {
    fun of(thread: String?, linked: LinkedSender?, scheduledTaskId: String?, guest: GuestAuthor?): MessageSender? =
      if (thread == null && linked == null && scheduledTaskId == null && guest == null) null else MessageSender(thread?.let(::ThreadId), linked, scheduledTaskId, guest)
  }
}

data class LinkedSender(val environmentId: EnvironmentId, val threadId: ThreadId, val title: String)

data class GuestAuthor(val name: String, val text: String)

/** Why an approval reached a thread that runs with full access. */
enum class FullAccessOverride { AskRule, ProviderCheck }

/** What a change did to its one file, when the host says so. A move or delete has none. */
enum class FileAction {
  Create,
  Edit,
}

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

  class UserMessage private constructor(
    private val packed: Int,
    override val header: ItemHeader,
    private val rawMessageId: String,
    val text: String,
    private val extras: Extras?,
  ) : TurnItem {
    private class Extras(val attachments: List<Attachment>, val createdBy: String, val creationSource: String, val modelSwitchTo: String?, val sender: MessageSender?)

    constructor(
      header: ItemHeader,
      messageId: MessageId,
      text: String,
      attachments: List<Attachment>,
      inputIntent: InputIntent,
      createdBy: String,
      creationSource: String,
      freshContext: Boolean,
      modelSwitchTo: String?,
      sender: MessageSender? = null,
    ) : this(
      packed = packFlags(inputIntent, freshContext, createdBy, creationSource),
      header = header,
      rawMessageId = messageId.value,
      text = text,
      extras =
        if (
          attachments.isNotEmpty() ||
            modelSwitchTo != null ||
            sender != null ||
            createdByCode(createdBy) == CODE_OTHER ||
            creationSourceCode(creationSource) == CODE_OTHER
        ) {
          Extras(attachments, createdBy, creationSource, modelSwitchTo, sender)
        } else {
          null
        },
    )

    val messageId: MessageId
      get() = MessageId(rawMessageId)

    val attachments: List<Attachment>
      get() = extras?.attachments ?: emptyList()

    val inputIntent: InputIntent
      get() = INTENTS[packed and INTENT_MASK]

    val createdBy: String
      get() =
        when ((packed ushr CREATED_BY_SHIFT) and CODE_MASK) {
          1 -> "user"
          2 -> "agent"
          3 -> ""
          else -> extras!!.createdBy
        }

    val creationSource: String
      get() =
        when ((packed ushr SOURCE_SHIFT) and SOURCE_MASK) {
          1 -> "mobile"
          2 -> "desktop"
          3 -> "web"
          4 -> "provider"
          5 -> "app"
          6 -> ""
          else -> extras!!.creationSource
        }

    val freshContext: Boolean
      get() = (packed and FRESH_BIT) != 0

    val modelSwitchTo: String?
      get() = extras?.modelSwitchTo

    val sender: MessageSender?
      get() = extras?.sender

    val isQueuedTurn: Boolean
      get() = inputIntent == InputIntent.QueuedTurn

    fun copy(
      header: ItemHeader = this.header,
      messageId: MessageId = this.messageId,
      text: String = this.text,
      attachments: List<Attachment> = this.attachments,
      inputIntent: InputIntent = this.inputIntent,
      createdBy: String = this.createdBy,
      creationSource: String = this.creationSource,
      freshContext: Boolean = this.freshContext,
      modelSwitchTo: String? = this.modelSwitchTo,
      sender: MessageSender? = this.sender,
    ): UserMessage = UserMessage(header, messageId, text, attachments, inputIntent, createdBy, creationSource, freshContext, modelSwitchTo, sender)

    override fun withHeader(header: ItemHeader) = UserMessage(packed, header, rawMessageId, text, extras)

    override fun equals(other: Any?): Boolean =
      this === other ||
        (other is UserMessage &&
          header == other.header &&
          rawMessageId == other.rawMessageId &&
          text == other.text &&
          inputIntent == other.inputIntent &&
          freshContext == other.freshContext &&
          createdBy == other.createdBy &&
          creationSource == other.creationSource &&
          modelSwitchTo == other.modelSwitchTo &&
          sender == other.sender &&
          attachments == other.attachments)

    override fun hashCode(): Int {
      var result = header.hashCode()
      result = 31 * result + rawMessageId.hashCode()
      result = 31 * result + text.hashCode()
      result = 31 * result + attachments.hashCode()
      result = 31 * result + inputIntent.hashCode()
      result = 31 * result + createdBy.hashCode()
      result = 31 * result + creationSource.hashCode()
      result = 31 * result + freshContext.hashCode()
      result = 31 * result + (modelSwitchTo?.hashCode() ?: 0)
      result = 31 * result + (sender?.hashCode() ?: 0)
      return result
    }

    override fun toString(): String =
      "UserMessage(header=$header, messageId=$messageId, text=$text, attachments=$attachments, inputIntent=$inputIntent, createdBy=$createdBy, creationSource=$creationSource, freshContext=$freshContext, modelSwitchTo=$modelSwitchTo, sender=$sender)"

    private companion object {
      val INTENTS = InputIntent.entries
      const val INTENT_MASK = 0x7
      const val FRESH_BIT = 1 shl 3
      const val CREATED_BY_SHIFT = 4
      const val CODE_MASK = 0x3
      const val SOURCE_SHIFT = 6
      const val SOURCE_MASK = 0x7
      const val CODE_OTHER = 0

      fun createdByCode(value: String): Int =
        when (value) {
          "user" -> 1
          "agent" -> 2
          "" -> 3
          else -> CODE_OTHER
        }

      fun creationSourceCode(value: String): Int =
        when (value) {
          "mobile" -> 1
          "desktop" -> 2
          "web" -> 3
          "provider" -> 4
          "app" -> 5
          "" -> 6
          else -> CODE_OTHER
        }

      fun packFlags(intent: InputIntent, freshContext: Boolean, createdBy: String, creationSource: String): Int =
        (intent.ordinal and INTENT_MASK) or
          (if (freshContext) FRESH_BIT else 0) or
          (createdByCode(createdBy) shl CREATED_BY_SHIFT) or
          (creationSourceCode(creationSource) shl SOURCE_SHIFT)
    }
  }

  class AssistantMessage private constructor(
    override val header: ItemHeader,
    private val rawMessageId: String,
    val text: TextChunks,
    private val packed: Int,
  ) : TurnItem {
    constructor(
      header: ItemHeader,
      messageId: MessageId,
      text: TextChunks,
      streaming: Boolean,
      phase: AssistantPhase?,
      asyncDelivery: Boolean,
      attachmentCount: Int,
    ) : this(
      header = header,
      rawMessageId = messageId.value,
      text = text,
      packed =
        (if (streaming) 1 else 0) or
          (if (asyncDelivery) 2 else 0) or
          ((if (phase == null) 0 else phase.ordinal + 1) shl 2) or
          (attachmentCount shl 5),
    )

    val messageId: MessageId
      get() = MessageId(rawMessageId)

    val streaming: Boolean
      get() = (packed and 1) != 0

    val phase: AssistantPhase?
      get() {
        val code = (packed ushr 2) and 0x7
        return if (code == 0) null else PHASES[code - 1]
      }

    val asyncDelivery: Boolean
      get() = (packed and 2) != 0

    val attachmentCount: Int
      get() = packed ushr 5

    fun copy(
      header: ItemHeader = this.header,
      messageId: MessageId = this.messageId,
      text: TextChunks = this.text,
      streaming: Boolean = this.streaming,
      phase: AssistantPhase? = this.phase,
      asyncDelivery: Boolean = this.asyncDelivery,
      attachmentCount: Int = this.attachmentCount,
    ): AssistantMessage = AssistantMessage(header, messageId, text, streaming, phase, asyncDelivery, attachmentCount)

    override fun withHeader(header: ItemHeader) = AssistantMessage(header, rawMessageId, text, packed)

    override fun equals(other: Any?): Boolean =
      this === other || (other is AssistantMessage && header == other.header && rawMessageId == other.rawMessageId && packed == other.packed && text == other.text)

    override fun hashCode(): Int {
      var result = header.hashCode()
      result = 31 * result + rawMessageId.hashCode()
      result = 31 * result + text.hashCode()
      result = 31 * result + packed
      return result
    }

    override fun toString(): String =
      "AssistantMessage(header=$header, messageId=$messageId, text=$text, streaming=$streaming, phase=$phase, asyncDelivery=$asyncDelivery, attachmentCount=$attachmentCount)"

    private companion object {
      val PHASES = AssistantPhase.entries
    }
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
    val action: FileAction?,
    val detail: Detail,
  ) : TurnItem {
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  data class CommandExecution(
    override val header: ItemHeader,
    val input: String,
    val description: String?,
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
    val pushHooks: PushHooks? = null,
    val fullAccessOverride: FullAccessOverride? = null,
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
    override fun withHeader(header: ItemHeader) = copy(header = header)
  }

  /** [unresponsiveAt] is when the host gave up waiting for the provider to confirm the stop, or [Timestamp.None]. */
  data class RunInterruptRequest(override val header: ItemHeader, val message: String, val unresponsiveAt: Timestamp = Timestamp.None) : TurnItem {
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
