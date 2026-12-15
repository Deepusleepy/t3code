package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RequestNotSent
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject

sealed interface DispatchOutcome {
  data object Accepted : DispatchOutcome

  /** The host proved it committed nothing, so the next attempt must be a new command. */
  data class Refused(val reason: String) : DispatchOutcome

  /** The session had ended before the command left this device. Nothing reached the host. */
  data object NotSent : DispatchOutcome

  /** The session ended after the command left. It may have committed; only a later session may send it again. */
  data object SessionLost : DispatchOutcome

  /** The session stayed up but no reply came. The command may have committed; the same id and payload are safe to send again. */
  data object NoReply : DispatchOutcome

  /** The host answered with a failure that does not prove a refusal. */
  data class Ambiguous(val reason: String) : DispatchOutcome
}

/** What this device can prove about the run a targeted message names, at the moment the message is about to leave. */
sealed interface TargetEvidence {
  /** The thread is current on the asked session and shows the run active. Nothing else lets the message go. */
  data object Holds : TargetEvidence

  /** The run can no longer take the message. A run only ever ends, so this stands even when the thread is behind. */
  data class Gone(val reason: String) : TargetEvidence

  /** Nothing current says either way. The message waits for [Outbox.recheck], and whoever answers arranges for the thread to catch up. */
  data object Unsettled : TargetEvidence
}

/**
 * Asked every time a message into a run is about to leave: on its first send, after a restart, after
 * a confirmation and on every further attempt, and once more after any wait on storage. [session]
 * is the session the message would leave on; evidence from another one proves nothing.
 */
fun interface DispatchGuard {
  fun target(thread: ThreadId, run: RunId, session: Long): TargetEvidence
}

/** One session's way to the host. A lost reply is never a failure. */
fun interface CommandPort {
  suspend fun dispatch(payload: String): DispatchOutcome
}

class RpcCommandPort(private val session: RpcSession) : CommandPort {
  override suspend fun dispatch(payload: String): DispatchOutcome = dispatchOutcome { session.call(CommandWire.DISPATCH, WireJson.parseToJsonElement(payload) as JsonObject) }
}

/** Runs one dispatch call and reads its end the way every session must: only a proven refusal is a refusal, and a lost reply is never a failure. */
internal inline fun dispatchOutcome(call: () -> Unit): DispatchOutcome =
  try {
    call()
    DispatchOutcome.Accepted
  } catch (notSent: RequestNotSent) {
    DispatchOutcome.NotSent
  } catch (lost: ConnectionLost) {
    DispatchOutcome.SessionLost
  } catch (timeout: ReplyTimeout) {
    DispatchOutcome.NoReply
  } catch (failed: RpcFailed) {
    if (isProvenRefusal(failed)) DispatchOutcome.Refused(refusalTag(failed)) else DispatchOutcome.Ambiguous(failed.message.orEmpty())
  }

/**
 * True only when the host proved it refused the command before committing anything: one of the
 * errors its message intake treats as "not accepted", sent bare or wrapped in the dispatch failure
 * whose cause carries the original error's name. Anything else may have committed.
 */
internal fun isProvenRefusal(failed: RpcFailed): Boolean {
  if (failed.failure.causes.any { it !is FailureCause.Fail }) return false
  return refusalTag(failed) in REFUSAL_TAGS
}

internal fun refusalTag(failed: RpcFailed): String {
  val error = failed.typedError ?: return ""
  val tag = error.string("_tag").orEmpty()
  if (tag != DISPATCH_FAILURE_TAG) return tag
  val cause = error["cause"] as? JsonObject ?: return tag
  return cause.string("_tag") ?: cause.string("name") ?: tag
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
