package dev.deepu.fast.core.present

import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.AnswerValue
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
  val running: List<RunningWork>,
  val requests: List<RequestCard>,
  val composer: ComposerModel,
  val operations: List<OperationModel>,
  val queue: QueueModel,
  val setup: SetupModel?,
  internal val owner: Any,
  internal val proof: VisitProof?,
  val confirmedSession: dev.deepu.fast.core.engine.SessionIdentity? = null,
  val pendingSecret: dev.deepu.fast.core.sidechat.SecretRequest? = null,
) {
  override fun equals(other: Any?): Boolean = other is ThreadModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

enum class ThreadStatus { Opening, Syncing, Current, Offline, Retrying, Paused, Recovering, Deleted, Forbidden, Failed, Unpaired }

/**
 * Where the thread runs: [projectRoot] tells two projects with one title apart, [worktreePath] is the worktree's folder once
 * there is one, and [runtime] and [plan] are how the host runs its next turn. Null fields are not known yet.
 * [family] names the thread this one lives inside and the hidden children below it that wait on the user.
 */
data class ThreadHeader(
  val title: String,
  val project: String?,
  val providerInstanceId: String?,
  val model: String?,
  val family: ThreadFamily = ThreadFamily.None,
  val projectRoot: String? = null,
  val branch: String? = null,
  val workspace: ThreadWorkspace? = null,
  val worktreePath: String? = null,
  val runtime: RuntimeMode? = null,
  val plan: Boolean = false,
  val selection: dev.deepu.fast.core.domain.ModelSelection? = null,
  val activeProviderThreadId: String? = null,
  val sideChatReady: Boolean = false,
) {
  /** Whether this device has read the thread at all, which one with no messages has too. */
  val isLoaded: Boolean
    get() = runtime != null
}

enum class ThreadWorkspace {
  /** The project's own folder. */
  Checkout,

  /** The thread asked for a worktree and the host is still making it. */
  WorktreeComing,

  /** The thread asked for a worktree and making it failed or was stopped. Nothing runs in the checkout instead. */
  WorktreeMissing,

  Worktree,
}

/** What the thread list says about a thread, which is all there is until the thread itself is read. */
data class ThreadLabel(val title: String, val project: String?, val root: String?)

enum class OlderHistory { None, Available, Loading, Failed }

/**
 * [startedAtEpochMs] is null until the host sends the run's start, and no timer shows. [unresponsive] is true once the
 * host gave up waiting for the provider to confirm a stop of this run; only the host can force it to end. [requested]: the
 * host was asked to stop it, by any device, and the agent has not stopped yet. [leftBehind]: [run] ended, and the stop ends
 * what it left running.
 */
@ConsistentCopyVisibility
data class StopControl internal constructor(
  val run: RunId,
  val startedAtEpochMs: Long?,
  val operation: OperationModel?,
  val unresponsive: Boolean = false,
  val requested: Boolean = false,
  val leftBehind: Boolean = false,
) {
  val isUnderWay: Boolean
    get() = requested || (operation != null && operation.mayHaveLanded && !operation.canRetry)
}

enum class RunningKind { Command, Watch, Subagent, Task }

data class RunningWork(val key: String, val kind: RunningKind, val label: String?, val startedAtEpochMs: Long?, val thread: ThreadId?, val needsUser: Boolean, val nativeItemId: String? = null)

/**
 * The workspace the host prepares for [run] before its agent starts. [worktree] is false when the host checks the project's own
 * checkout. [endedAtEpochMs] is when this try failed or was stopped, so another try of the same run is told apart from it.
 */
data class SetupModel(val run: RunId, val stage: SetupStage, val worktree: Boolean, val endedAtEpochMs: Long? = null)

enum class SetupStage {
  Preparing,

  /** The agent runs. The project's setup script may still be going, or may have failed. */
  Started,

  /** Preparing failed and the agent never ran. The host can try the same message again. */
  Failed,

  /** The user stopped it before the agent ran. The host can try the same message again. */
  Stopped,
  ;

  val canRetry: Boolean
    get() = this == Failed || this == Stopped
}

/**
 * What a send can do now. [offers] has one entry at least, the host's own default first. [releasesHeld] is how many held queued
 * messages a send that starts or joins the queue starts too: the host lets the held queue go with it. [answers] is the question
 * the box is the answer field of, and [redirects] are the approvals a [SendOffer.Redirect] declines.
 */
@ConsistentCopyVisibility
data class ComposerModel internal constructor(
  val offers: List<SendOffer>,
  internal val paused: Set<RunId> = emptySet(),
  val answers: QuestionCard? = null,
  val redirects: List<ApprovalCard> = emptyList(),
) {
  internal constructor(offer: SendOffer, paused: Set<RunId> = emptySet()) : this(listOf(offer), paused)

  val offer: SendOffer
    get() = offers.first()

  val releasesHeld: Int
    get() = paused.size

  fun messageOffer(followUp: FollowUp): SendOffer =
    if (offer == SendOffer.Answer || offer == SendOffer.Redirect) SendOffer.Queue else offerFor(followUp)

  fun offerFor(followUp: FollowUp): SendOffer = if (offer == SendOffer.Steer && followUp == FollowUp.Queue && SendOffer.Queue in offers) SendOffer.Queue else offer
}

enum class FollowUp { Steer, Queue }

/**
 * The thread's queue: messages the host took that wait for a run of their own, in the host's order. [held] is true while
 * the host keeps the queue from starting; [resume] is the live request to let it go. A message sent now goes to the agent
 * working in [into], or is the next turn when that is null; while [stopping] none can go.
 */
@ConsistentCopyVisibility
data class QueueModel internal constructor(val messages: List<QueuedMessage>, val held: Boolean, val resume: OperationModel?, val into: RunId? = null, val stopping: Boolean = false) {
  companion object {
    val EMPTY = QueueModel(emptyList(), held = false, resume = null)
  }
}

@ConsistentCopyVisibility
data class QueuedMessage internal constructor(
  val run: RunId,
  val messageId: String,
  val text: String,
  val author: MessageAuthor?,
  val held: Boolean,
  val operation: OperationModel?,
  val images: List<AttachmentChip> = emptyList(),
  val model: String? = null,
) {
  fun rewrite(): QueuedEdit = (operation?.decision as? DecisionSummary.EditQueued)?.let { QueuedEdit(run, it.text, it.dropped) } ?: QueuedEdit(run, text)

  val canEdit: Boolean
    get() = author !is MessageAuthor.Guest

  val isLeaving: Boolean
    get() = operation != null && operation.mayHaveLanded && !operation.canRetry && (operation.kind == ActionKind.CancelQueued || operation.kind == ActionKind.SendQueued)
}

enum class SendOffer {
  Send,

  Steer,

  Queue,

  Redirect,

  Answer,
  Unavailable,
}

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
  internal val attempt: Long,
  internal val startsPaused: Set<RunId> = emptySet(),
  val rejectionCode: String? = null,
  internal val skill: dev.deepu.fast.core.outbox.ControlCommand.SendQueued? = null,
) {
  val canRestartSkill: Boolean
    get() = canRetry && skill?.observedAttemptId != null

  fun confirmSkillRestart(): OperationModel {
    val command = checkNotNull(skill)
    check(canRestartSkill)
    return copy(skill = command.copy(restartForSkillAttemptId = command.observedAttemptId))
  }
}

