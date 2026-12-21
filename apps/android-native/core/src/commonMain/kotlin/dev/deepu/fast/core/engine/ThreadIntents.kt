package dev.deepu.fast.core.engine

import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.RunStatus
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
  /**
   * [remainder] is the draft the send leaves behind, written with it; null keeps the store's own rule. [messageId] null: the outbox mints one.
   * [pausedSeen] are the paused runs the composer showed, which the user accepted this send starts.
   */
  data class Send(
    val text: String,
    val attachments: List<AttachmentRef>,
    val mode: SendMode,
    val draftRevision: Long,
    val remainder: DraftRemainder? = null,
    val messageId: String? = null,
    val pausedSeen: Set<RunId> = emptySet(),
  ) : ThreadIntent

  /** [run] is the run the stop button was drawn for. A stop is never moved to another run. [seen] is the stop's operation as the button showed it. */
  data class Stop(val run: RunId, val seen: OperationModel? = null) : ThreadIntent

  /** [shown] is the request as the card showed it, from [RequestShown.of]. [seen] is the card's operation as it showed it. */
  data class Respond(val request: RuntimeRequestId, val shown: RequestShown, val decision: ApprovalDecision, val feedback: String?, val seen: OperationModel? = null) : ThreadIntent

  data class Answer(val request: RuntimeRequestId, val shown: RequestShown, val answers: Map<String, AnswerValue>, val seen: OperationModel? = null) : ThreadIntent

  data class Dismiss(val request: RuntimeRequestId, val shown: RequestShown, val seen: OperationModel? = null) : ThreadIntent

  /** [seen] is the queue's resume operation as the queue showed it. */
  data class ResumeQueue(val seen: OperationModel? = null) : ThreadIntent

  /** [run] is the queued run the user took out. [seen] is its cancel operation as the queue showed it. */
  data class CancelQueued(val run: RunId, val seen: OperationModel? = null) : ThreadIntent

  /**
   * One more tap on an operation of this thread that did not go through. It is checked again like the first. [startsPaused] are
   * the paused runs the tapped row warned a message would start: the tap lets it start those and no others.
   */
  data class Retry(val operation: OperationId, val startsPaused: Set<RunId> = emptySet()) : ThreadIntent {
    constructor(shown: OperationModel) : this(shown.id, shown.startsPaused)
  }

  /** Drops a refusal, or an operation the outbox can prove did not apply, as [operation] showed it. The outbox has the last word. */
  data class Discard(val operation: OperationModel) : ThreadIntent
}

sealed interface IntentResult {
  data class Sent(val result: SubmitResult) : IntentResult

  /** A stop or a decision went to the outbox. Its receipt says what became of it. */
  data class Issued(val operation: OperationId) : IntentResult

  data class Retried(val reopened: Reopened) : IntentResult

  data class Refused(val reason: Refusal) : IntentResult

  /** A retry or a discard named an operation this thread no longer has. */
  data object UnknownOperation : IntentResult
}

internal object ThreadIntents {
  fun refusal(intent: ThreadIntent, state: ThreadState?, freshness: Freshness, grant: Grant): Refusal? {
    terminal(state, freshness)?.let { return it }
    return when (intent) {
      is ThreadIntent.Send ->
        when (val mode = intent.mode) {
          SendMode.Auto, SendMode.Queue -> null
          is SendMode.Steer -> target(mode.run, state)
          is SendMode.Restart -> target(mode.run, state)
        }
      is ThreadIntent.Stop -> stop(intent.run, state, freshness)
      is ThreadIntent.Respond -> decision(intent.request, intent.shown, state, freshness, grant, intent.decision)
      is ThreadIntent.Answer -> decision(intent.request, intent.shown, state, freshness, grant)
      is ThreadIntent.Dismiss -> decision(intent.request, intent.shown, state, freshness, grant)
      is ThreadIntent.ResumeQueue -> resume(state, freshness)
      is ThreadIntent.CancelQueued -> cancel(intent.run, state, freshness)
      is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }
  }

  fun refusal(command: ControlCommand, shown: RequestShown?, state: ThreadState?, freshness: Freshness, grant: Grant): Refusal? {
    terminal(state, freshness)?.let { return it }
    return when (command) {
      is ControlCommand.Stop -> stop(command.run, state, freshness)
      is ControlCommand.Respond -> decision(command.request, shown, state, freshness, grant, command.decision)
      is ControlCommand.Answer -> decision(command.request, shown, state, freshness, grant)
      is ControlCommand.Dismiss -> decision(command.request, shown, state, freshness, grant)
      is ControlCommand.ResumeQueue -> resume(state, freshness)
      is ControlCommand.CancelQueued -> cancel(command.run, state, freshness)
    }
  }

