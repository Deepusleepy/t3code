package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RequestNotSent
import dev.deepu.fast.core.net.RpcFailed
import kotlinx.coroutines.Deferred

const val SKILL_REQUIRES_NEW_TURN = "skill_requires_new_turn"
const val BACKGROUND_WORK_RUNNING = "background_work_running"

sealed interface DispatchOutcome {
  data class Accepted(val sequence: Seq = Seq.None) : DispatchOutcome

  /** The host proved it committed nothing, so the next attempt must be a new command. */
  data class Refused(val reason: String, val code: String? = null) : DispatchOutcome

  /** The session had ended before the command left this device. Nothing reached the host. */
  data object NotSent : DispatchOutcome

  /** The session ended after the command left. It may have committed; only a later session may send it again. */
  data object SessionLost : DispatchOutcome

  /** The session stayed up but no reply came. The command may have committed; the same id and payload are safe to send again. */
  data object NoReply : DispatchOutcome

  /** The host answered with a failure that does not prove a refusal. */
  data class Ambiguous(val reason: String) : DispatchOutcome
}

/** Something the user did that is about to leave this device, as the [DispatchGate] is asked about it. */
sealed interface Departure {
  val thread: ThreadId

  /**
   * A message. [run] is the run the user aimed it at, or null for one the host places itself. The host starts every paused
   * run of the thread when a message from this device arrives; [pausedSeen] are the paused runs the composer showed when the
   * user sent it, or null once it may already have reached the host, when nothing it would start can hold it back.
   */
  data class Message(override val thread: ThreadId, val run: RunId?, val pausedSeen: Set<RunId>? = emptySet(), val steer: Boolean = false) : Departure

  /** A stop or a decision. [shown] is the request as the user saw it when deciding; a stop names its run and has none. */
  data class Control(val command: ControlCommand, val shown: RequestShown?) : Departure {
    override val thread: ThreadId
      get() = command.thread
  }
}

/** Why something that could have left is still on this device. It is shown with the receipt. */
enum class WaitReason {
  NoSession,

  /** The session its thread was checked on ended before it could leave. Only a stop or a decision waits on this, and only a tap sends it. */
  SessionChanged,

  /** The environment was paired again or forgotten. Nothing more leaves through this grant. */
  GrantReplaced,

  /** Its thread is not known to be current on the live session. */
  ThreadNotCurrent,

  /** The host refuses this grant the thread. That says nothing about the run or the request, so it is never taken for their end. */
  AccessDenied,

  /** This device could not record that it is about to send, so it did not send. It tries again with the next change. */
  Storage,

  /** Sending it would start paused messages the user was never shown. A tap sends it anyway. */
  WouldStartPaused,

  /** Its images are on their way to the host. It leaves once every one is there. */
  Uploading,

  /** One of its images can never reach the host as it is. Nothing of the message left; a tap tries the images again. */
  UploadFailed,
}

/** What became of uploading a message's images. */
sealed interface UploadOutcome {
  /** Every image is on the host. [refs] names each by its local id. */
  data class Uploaded(val refs: Map<String, AttachmentRef>) : UploadOutcome

  /** Nothing says they cannot go; they are tried again later. */
  data object Later : UploadOutcome

  /** An image is gone from this device or the host refused it. [reason] says which. */
  data class Refused(val reason: String) : UploadOutcome
}

/** Puts a message's images on the host before the message leaves. [images] are local ids in the message's order. */
fun interface Uploader {
  suspend fun upload(thread: ThreadId, images: List<String>): UploadOutcome

  companion object {
    val NONE = Uploader { _, _ -> UploadOutcome.Refused("NoUploads") }
  }
}

/**
 * What proved an operation over. It is shown with a withheld or unconfirmed receipt, and a message stores it.
 * [endsWhatItActedOn] is true when the host itself has moved past what the user acted on, so a decision
 * that may already have reached the host is released. When false, the host may still take that decision,
 * so it stays held.
 */
enum class OverReason(val endsWhatItActedOn: Boolean) {
  /** A message into a run: the run ended. */
  TargetRunEnded(true),

