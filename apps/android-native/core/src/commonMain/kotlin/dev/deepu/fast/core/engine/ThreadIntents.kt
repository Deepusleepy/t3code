package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.persist.DraftRemainder
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.derive.RequestCards
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.OperationId

/** Something the user did on a thread. Each names what the user saw, so it can be checked against what is true now. */
sealed interface ThreadIntent {
  /** [remainder] is the draft the send leaves behind, written with it; null keeps the store's own rule. [messageId] null: the outbox mints one. */
  data class Send(
    val text: String,
    val attachments: List<AttachmentRef>,
    val mode: SendMode,
    val draftRevision: Long,
    val remainder: DraftRemainder? = null,
    val messageId: String? = null,
  ) : ThreadIntent

  /** [run] is the run the stop button was drawn for. A stop is never moved to another run. [seen] is the stop's operation as the button showed it. */
  data class Stop(val run: RunId, val seen: OperationModel? = null) : ThreadIntent

  /** [shown] is the request as the card showed it, from [RequestShown.of]. [seen] is the card's operation as it showed it. */
  data class Respond(val request: RuntimeRequestId, val shown: RequestShown, val decision: ApprovalDecision, val feedback: String?, val seen: OperationModel? = null) : ThreadIntent

  data class Answer(val request: RuntimeRequestId, val shown: RequestShown, val answers: Map<String, AnswerValue>, val seen: OperationModel? = null) : ThreadIntent

  data class Dismiss(val request: RuntimeRequestId, val shown: RequestShown, val seen: OperationModel? = null) : ThreadIntent

  /** One more tap on an operation of this thread that did not go through. It is checked again like the first. */
  data class Retry(val operation: OperationId) : ThreadIntent

  /** Drops a refusal, or an operation the outbox can prove did not apply, as [operation] showed it. The outbox has the last word. */
  data class Discard(val operation: OperationModel) : ThreadIntent
}

enum class IntentRefusal {
  /** The thread is not known to be current, so nothing may act on what it shows. */
  NotCurrent,
  ThreadDeleted,
  Forbidden,
  RunEnded,

  /** The run is waiting its turn. There is nothing to stop yet. */
  RunNotExecuting,
  UnknownRequest,
  RequestClosed,
  RequestChanged,

  /** The thread holds the request and not the card that says what it asks, so the user has decided nothing on it. */
  PromptNotShown,

  /** The card cannot be answered from this device: the host takes no live answer, or it shows nothing to decide on. */
  NotAnswerable,

  UnknownOperation,
}

sealed interface IntentResult {
  data class Sent(val result: SubmitResult) : IntentResult

  /** A stop or a decision went to the outbox. Its receipt says what became of it. */
  data class Issued(val operation: OperationId) : IntentResult

  data class Retried(val reopened: Reopened) : IntentResult

  data class Refused(val reason: IntentRefusal) : IntentResult
}

/** The checks between a tap and the outbox. They read live state only; stored paint never passes one. */
internal object ThreadIntents {
  /**
   * Why [intent] may not go, or null. A stop or a decision needs the thread current. A message into
   * a run needs the thread to hold that run and not show it ended; whether it is still active when
   * the message leaves is the outbox's question, asked on the session it leaves on.
   */
  fun refusal(intent: ThreadIntent, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    terminal(state, freshness)?.let { return it }
    return when (intent) {
      is ThreadIntent.Send ->
        when (val mode = intent.mode) {
          SendMode.Auto, SendMode.Queue -> null
          is SendMode.Steer -> target(mode.run, state)
          is SendMode.Restart -> target(mode.run, state)
        }
      is ThreadIntent.Stop -> stop(intent.run, state, freshness)
      is ThreadIntent.Respond -> decision(intent.request, intent.shown, state, freshness)
      is ThreadIntent.Answer -> decision(intent.request, intent.shown, state, freshness)
      is ThreadIntent.Dismiss -> decision(intent.request, intent.shown, state, freshness)
      is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }
  }

  /** Why a stop or a decision may not go, or null. A decision with no record of what was shown, or on a card that cannot be answered, never may. */
  fun refusal(command: ControlCommand, shown: RequestShown?, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    terminal(state, freshness)?.let { return it }
    return when (command) {
      is ControlCommand.Stop -> stop(command.run, state, freshness)
      is ControlCommand.Respond -> decision(command.request, shown, state, freshness)
      is ControlCommand.Answer -> decision(command.request, shown, state, freshness)
      is ControlCommand.Dismiss -> decision(command.request, shown, state, freshness)
    }
  }

