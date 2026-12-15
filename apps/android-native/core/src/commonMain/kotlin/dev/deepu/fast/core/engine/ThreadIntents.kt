package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.OperationId
import kotlin.jvm.JvmInline

/**
 * What a request looked like when it was shown. It is compared inside one process only, so a
 * decision made on a card can be refused once the card says something else.
 */
@JvmInline value class RequestVersion(val value: Int)

/** Something the user did on a thread. Each names what the user saw, so it can be checked against what is true now. */
sealed interface ThreadIntent {
  data class Send(val text: String, val attachments: List<AttachmentRef>, val mode: SendMode, val draftRevision: Long) : ThreadIntent

  /** [run] is the run the stop button was drawn for. A stop is never moved to another run. */
  data class Stop(val run: RunId) : ThreadIntent

  data class Respond(val request: RuntimeRequestId, val version: RequestVersion, val decision: ApprovalDecision, val feedback: String?) : ThreadIntent

  data class Answer(val request: RuntimeRequestId, val version: RequestVersion, val answers: Map<String, AnswerValue>) : ThreadIntent

  data class Dismiss(val request: RuntimeRequestId, val version: RequestVersion) : ThreadIntent

  /** One more tap on an operation that did not go through. It is checked again like the first. */
  data class Retry(val operation: OperationId) : ThreadIntent
}

enum class IntentRefusal {
  /** The thread is not known to be current, so nothing may act on what it shows. */
  NotCurrent,
  ThreadDeleted,
  Forbidden,
  RunEnded,
  UnknownRequest,
  RequestClosed,
  RequestChanged,
}

sealed interface IntentResult {
  data class Sent(val result: SubmitResult) : IntentResult

  /** A stop or a decision went to the outbox. Its receipt says what became of it. */
  data class Issued(val operation: OperationId) : IntentResult

  /** False when the operation was not waiting for a tap or could not go now. */
  data class Retried(val started: Boolean) : IntentResult

  data class Refused(val reason: IntentRefusal) : IntentResult
}

/** The checks between a tap and the outbox. They read live state only; stored paint never passes one. */
internal object ThreadIntents {
  fun refusal(intent: ThreadIntent, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    if (freshness == Freshness.Deleted || state?.isDeleted == true) return IntentRefusal.ThreadDeleted
    if (freshness == Freshness.Forbidden) return IntentRefusal.Forbidden
    return when (intent) {
      is ThreadIntent.Send ->
        when (val mode = intent.mode) {
          SendMode.Auto, SendMode.Queue -> null
          is SendMode.Steer -> if (isActive(state, mode.run)) null else IntentRefusal.RunEnded
          is SendMode.Restart -> if (isActive(state, mode.run)) null else IntentRefusal.RunEnded
        }
      is ThreadIntent.Stop -> stop(intent.run, state, freshness)
      is ThreadIntent.Respond -> decision(intent.request, intent.version, state, freshness)
      is ThreadIntent.Answer -> decision(intent.request, intent.version, state, freshness)
      is ThreadIntent.Dismiss -> decision(intent.request, intent.version, state, freshness)
      is ThreadIntent.Retry -> null
    }
  }

  /** Whether a control that was issued earlier may still go, given the request version it was issued on. */
  fun refusal(command: ControlCommand, version: RequestVersion?, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    if (freshness == Freshness.Deleted || state?.isDeleted == true) return IntentRefusal.ThreadDeleted
    if (freshness == Freshness.Forbidden) return IntentRefusal.Forbidden
    return when (command) {
      is ControlCommand.Stop -> stop(command.run, state, freshness)
      is ControlCommand.Respond -> decision(command.request, version, state, freshness)
      is ControlCommand.Answer -> decision(command.request, version, state, freshness)
      is ControlCommand.Dismiss -> decision(command.request, version, state, freshness)
    }
  }

  fun command(intent: ThreadIntent, thread: ThreadId): ControlCommand? =
    when (intent) {
      is ThreadIntent.Stop -> ControlCommand.Stop(thread, intent.run)
      is ThreadIntent.Respond -> ControlCommand.Respond(thread, intent.request, intent.decision, intent.feedback)
      is ThreadIntent.Answer -> ControlCommand.Answer(thread, intent.request, intent.answers)
      is ThreadIntent.Dismiss -> ControlCommand.Dismiss(thread, intent.request)
      is ThreadIntent.Send, is ThreadIntent.Retry -> null
    }

  fun version(intent: ThreadIntent): RequestVersion? =
    when (intent) {
      is ThreadIntent.Respond -> intent.version
      is ThreadIntent.Answer -> intent.version
      is ThreadIntent.Dismiss -> intent.version
      is ThreadIntent.Send, is ThreadIntent.Stop, is ThreadIntent.Retry -> null
    }

  /** The version of [request] as [state] shows it now, or null when the thread does not hold it. */
  fun version(state: ThreadState, request: RuntimeRequestId): RequestVersion? {
    val record = state.requests[request.value] ?: return null
    var card: TurnItem? = null
    state.items.forEach { item -> if (card == null && cardOf(item) == request) card = item }
    return version(record, card)
  }

  /** A card's header moves with every status tick, so only what the user reads and answers counts. */
  fun version(request: RuntimeRequest, card: TurnItem?): RequestVersion {
    var hash = 31 * request.kind.hashCode() + request.status.hashCode()
    hash = 31 * hash + request.capability.hashCode()
    hash = 31 * hash + request.providerTurnId.hashCode()
    hash =
      31 * hash +
        when (card) {
          is TurnItem.ApprovalRequest -> 31 * (31 * (31 * (31 * card.requestKind.hashCode() + card.prompt.hashCode()) + card.reason.hashCode()) + card.appName.hashCode()) + card.options.hashCode()
          is TurnItem.UserInputRequest -> 31 * (31 * card.questions.hashCode() + card.messageResponseMode.hashCode()) + card.answer.hashCode()
          else -> 0
        }
    return RequestVersion(hash)
  }

  private fun cardOf(item: TurnItem): RuntimeRequestId? =
    when (item) {
      is TurnItem.ApprovalRequest -> item.requestId
      is TurnItem.UserInputRequest -> item.requestId
      else -> null
    }

  private fun isActive(state: ThreadState?, run: RunId): Boolean = state?.runs?.get(run.value)?.status?.isActive == true

  private fun stop(run: RunId, state: ThreadState?, freshness: Freshness): IntentRefusal? =
    when {
      freshness != Freshness.Current || state == null -> IntentRefusal.NotCurrent
      !isActive(state, run) -> IntentRefusal.RunEnded
      else -> null
    }

  private fun decision(request: RuntimeRequestId, shown: RequestVersion?, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    if (freshness != Freshness.Current || state == null) return IntentRefusal.NotCurrent
    val record = state.requests[request.value] ?: return IntentRefusal.UnknownRequest
    return when {
      record.status != RequestStatus.Pending -> IntentRefusal.RequestClosed
      shown != null && version(state, request) != shown -> IntentRefusal.RequestChanged
      else -> null
    }
  }
}