/** Whether the host may hold what this operation sent. A word that says it did not arrive is said only when this is false. */
val OperationModel.mayHaveLanded: Boolean
  get() = phase.mayHaveLanded

internal val OperationModel.freesItsCard: Boolean
  get() = phase == OperationPhase.NotSent || phase == OperationPhase.Rejected || phase == OperationPhase.Over

/** What a stored stop or decision will send, as the user chose it. Read-only. The app words it. */
sealed interface DecisionSummary {
  data object Stop : DecisionSummary

  data object Dismiss : DecisionSummary

  data object ResumeQueue : DecisionSummary

  data object CancelQueued : DecisionSummary

  data object SendQueued : DecisionSummary

  data object MoveQueued : DecisionSummary

  @ConsistentCopyVisibility
  data class EditQueued internal constructor(val run: RunId, val text: String, val dropped: Set<String> = emptySet(), val model: ModelPick? = null) : DecisionSummary

  /** [label] is the host's words for the choice, or null when the app names [choice] itself. */
  @ConsistentCopyVisibility
  data class Respond internal constructor(val choice: ChoiceKind, val label: String?, val feedback: String?) : DecisionSummary

  @ConsistentCopyVisibility
  data class Answer internal constructor(val answers: List<AnsweredPrompt>) : DecisionSummary
}

/** [prompt] is null when the card no longer names the question. [choices] are the labels the user picked, or the text they typed. */
@ConsistentCopyVisibility
data class AnsweredPrompt internal constructor(val prompt: String?, val choices: List<String>)