  /** A message into a run: its thread is gone. */
  TargetThreadGone(true),
  ThreadDeleted(true),
  RunEnded(true),

  /** A stop: the run is waiting its turn, so there is nothing to stop. */
  RunNotExecuting(false),
  UnknownRequest(true),
  RequestClosed(true),
  RequestChanged(false),
  SessionChanged(false),

  /** A decision: the thread holds the request but not the card that says what it asks. */
  PromptNotShown(false),

  /** A decision: the card cannot be answered from this device, by the same rule that leaves its buttons off. */
  NotAnswerable(false),

  /** A resume: nothing in the queue is held any more. */
  NothingHeld(true),

  NotQueued(true),

  AgentBusy(false),
}

sealed interface GateAnswer {
  data object Go : GateAnswer

  /** Nothing current says it may go. It stays as it is, is asked about again on [Outbox.recheck] or the next tap, and shows [reason] meanwhile. */
  data class Wait(val reason: WaitReason) : GateAnswer

  /** What the user acted on is proven over: the run ended, the request closed or changed, the thread was deleted. It does not go now. A decision that may already have reached the host is held until the host resolves the request or refuses the command. */
  data class Over(val reason: OverReason) : GateAnswer
}

/**
 * Asked in the same step as every write of a command to the socket: a first send, a resend, a send
 * after a restart or a confirmation, a retry, a stop, a decision. [session] is the session the
 * command would leave on; what another session showed proves nothing. The answer must come from
 * what is known right now without waiting, because the write follows it with nothing in between.
 */
fun interface DispatchGate {
  fun ask(departure: Departure, session: Long): GateAnswer
}

/** One session's way to the host. A lost reply is never a failure. */
fun interface CommandPort {
  /** Puts the command on the wire before it returns. What comes later is only how it ended. */
  fun dispatch(payload: String): Deferred<DispatchOutcome>
}

internal inline fun dispatchOutcome(call: () -> Seq): DispatchOutcome =
  try {
    DispatchOutcome.Accepted(call())
  } catch (notSent: RequestNotSent) {
    DispatchOutcome.NotSent
  } catch (lost: ConnectionLost) {
    DispatchOutcome.SessionLost
  } catch (timeout: ReplyTimeout) {
    DispatchOutcome.NoReply
  } catch (failed: RpcFailed) {
    if (isProvenRefusal(failed)) DispatchOutcome.Refused(refusalTag(failed), dispatchCode(failed)) else DispatchOutcome.Ambiguous(failed.message.orEmpty())
  }

private fun dispatchCode(failed: RpcFailed): String? =
  (failed.failure.causes.singleOrNull() as? FailureCause.Fail)?.takeIf { it.tag == DISPATCH_FAILURE_TAG }?.code

internal fun isProvenRefusal(failed: RpcFailed): Boolean {
  if (failed.failure.causes.any { it !is FailureCause.Fail }) return false
  val code = dispatchCode(failed)
  return code == SKILL_REQUIRES_NEW_TURN || code == BACKGROUND_WORK_RUNNING || refusalTag(failed) in REFUSAL_TAGS
}

internal fun refusalTag(failed: RpcFailed): String {
  val tag = failed.errorTag ?: return ""
  if (tag != DISPATCH_FAILURE_TAG) return tag
  return failed.errorCauseTag ?: tag
}

private const val DISPATCH_FAILURE_TAG = "OrchestrationV2DispatchCommandError"

private val REFUSAL_TAGS =
  setOf(
    "OrchestratorCommandRejectedError",
    "OrchestratorThreadAlreadyExistsError",
    "OrchestratorProjectionError",
    "OrchestratorProviderAdapterError",
    "OrchestratorCommandPreviouslyRejectedError",
    "OrchestratorCommandIdConflictError",
    "OrchestratorSubagentThreadReadOnlyError",
    "OrchestratorThreadMovedError",
    "OrchestratorThreadAboveModeLimitError",
    "OrchestratorProviderSelectionBusyError",
    "OrchestratorRuntimeModeAboveCeilingError",
    "OrchestratorSteerBlockedByQuestionError",
    "ThreadManagementProviderInstanceDisabledError",
    "ThreadManagementWorktreeRestoreError",
  )