  fun command(intent: ThreadIntent, thread: ThreadId): ControlCommand? =
    when (intent) {
      is ThreadIntent.Stop -> ControlCommand.Stop(thread, intent.run)
      is ThreadIntent.Respond -> ControlCommand.Respond(thread, intent.request, intent.decision, intent.feedback)
      is ThreadIntent.Answer -> ControlCommand.Answer(thread, intent.request, intent.answers)
      is ThreadIntent.Dismiss -> ControlCommand.Dismiss(thread, intent.request)
      is ThreadIntent.ResumeQueue -> ControlCommand.ResumeQueue(thread)
      is ThreadIntent.CancelQueued -> ControlCommand.CancelQueued(thread, intent.run)
      is ThreadIntent.Send, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  fun kindOf(intent: ThreadIntent): ActionKind? =
    when (intent) {
      is ThreadIntent.Send -> ActionKind.Send
      is ThreadIntent.Stop -> ActionKind.Stop
      is ThreadIntent.Respond -> ActionKind.Respond
      is ThreadIntent.Answer -> ActionKind.Answer
      is ThreadIntent.Dismiss -> ActionKind.Dismiss
      is ThreadIntent.ResumeQueue -> ActionKind.ResumeQueue
      is ThreadIntent.CancelQueued -> ActionKind.CancelQueued
      is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  fun shown(intent: ThreadIntent): RequestShown? =
    when (intent) {
      is ThreadIntent.Respond -> intent.shown
      is ThreadIntent.Answer -> intent.shown
      is ThreadIntent.Dismiss -> intent.shown
      is ThreadIntent.Send, is ThreadIntent.Stop, is ThreadIntent.ResumeQueue, is ThreadIntent.CancelQueued, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  fun seen(intent: ThreadIntent): OperationModel? =
    when (intent) {
      is ThreadIntent.Stop -> intent.seen
      is ThreadIntent.Respond -> intent.seen
      is ThreadIntent.Answer -> intent.seen
      is ThreadIntent.Dismiss -> intent.seen
      is ThreadIntent.ResumeQueue -> intent.seen
      is ThreadIntent.CancelQueued -> intent.seen
      is ThreadIntent.Send, is ThreadIntent.Retry, is ThreadIntent.Discard -> null
    }

  private fun terminal(state: ThreadState?, freshness: Freshness): Refusal? =
    when {
      freshness == Freshness.Deleted || state?.isDeleted == true -> Refusal.ThreadDeleted
      freshness == Freshness.Forbidden -> Refusal.Forbidden
      else -> null
    }

  private fun target(run: RunId, state: ThreadState?): Refusal? =
    when {
      state == null -> Refusal.NotCurrent
      state.runs[run.value]?.status?.isActive != true -> Refusal.RunEnded
      else -> null
    }

  private fun stop(run: RunId, state: ThreadState?, freshness: Freshness): Refusal? {
    if (freshness != Freshness.Current || state == null) return Refusal.NotCurrent
    val status = state.runs[run.value]?.status
    return when {
      status?.isActive != true -> Refusal.RunEnded
      !status.isExecuting -> Refusal.RunNotExecuting
      else -> null
    }
  }

  private fun resume(state: ThreadState?, freshness: Freshness): Refusal? {
    if (freshness != Freshness.Current || state == null) return Refusal.NotCurrent
    return if (state.runs.any { it.queueHeld }) null else Refusal.NothingHeld
  }

  private fun cancel(run: RunId, state: ThreadState?, freshness: Freshness): Refusal? {
    if (freshness != Freshness.Current || state == null) return Refusal.NotCurrent
    return if (state.runs[run.value]?.status == RunStatus.Queued) null else Refusal.NotQueued
  }

  private fun decision(request: RuntimeRequestId, shown: RequestShown?, state: ThreadState?, freshness: Freshness, grant: Grant, decision: ApprovalDecision? = null): Refusal? {
    if (freshness != Freshness.Current || state == null) return Refusal.NotCurrent
    val record = RequestShown.find(state, request) ?: return Refusal.UnknownRequest
    val now = record.shown
    return when {
      now.request.status != RequestStatus.Pending -> Refusal.RequestClosed
      now != shown -> Refusal.RequestChanged
      now.card == null -> Refusal.PromptNotShown
      !RequestCards.answerable(record, grant) -> Refusal.NotAnswerable
      decision != null && !RequestCards.offers(now, decision, grant) -> Refusal.NotAnswerable
      else -> null
    }
  }
}
