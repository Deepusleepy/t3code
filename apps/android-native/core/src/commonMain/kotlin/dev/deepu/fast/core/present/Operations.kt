package dev.deepu.fast.core.present

import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.engine.IntentRefusal
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.RequestCards

internal object Operations {
  fun describe(receipt: Receipt, outcome: ControlOutcome?): OperationModel? {
    val status = receipt.status
    if (status == ReceiptStatus.Echoed) return null
    return when (val kind = receipt.kind) {
      is OperationKind.Message -> if (receipt.armed) model(receipt, ActionKind.Send, OperationPhase.Waiting, retry = false, discard = true) else message(receipt, status)
      is OperationKind.Control -> control(receipt, kind, status, outcome)
      OperationKind.ImportedControl -> model(receipt, ActionKind.Imported, OperationPhase.Held, retry = false, discard = true)
    }
  }

  fun submitting(id: OperationId, kind: ActionKind = ActionKind.Send): OperationModel =
    OperationModel(id, kind, OperationPhase.Sending, null, null, null, canRetry = false, canDiscard = false, decision = null, attempt = 0)

  fun refused(id: OperationId, kind: ActionKind, refusal: Refusal): OperationModel =
    OperationModel(id, kind, OperationPhase.Refused, null, refusal, null, canRetry = false, canDiscard = true, decision = null, attempt = 0)

  fun refusal(reason: IntentRefusal): Refusal? =
    when (reason) {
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

  fun kindOf(command: ControlCommand): ActionKind =
    when (command) {
      is ControlCommand.Stop -> ActionKind.Stop
      is ControlCommand.Respond -> ActionKind.Respond
      is ControlCommand.Answer -> ActionKind.Answer
      is ControlCommand.Dismiss -> ActionKind.Dismiss
    }

  private fun message(receipt: Receipt, status: ReceiptStatus): OperationModel =
    when (status) {
      ReceiptStatus.Saved ->
        if (receipt.waitingOn == null) model(receipt, ActionKind.Send, OperationPhase.Sending, retry = false, discard = true)
        else model(receipt, ActionKind.Send, OperationPhase.Waiting, retry = true, discard = true)
      ReceiptStatus.Uncertain -> model(receipt, ActionKind.Send, OperationPhase.Waiting, retry = true, discard = true)
      ReceiptStatus.Sending, ReceiptStatus.Accepted, ReceiptStatus.Echoed -> model(receipt, ActionKind.Send, OperationPhase.Sending, retry = false, discard = false)
      ReceiptStatus.Failed, ReceiptStatus.NotSent -> model(receipt, ActionKind.Send, OperationPhase.Failed, retry = true, discard = true)
      is ReceiptStatus.Rejected -> model(receipt, ActionKind.Send, OperationPhase.Failed, retry = true, discard = true, hostMessage = status.reason.ifBlank { null })
      is ReceiptStatus.Withheld -> model(receipt, ActionKind.Send, OperationPhase.Over, retry = false, discard = true)
      is ReceiptStatus.Unconfirmed -> model(receipt, ActionKind.Send, OperationPhase.Unconfirmed, retry = false, discard = true)
      is ReceiptStatus.Held -> model(receipt, ActionKind.Send, OperationPhase.Held, retry = true, discard = true)
    }

  private fun control(receipt: Receipt, kind: OperationKind.Control, status: ReceiptStatus, outcome: ControlOutcome?): OperationModel {
    val action = kindOf(kind.command)
    val decision = decision(kind.command, kind.shown)
    fun of(phase: OperationPhase, retry: Boolean, discard: Boolean, hostMessage: String? = null) =
      model(receipt, action, phase, retry, discard, hostMessage, decision)
    return when (status) {
      ReceiptStatus.Saved -> of(OperationPhase.Sending, retry = false, discard = true)
      ReceiptStatus.Sending, ReceiptStatus.Accepted, ReceiptStatus.Echoed -> of(OperationPhase.Sending, retry = false, discard = false)
      is ReceiptStatus.Withheld -> of(OperationPhase.Over, retry = false, discard = true)
      is ReceiptStatus.Unconfirmed -> of(OperationPhase.Unconfirmed, retry = false, discard = true)
      is ReceiptStatus.Held ->
        when (outcome) {
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true)
          ControlOutcome.RetryOffered -> of(OperationPhase.Held, retry = true, discard = false)
          ControlOutcome.AwaitingHost, ControlOutcome.Checking, null -> of(OperationPhase.Held, retry = false, discard = false)
        }
      ReceiptStatus.Uncertain, ReceiptStatus.Failed ->
        when (outcome) {
          ControlOutcome.RetryOffered -> of(OperationPhase.NotApplied, retry = true, discard = false)
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true)
          ControlOutcome.AwaitingHost -> of(OperationPhase.Unconfirmed, retry = false, discard = false)
          ControlOutcome.Checking, null -> of(OperationPhase.Checking, retry = false, discard = false)
        }
      ReceiptStatus.NotSent, is ReceiptStatus.Rejected -> {
        val hostMessage = (status as? ReceiptStatus.Rejected)?.reason?.ifBlank { null }
        when (outcome) {
          ControlOutcome.RetryOffered -> of(OperationPhase.Failed, retry = true, discard = true, hostMessage)
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true, hostMessage)
          ControlOutcome.AwaitingHost -> of(OperationPhase.Failed, retry = false, discard = true, hostMessage)
          ControlOutcome.Checking, null -> of(OperationPhase.Checking, retry = false, discard = false, hostMessage)
        }
      }
    }
  }

  private fun model(
    receipt: Receipt,
    kind: ActionKind,
    phase: OperationPhase,
    retry: Boolean,
    discard: Boolean,
    hostMessage: String? = null,
    decision: DecisionSummary? = null,
  ) = OperationModel(receipt.id, kind, phase, receipt.waitingOn, null, hostMessage, retry, discard, decision, receipt.attempt)

  private fun decision(command: ControlCommand, shown: RequestShown?): DecisionSummary =
    when (command) {
      is ControlCommand.Stop -> DecisionSummary.Stop
      is ControlCommand.Dismiss -> DecisionSummary.Dismiss
      is ControlCommand.Respond -> {
        val label = (shown?.card as? ShownCard.Approval)?.let { RequestCards.hostLabel(it, command.decision) }
        DecisionSummary.Respond(RequestCards.kindOf(command.decision), label, command.feedback?.trim()?.ifEmpty { null })
      }
      is ControlCommand.Answer -> {
        val questions = (shown?.card as? ShownCard.Input)?.questions.orEmpty()
        DecisionSummary.Answer(
          command.answers.map { (id, answer) ->
            val question = questions.firstOrNull { it.id == id }
            val values = when (answer) {
              is AnswerValue.Single -> listOf(answer.value)
              is AnswerValue.Multi -> answer.values
            }
            AnsweredPrompt(question?.question, values.map { value -> question?.let { RequestCards.optionLabel(it, value) } ?: value })
          },
        )
      }
    }
}