enum class ActionKind { Send, Stop, Respond, Answer, Dismiss, ResumeQueue, CancelQueued, SendQueued, MoveQueued, EditQueued, Unreadable }

/**
 * What became of an operation, as far as this device can prove. Each phase says one thing about whether the
 * host may hold it ([mayHaveLanded]); the words for a phase never claim more.
 */
enum class OperationPhase(val mayHaveLanded: Boolean) {
  /** Leaving now, or on the wire. */
  Sending(true),

  /** The host took it. */
  Sent(true),

  /** On this device and never sent; it goes once what [OperationModel.waitingOn] names allows. */
  Waiting(false),

  /** It left once and no reply came; it goes again as the same command, which the host takes at most once. */
  Resending(true),

  /** It may have landed; the thread is being read before anything is offered. */
  Checking(true),

  /** It may have landed and no reply says so. [OperationModel.canRetry] sends the same command again, which the host takes at most once. */
  NoReply(true),

  /** It never reached the host. */
  NotSent(false),

  /** The host refused it and kept nothing. */
  Rejected(false),

  /** Saved under an earlier pairing or unreadable by this version, never sent from this pairing; it goes once the user says so. */
  Held(false),

  /** It never landed and never will: what it acted on is over. */
  Over(false),

  /** This device refused it before saving it. */
  Refused(false),
}

enum class Refusal {
  Offline,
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
  NothingHeld,
  NotQueued,

  AgentBusy,
  Unpaired,
  StaleDraft,
  Storage,

  /** An earlier answer to the request went first, so this one was not sent. */
  EarlierAnswer,
}

/**
 * A pending request of the thread. [key] is the request id plus a 64-bit fingerprint of the decision
 * payload its card carries: the request and every card field a decision depends on, not the card's
 * title. It changes whenever that payload changes and is the same for the same payload in any
 * presenter or process, so input typed on one version never rides on another unless two payloads
 * share a fingerprint. [operation] is the live decision on this request.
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
  val type: RequestType,
  val title: String?,
  val prompt: String?,
  val reason: String?,
  val appName: String?,
  val pushHooks: PushHooks?,
  val fullAccessOverride: FullAccessOverride?,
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

/**
 * The card a screen shows when it shows one at a time: [selected] while it is still pending, else the
 * first answerable card, else the first. A card that cannot be answered never stands in front of one
 * that can.
 */
fun List<RequestCard>.shown(selected: RuntimeRequestId?): RequestCard? =
  (if (selected != null) firstOrNull { it.request == selected } else null) ?: firstOrNull { it.answerable } ?: firstOrNull()

/** The host holds a request whose card has not arrived. Never answerable. */
class WaitingCard internal constructor(
  override val key: String,
  override val request: RuntimeRequestId,
  override val operation: OperationModel?,
) : RequestCard {
  override val answerable: Boolean
    get() = false
}

/** What the host asks about. The app words a card's title from it when [ApprovalCard.title] is null. */
enum class RequestType { Command, FileChange, FileRead, Permission, McpElicitation, UserInput, DynamicToolCall, AuthRefresh, Other }

/** [label] is the host's words for the choice, or null when the app names [kind] itself. [holder] is the card's operation when it was drawn. */
@ConsistentCopyVisibility
data class ApprovalChoice internal constructor(
  val kind: ChoiceKind,
  val label: String?,
  val warning: String?,
  internal val request: RuntimeRequestId,
  internal val shown: RequestShown,
  internal val holder: OperationModel?,
)

enum class ChoiceKind { AllowOnce, AllowForSession, AllowAlways, Decline, Cancel }

/** Whether the host needs an answer: it said so, said not, or said nothing. */
enum class Requirement { Required, Optional, Unstated }

data class QuestionPrompt(
  val id: String,
  val header: String?,
  val prompt: String,
  val requirement: Requirement,
  val multiple: Boolean,
  val minSelections: Int,
  val allowsCustom: Boolean,
  val initial: AnswerValue?,
  val choices: List<QuestionChoice>,
  val maxSelections: Int? = null,
)

/** [value] is what an answer sends: the host's value, or the trimmed label when the choice has none. */
data class QuestionChoice(val value: String, val label: String, val description: String?)

internal class VisitProof(val session: Long, val activityAt: Timestamp, val completedRun: RunId?, val completedAt: Timestamp)