  fun command(intent: ThreadIntent, thread: ThreadId): ControlCommand? =
    when (intent) {
      is ThreadIntent.Stop -> ControlCommand.Stop(thread, intent.run)
      is ThreadIntent.Respond -> ControlCommand.Respond(thread, intent.request, intent.decision, intent.feedback)
      is ThreadIntent.Answer -> ControlCommand.Answer(thread, intent.request, intent.answers)
      is ThreadIntent.Dismiss -> ControlCommand.Dismiss(thread, intent.request)
      is ThreadIntent.Send, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  fun kindOf(intent: ThreadIntent): ActionKind? =
    when (intent) {
      is ThreadIntent.Send -> ActionKind.Send
      is ThreadIntent.Stop -> ActionKind.Stop
      is ThreadIntent.Respond -> ActionKind.Respond
      is ThreadIntent.Answer -> ActionKind.Answer
      is ThreadIntent.Dismiss -> ActionKind.Dismiss
      is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  /** How a refused tap reads in the thread's operations. An unknown operation has no row to show it on. */
  fun shownAs(refusal: IntentRefusal): Refusal? =
    when (refusal) {
      IntentRefusal.NotCurrent -> Refusal.NotCurrent
      IntentRefusal.ThreadDeleted -> Refusal.ThreadDeleted
      IntentRefusal.Forbidden -> Refusal.Forbidden
      IntentRefusal.RunEnded -> Refusal.RunEnded
      IntentRefusal.RunNotExecuting -> Refusal.RunNotExecuting
      IntentRefusal.UnknownRequest -> Refusal.UnknownRequest
      IntentRefusal.RequestClosed -> Refusal.RequestClosed
      IntentRefusal.RequestChanged -> Refusal.RequestChanged
      IntentRefusal.PromptNotShown -> Refusal.PromptNotShown
      IntentRefusal.NotAnswerable -> Refusal.NotAnswerable
      IntentRefusal.UnknownOperation -> null
    }

  fun shown(intent: ThreadIntent): RequestShown? =
    when (intent) {
      is ThreadIntent.Respond -> intent.shown
      is ThreadIntent.Answer -> intent.shown
      is ThreadIntent.Dismiss -> intent.shown
      is ThreadIntent.Send, is ThreadIntent.Stop, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  fun seen(intent: ThreadIntent): OperationModel? =
    when (intent) {
      is ThreadIntent.Stop -> intent.seen
      is ThreadIntent.Respond -> intent.seen
      is ThreadIntent.Answer -> intent.seen
      is ThreadIntent.Dismiss -> intent.seen
      is ThreadIntent.Send, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  private fun terminal(state: ThreadState?, freshness: Freshness): IntentRefusal? =
    when {
      freshness == Freshness.Deleted || state?.isDeleted == true -> IntentRefusal.ThreadDeleted
      freshness == Freshness.Forbidden -> IntentRefusal.Forbidden
      else -> null
    }

  private fun target(run: RunId, state: ThreadState?): IntentRefusal? =
    when {
      state == null -> IntentRefusal.NotCurrent
      state.runs[run.value]?.status?.isActive != true -> IntentRefusal.RunEnded
      else -> null
    }

  private fun stop(run: RunId, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    if (freshness != Freshness.Current || state == null) return IntentRefusal.NotCurrent
    val status = state.runs[run.value]?.status
    return when {
      status?.isActive != true -> IntentRefusal.RunEnded
      !status.isExecuting -> IntentRefusal.RunNotExecuting
      else -> null
    }
  }

  private fun decision(request: RuntimeRequestId, shown: RequestShown?, state: ThreadState?, freshness: Freshness): IntentRefusal? {
    if (freshness != Freshness.Current || state == null) return IntentRefusal.NotCurrent
    val record = RequestShown.find(state, request) ?: return IntentRefusal.UnknownRequest
    val now = record.shown
    return when {
      now.request.status != RequestStatus.Pending -> IntentRefusal.RequestClosed
      now != shown -> IntentRefusal.RequestChanged
      now.card == null -> IntentRefusal.PromptNotShown
      !RequestCards.answerable(record) -> IntentRefusal.NotAnswerable
      else -> null
    }
  }
}
