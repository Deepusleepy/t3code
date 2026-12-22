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

class Run private constructor(
  private val flags: Int,
  private val requestedAtMs: Long,
  private val startedDelta: Int,
  private val completedDelta: Int,
  private val rawId: String,
  private val rawUserMessageId: String,
  val providerInstanceId: String,
  private val extras: Extras?,
) {
  private class Extras(val ordinal: Long, val startedAtMs: Long, val completedAtMs: Long, val queuePosition: Int, val queueHeld: Boolean, val queuedModel: String?)

  constructor(
    id: RunId,
    ordinal: Long,
    status: RunStatus,
    userMessageId: MessageId,
    providerInstanceId: String,
    requestedAt: Timestamp,
    startedAt: Timestamp,
    completedAt: Timestamp,
    queuePosition: Int = 0,
    queueHeld: Boolean = false,
    preparesWorktree: Boolean = false,
    queuedModel: String? = null,
  ) : this(
    flags = packFlags(status, ordinal, requestedAt, startedAt, completedAt) or (if (preparesWorktree) PREPARES_WORKTREE else 0),
    requestedAtMs = requestedAt.epochMs,
    startedDelta = packDelta(requestedAt, startedAt),
    completedDelta = packDelta(requestedAt, completedAt),
    rawId = id.value,
    rawUserMessageId = userMessageId.value,
    providerInstanceId = providerInstanceId,
    extras =
      if (
        ordinal !in 0L..MAX_INLINE_ORDINAL ||
          timeMode(requestedAt, startedAt) == MODE_EXTRAS ||
          timeMode(requestedAt, completedAt) == MODE_EXTRAS ||
          queuePosition != 0 ||
          queueHeld ||
          (queuedModel != null && status == RunStatus.Queued)
      ) {
        Extras(ordinal, startedAt.epochMs, completedAt.epochMs, queuePosition, queueHeld, queuedModel.takeIf { status == RunStatus.Queued })
      } else {
        null
      },
  )

  val id: RunId
    get() = RunId(rawId)

  val ordinal: Long
    get() {
      val packed = (flags ushr ORDINAL_SHIFT) and ORDINAL_MASK
      return if (packed == ORDINAL_EXTRAS) extras!!.ordinal else packed.toLong()
    }

  val status: RunStatus
    get() = STATUSES[flags and STATUS_MASK]

  val userMessageId: MessageId
    get() = MessageId(rawUserMessageId)

  val requestedAt: Timestamp
    get() = Timestamp(requestedAtMs)

  val startedAt: Timestamp
    get() = unpackTime((flags ushr STARTED_SHIFT) and MODE_MASK, startedDelta, extras?.startedAtMs ?: 0L)

  val completedAt: Timestamp
    get() = unpackTime((flags ushr COMPLETED_SHIFT) and MODE_MASK, completedDelta, extras?.completedAtMs ?: 0L)

  /** Its place in the thread's queue, 1 first, or 0 when the host gave none. */
  val queuePosition: Int
    get() = extras?.queuePosition ?: 0

  /** A queued run the host keeps from starting until the user resumes the queue or sends again. */
  val queueHeld: Boolean
    get() = status == RunStatus.Queued && extras?.queueHeld == true

  /** The model a queued run was given. Null once it leaves the queue. */
  val queuedModel: String?
    get() = extras?.queuedModel

  /** The host makes a worktree for this run before its agent starts. */
  val preparesWorktree: Boolean
    get() = flags and PREPARES_WORKTREE != 0

  val neverStarted: Boolean
    get() = status == RunStatus.Queued || (status == RunStatus.Cancelled && !startedAt.isPresent)

  private fun unpackTime(mode: Int, delta: Int, overflow: Long): Timestamp =
    when (mode) {
      MODE_SAME -> Timestamp(requestedAtMs)
      MODE_DELTA -> Timestamp(requestedAtMs + delta.toLong())
      MODE_ABSENT_OR_MALFORMED -> Timestamp(if (delta == 0) Timestamp.ABSENT else Timestamp.MALFORMED)
      else -> Timestamp(overflow)
    }

  fun copy(
    id: RunId = this.id,
    ordinal: Long = this.ordinal,
    status: RunStatus = this.status,
    userMessageId: MessageId = this.userMessageId,
    providerInstanceId: String = this.providerInstanceId,
    requestedAt: Timestamp = this.requestedAt,
    startedAt: Timestamp = this.startedAt,
    completedAt: Timestamp = this.completedAt,
    queuePosition: Int = this.queuePosition,
    queueHeld: Boolean = extras?.queueHeld == true,
    preparesWorktree: Boolean = this.preparesWorktree,
    queuedModel: String? = this.queuedModel,
  ): Run = Run(id, ordinal, status, userMessageId, providerInstanceId, requestedAt, startedAt, completedAt, queuePosition, queueHeld, preparesWorktree, queuedModel)

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is Run) return false
    return rawId == other.rawId &&
      ordinal == other.ordinal &&
      status == other.status &&
      rawUserMessageId == other.rawUserMessageId &&
      providerInstanceId == other.providerInstanceId &&
      requestedAtMs == other.requestedAtMs &&
      startedAt == other.startedAt &&
      completedAt == other.completedAt &&
      queuePosition == other.queuePosition &&
      preparesWorktree == other.preparesWorktree &&
      queuedModel == other.queuedModel &&
      (extras?.queueHeld == true) == (other.extras?.queueHeld == true)
  }

  override fun hashCode(): Int {
    var result = rawId.hashCode()
    result = 31 * result + ordinal.hashCode()
    result = 31 * result + status.hashCode()
    result = 31 * result + rawUserMessageId.hashCode()
    result = 31 * result + providerInstanceId.hashCode()
    result = 31 * result + requestedAtMs.hashCode()
    result = 31 * result + startedAt.hashCode()
    result = 31 * result + completedAt.hashCode()
    result = 31 * result + queuePosition
    return result
  }

  override fun toString(): String =
    "Run(id=$id, ordinal=$ordinal, status=$status, userMessageId=$userMessageId, providerInstanceId=$providerInstanceId, requestedAt=$requestedAt, startedAt=$startedAt, completedAt=$completedAt, queuePosition=$queuePosition, queueHeld=${extras?.queueHeld == true}, preparesWorktree=$preparesWorktree, queuedModel=$queuedModel)"

  private companion object {
    val STATUSES = RunStatus.entries
    const val STATUS_MASK = 0xF
    const val STARTED_SHIFT = 4
    const val COMPLETED_SHIFT = 6
    const val MODE_MASK = 0x3
    const val ORDINAL_SHIFT = 8
    const val ORDINAL_MASK = 0x7FFFFF
    const val PREPARES_WORKTREE = 1 shl 31
    const val ORDINAL_EXTRAS = ORDINAL_MASK
    const val MAX_INLINE_ORDINAL = (ORDINAL_EXTRAS - 1).toLong()

    const val MODE_SAME = 0
    const val MODE_DELTA = 1
    const val MODE_ABSENT_OR_MALFORMED = 2
    const val MODE_EXTRAS = 3

    fun timeMode(base: Timestamp, value: Timestamp): Int {
      if (value == base) return MODE_SAME
      if (!value.isPresent) return MODE_ABSENT_OR_MALFORMED
      if (base.isPresent) {
        val diff = value.epochMs - base.epochMs
        if (diff in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && base.epochMs + diff == value.epochMs) return MODE_DELTA
      }
      return MODE_EXTRAS
    }

    fun packDelta(base: Timestamp, value: Timestamp): Int =
      when (timeMode(base, value)) {
        MODE_DELTA -> (value.epochMs - base.epochMs).toInt()
        MODE_ABSENT_OR_MALFORMED -> if (value.epochMs == Timestamp.ABSENT) 0 else 1
        else -> 0
      }

    fun packFlags(status: RunStatus, ordinal: Long, requestedAt: Timestamp, startedAt: Timestamp, completedAt: Timestamp): Int {
      val ord = if (ordinal in 0L..MAX_INLINE_ORDINAL) ordinal.toInt() else ORDINAL_EXTRAS
      return (status.ordinal and STATUS_MASK) or
        (timeMode(requestedAt, startedAt) shl STARTED_SHIFT) or
        (timeMode(requestedAt, completedAt) shl COMPLETED_SHIFT) or
        (ord shl ORDINAL_SHIFT)
    }
  }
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

