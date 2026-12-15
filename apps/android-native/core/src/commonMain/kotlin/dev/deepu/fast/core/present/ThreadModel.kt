package dev.deepu.fast.core.present

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.OperationId

/**
 * One published screen state of a thread. Two models are equal when they are the same revision.
 * [owner] is the thread owner that published it, so a report names the owner it came from.
 */
class ThreadModel internal constructor(
  val revision: Long,
  val status: ThreadStatus,
  val header: ThreadHeader,
  val rows: List<FeedRow>,
  val older: OlderHistory,
  val stop: StopControl?,
  val requests: List<RequestCard>,
  val composer: ComposerModel,
  val operations: List<OperationModel>,
  internal val owner: Any,
  internal val proof: VisitProof?,
) {
  override fun equals(other: Any?): Boolean = other is ThreadModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

enum class ThreadStatus { Opening, Syncing, Current, Offline, Retrying, Paused, Recovering, Deleted, Forbidden, Failed, Unpaired }

data class ThreadHeader(val title: String, val project: String?, val providerInstanceId: String?, val model: String?)

enum class OlderHistory { None, Available, Loading, Failed }

/** [startedAtEpochMs] is null until the host sends the run's start, and no timer shows. */
@ConsistentCopyVisibility
data class StopControl internal constructor(val run: RunId, val startedAtEpochMs: Long?, val operation: OperationModel?)

@ConsistentCopyVisibility
data class ComposerModel internal constructor(val offer: SendOffer)

enum class SendOffer { Send, Queue, Unavailable }

@ConsistentCopyVisibility
data class OperationModel internal constructor(
  val id: OperationId,
  val kind: ActionKind,
  val phase: OperationPhase,
  val waitingOn: WaitReason?,
  val refusal: Refusal?,
  val hostMessage: String?,
  val canRetry: Boolean,
  val canDiscard: Boolean,
  val decision: DecisionSummary?,
)

/** What a stored stop or decision will send, in the words the user chose it by. Read-only. */
@ConsistentCopyVisibility
data class DecisionSummary internal constructor(val lines: List<String>)

enum class ActionKind { Send, Stop, Respond, Answer, Dismiss, Imported }

enum class OperationPhase { Sending, Waiting, Checking, NotApplied, Failed, Unconfirmed, Held, Over, Refused }

enum class Refusal {
  NotCurrent,
  ThreadDeleted,
  Forbidden,
  RunEnded,
  RunNotExecuting,
  UnknownRequest,
  RequestClosed,
  RequestChanged,
  PromptNotShown,
  NotAnswerable,
  Unpaired,
  StaleDraft,
  Storage,
}

/**
 * A pending request of the thread. [key] changes whenever what the card shows changes, so input
 * typed on one version never rides on another. [operation] is the live decision on this request.
 */
sealed interface RequestCard {
  val key: String
  val request: RuntimeRequestId
  val operation: OperationModel?
  val answerable: Boolean
}

class ApprovalCard internal constructor(
  override val key: String,
  override val request: RuntimeRequestId,
  override val operation: OperationModel?,
  override val answerable: Boolean,
  val title: String,
  val prompt: String?,
  val reason: String?,
  val appName: String?,
  val choices: List<ApprovalChoice>,
  val takesFeedback: Boolean,
  internal val shown: RequestShown,
) : RequestCard

class QuestionCard internal constructor(
  override val key: String,
  override val request: RuntimeRequestId,
  override val operation: OperationModel?,
  override val answerable: Boolean,
  val prompts: List<QuestionPrompt>,
  val dismissible: Boolean,
  internal val shown: RequestShown,
) : RequestCard

/** The host holds a request whose card has not arrived. Never answerable. */
class WaitingCard internal constructor(
  override val key: String,
  override val request: RuntimeRequestId,
  override val operation: OperationModel?,
) : RequestCard {
  override val answerable: Boolean
    get() = false
}

@ConsistentCopyVisibility
data class ApprovalChoice internal constructor(
  val label: String,
  val warning: String?,
  internal val decision: ApprovalDecision,
  internal val request: RuntimeRequestId,
  internal val shown: RequestShown,
)

/** [required] is the host's explicit flag; [optional] is true only when the host said the answer is not required. */
data class QuestionPrompt(
  val id: String,
  val header: String?,
  val prompt: String,
  val optional: Boolean,
  val required: Boolean,
  val multiple: Boolean,
  val minSelections: Int,
  val allowsCustom: Boolean,
  val initial: AnswerValue?,
  val choices: List<QuestionChoice>,
)

/** [value] is what an answer sends: the host's value, or the trimmed label when the choice has none. */
data class QuestionChoice(val value: String, val label: String, val description: String?)

internal class VisitProof(val session: Long, val activityAt: Timestamp, val completedRun: RunId?, val completedAt: Timestamp)