data class Attachment(val id: String, val name: String, val mimeType: String, val isImage: Boolean, val sizeBytes: Long)

/** Who besides the user wrote a user message. [createdBy] and [creationSource] are the host's own words. */
@ConsistentCopyVisibility
data class MessageOrigin private constructor(val createdBy: String, val creationSource: String, val sender: MessageSender?) {
  companion object {
    /** Null for the user's own message and for any message that is not a user message. */
    fun of(role: MessageRole, createdBy: String, creationSource: String, sender: MessageSender?): MessageOrigin? =
      if (role == MessageRole.User && (createdBy == "agent" || sender != null)) MessageOrigin(createdBy, creationSource, sender) else null
  }
}

class Message private constructor(
  private val flags: Int,
  private val createdAtMs: Long,
  private val updatedDelta: Int,
  private val rawId: String,
  private val rawRunId: String?,
  private val rawText: Any,
  private val extras: Extras?,
) {
  private class Extras(val attachments: List<Attachment>, val updatedAtMs: Long, val origin: MessageOrigin?)

  constructor(
    id: MessageId,
    runId: RunId?,
    role: MessageRole,
    text: TextChunks,
    complete: Boolean,
    attachments: List<Attachment>,
    createdAt: Timestamp,
    updatedAt: Timestamp,
    origin: MessageOrigin? = null,
    automatic: Boolean = false,
    followsThreadModel: Boolean = false,
  ) : this(
    flags = packFlags(role, complete, createdAt, updatedAt) or (if (automatic) AUTOMATIC_BIT else 0) or (if (followsThreadModel) FOLLOWS_BIT else 0),
    createdAtMs = createdAt.epochMs,
    updatedDelta = packDelta(createdAt, updatedAt),
    rawId = id.value,
    rawRunId = runId?.value,
    rawText = if (role == MessageRole.User && complete && text.chunks.isEmpty()) text.tail else text,
    extras = extrasOf(attachments, createdAt, updatedAt, origin),
  )

  internal constructor(
    id: MessageId,
    runId: RunId?,
    role: MessageRole,
    text: String,
    complete: Boolean,
    attachments: List<Attachment>,
    createdAt: Timestamp,
    updatedAt: Timestamp,
    origin: MessageOrigin? = null,
    automatic: Boolean = false,
    followsThreadModel: Boolean = false,
  ) : this(
    flags = packFlags(role, complete, createdAt, updatedAt) or (if (automatic) AUTOMATIC_BIT else 0) or (if (followsThreadModel) FOLLOWS_BIT else 0),
    createdAtMs = createdAt.epochMs,
    updatedDelta = packDelta(createdAt, updatedAt),
    rawId = id.value,
    rawRunId = runId?.value,
    rawText = if (role == MessageRole.User && complete) text else TextChunks.of(text),
    extras = extrasOf(attachments, createdAt, updatedAt, origin),
  )

  val id: MessageId
    get() = MessageId(rawId)

  val runId: RunId?
    get() = rawRunId?.let(::RunId)

  val role: MessageRole
    get() = ROLES[flags and ROLE_MASK]

  val text: TextChunks
    get() = rawText as? TextChunks ?: TextChunks.of(rawText as String)

  val complete: Boolean
    get() = (flags and COMPLETE_BIT) != 0

  /** The host wrote it to tell the agent that work it left ended. Nobody typed it. */
  val automatic: Boolean
    get() = (flags and AUTOMATIC_BIT) != 0

  /** It named no model, so it runs on the thread's model when it starts. */
  val followsThreadModel: Boolean
    get() = (flags and FOLLOWS_BIT) != 0

  val attachments: List<Attachment>
    get() = extras?.attachments ?: emptyList()

  val origin: MessageOrigin?
    get() = extras?.origin

  val createdAt: Timestamp
    get() = Timestamp(createdAtMs)

  val updatedAt: Timestamp
    get() =
      when ((flags ushr UPDATED_SHIFT) and MODE_MASK) {
        MODE_SAME -> Timestamp(createdAtMs)
        MODE_DELTA -> Timestamp(createdAtMs + updatedDelta.toLong())
        MODE_ABSENT_OR_MALFORMED -> Timestamp(if (updatedDelta == 0) Timestamp.ABSENT else Timestamp.MALFORMED)
        else -> Timestamp(extras!!.updatedAtMs)
      }

  internal val textLength: Int
    get() = (rawText as? String)?.length ?: (rawText as TextChunks).length

  internal val holdsTextChunks: Boolean
    get() = rawText is TextChunks

  internal fun rawString(): String? =
    when (val t = rawText) {
      is String -> t
      is TextChunks -> if (t.chunks.isEmpty()) t.tail else null
      else -> null
    }

  internal fun textMatchesString(other: String): Boolean =
    when (val t = rawText) {
      is String -> t === other || t == other
      is TextChunks -> t.length == other.length && (if (t.chunks.isEmpty()) t.tail == other else t.toString() == other)
      else -> false
    }

  internal fun textMatchesChunks(other: TextChunks): Boolean =
    when (val t = rawText) {
      is TextChunks -> t.sameText(other)
      is String -> other.length == t.length && (if (other.chunks.isEmpty()) other.tail == t else other.toString() == t)
      else -> false
    }

  internal fun textString(): String = (rawText as? String) ?: (rawText as TextChunks).toString()

  fun copy(
    id: MessageId = this.id,
    runId: RunId? = this.runId,
    role: MessageRole = this.role,
    text: TextChunks = this.text,
    complete: Boolean = this.complete,
    attachments: List<Attachment> = this.attachments,
    createdAt: Timestamp = this.createdAt,
    updatedAt: Timestamp = this.updatedAt,
    origin: MessageOrigin? = this.origin,
    automatic: Boolean = this.automatic,
    followsThreadModel: Boolean = this.followsThreadModel,
  ): Message = Message(id, runId, role, text, complete, attachments, createdAt, updatedAt, origin, automatic, followsThreadModel)

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is Message) return false
    return rawId == other.rawId &&
      rawRunId == other.rawRunId &&
      role == other.role &&
      complete == other.complete &&
      createdAtMs == other.createdAtMs &&
      updatedAt == other.updatedAt &&
      attachments == other.attachments &&
      origin == other.origin &&
      automatic == other.automatic &&
      followsThreadModel == other.followsThreadModel &&
      sameText(other)
  }

  private fun sameText(other: Message): Boolean {
    if (rawText === other.rawText) return true
    return when (val a = rawText) {
      is String -> other.textMatchesString(a)
      is TextChunks -> other.textMatchesChunks(a)
      else -> false
    }
  }

  override fun hashCode(): Int {
    var result = rawId.hashCode()
    result = 31 * result + (rawRunId?.hashCode() ?: 0)
    result = 31 * result + role.hashCode()
    result = 31 * result + textString().hashCode()
    result = 31 * result + complete.hashCode()
    result = 31 * result + attachments.hashCode()
    result = 31 * result + createdAtMs.hashCode()
    result = 31 * result + updatedAt.hashCode()
    result = 31 * result + origin.hashCode()
    return result
  }

  override fun toString(): String =
    "Message(id=$id, runId=$runId, role=$role, text=$text, complete=$complete, attachments=$attachments, createdAt=$createdAt, updatedAt=$updatedAt, origin=$origin, automatic=$automatic, followsThreadModel=$followsThreadModel)"

  private companion object {
    val ROLES = MessageRole.entries
    const val ROLE_MASK = 0x3
    const val COMPLETE_BIT = 1 shl 2
    const val UPDATED_SHIFT = 3
    const val AUTOMATIC_BIT = 1 shl 5
    const val FOLLOWS_BIT = 1 shl 6
    const val MODE_MASK = 0x3

    const val MODE_SAME = 0
    const val MODE_DELTA = 1
    const val MODE_ABSENT_OR_MALFORMED = 2
    const val MODE_EXTRAS = 3

    fun timeMode(base: Timestamp, value: Timestamp): Int {
      if (value == base) return MODE_SAME
      if (!value.isPresent) return MODE_ABSENT_OR_MALFORMED
      if (base.isPresent) {
        val diff = value.epochMs - base.epochMs
        if (diff in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && base.epochMs + diff == value.epochMs) return MODE_DELTA
      }
      return MODE_EXTRAS
    }

    fun packDelta(base: Timestamp, value: Timestamp): Int =
      when (timeMode(base, value)) {
        MODE_DELTA -> (value.epochMs - base.epochMs).toInt()
        MODE_ABSENT_OR_MALFORMED -> if (value.epochMs == Timestamp.ABSENT) 0 else 1
        else -> 0
      }

    fun extrasOf(attachments: List<Attachment>, createdAt: Timestamp, updatedAt: Timestamp, origin: MessageOrigin?): Extras? =
      if (attachments.isEmpty() && origin == null && timeMode(createdAt, updatedAt) != MODE_EXTRAS) null else Extras(attachments, updatedAt.epochMs, origin)

    fun packFlags(role: MessageRole, complete: Boolean, createdAt: Timestamp, updatedAt: Timestamp): Int =
      (role.ordinal and ROLE_MASK) or
        (if (complete) COMPLETE_BIT else 0) or
        (timeMode(createdAt, updatedAt) shl UPDATED_SHIFT)
  }
}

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

/** A subagent, side chat or workflow step lives inside another thread's view, never in thread lists. */
data class Lineage(val parent: ThreadId?, val root: ThreadId, val kind: LineageKind) {
  val listed: Boolean
    get() = kind == LineageKind.Listed
}

enum class LineageKind {
  Listed,
  Subagent,
  SideChat,
  WorkflowStep,
}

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
  /** When the link that lets a guest into this thread ends. */
  val guestLinkUntil: Timestamp = Timestamp.None,
)
