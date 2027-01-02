package dev.deepu.fast.core.present

import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.RequestCards

internal object Operations {
  fun describe(receipt: Receipt, outcome: ControlOutcome?): OperationModel? {
    val status = receipt.status
    if (status == ReceiptStatus.Echoed) return null
    return when (val kind = receipt.kind) {
      is OperationKind.Message -> if (receipt.armed) model(receipt, ActionKind.Send, OperationPhase.Waiting, retry = false, discard = true) else message(receipt, status)
      is OperationKind.Control -> {
        val model = control(receipt, kind, status, outcome)
        val code = (status as? ReceiptStatus.Rejected)?.code ?: return model
        val skill = if (code == dev.deepu.fast.core.outbox.SKILL_REQUIRES_NEW_TURN) kind.command as? ControlCommand.SendQueued else null
        model.copy(rejectionCode = code, skill = skill?.copy(restartForSkillAttemptId = null))
      }
      OperationKind.UnreadableControl -> model(receipt, ActionKind.Unreadable, OperationPhase.Held, retry = false, discard = true)
    }
  }

  fun submitting(id: OperationId, kind: ActionKind = ActionKind.Send): OperationModel =
    OperationModel(id, kind, OperationPhase.Sending, null, null, null, canRetry = false, canDiscard = false, decision = null, attempt = 0)

  fun refused(id: OperationId, kind: ActionKind, refusal: Refusal, decision: DecisionSummary? = null): OperationModel =
    OperationModel(id, kind, OperationPhase.Refused, null, refusal, null, canRetry = false, canDiscard = true, decision = decision, attempt = 0)

  fun kindOf(command: ControlCommand): ActionKind =
    when (command) {
      is ControlCommand.Stop -> ActionKind.Stop
      is ControlCommand.Respond -> ActionKind.Respond
      is ControlCommand.Answer -> ActionKind.Answer
      is ControlCommand.Dismiss -> ActionKind.Dismiss
      is ControlCommand.ResumeQueue -> ActionKind.ResumeQueue
      is ControlCommand.CancelQueued -> ActionKind.CancelQueued
      is ControlCommand.SendQueued -> ActionKind.SendQueued
      is ControlCommand.MoveQueued -> ActionKind.MoveQueued
      is ControlCommand.EditQueued -> ActionKind.EditQueued
    }

  private fun message(receipt: Receipt, status: ReceiptStatus): OperationModel {
    fun of(phase: OperationPhase, retry: Boolean, discard: Boolean, hostMessage: String? = null) = model(receipt, ActionKind.Send, phase, retry, discard, hostMessage)
    return when (status) {
      ReceiptStatus.Saved -> when (receipt.waitingOn) {
        null -> of(OperationPhase.Sending, retry = false, discard = true)
        WaitReason.UploadFailed -> of(OperationPhase.Waiting, retry = false, discard = true).copy(waitingOn = null)
        WaitReason.Uploading -> of(OperationPhase.Waiting, retry = false, discard = true)
        else -> of(OperationPhase.Waiting, retry = true, discard = true)
      }
      ReceiptStatus.Uncertain -> of(OperationPhase.Resending, retry = true, discard = true)
      ReceiptStatus.Sending -> of(OperationPhase.Sending, retry = false, discard = false)
      ReceiptStatus.Accepted, ReceiptStatus.Echoed -> of(OperationPhase.Sent, retry = false, discard = false)
      ReceiptStatus.Failed -> of(OperationPhase.NoReply, retry = true, discard = true)
      ReceiptStatus.NotSent -> of(OperationPhase.NotSent, retry = true, discard = true)
      is ReceiptStatus.Rejected -> of(OperationPhase.Rejected, retry = true, discard = true, status.reason.ifBlank { null })
      is ReceiptStatus.Withheld -> of(OperationPhase.Over, retry = false, discard = true)
      is ReceiptStatus.Unconfirmed -> of(OperationPhase.NoReply, retry = false, discard = true)
      is ReceiptStatus.Held ->
        when (val before = status.progress) {
          is ReceiptStatus.Rejected -> of(OperationPhase.Rejected, retry = true, discard = true, before.reason.ifBlank { null })
          else -> of(if (leftBefore(before)) OperationPhase.NoReply else OperationPhase.Held, retry = true, discard = true)
        }
    }
  }

  private fun control(receipt: Receipt, kind: OperationKind.Control, status: ReceiptStatus, outcome: ControlOutcome?): OperationModel {
    val action = kindOf(kind.command)
    val decision = decision(kind.command, kind.shown)
    fun of(phase: OperationPhase, retry: Boolean, discard: Boolean, hostMessage: String? = null) =
      model(receipt, action, phase, retry, discard, hostMessage, decision)
    return when (status) {
      ReceiptStatus.Saved -> of(OperationPhase.Sending, retry = false, discard = true)
      ReceiptStatus.Sending -> of(OperationPhase.Sending, retry = false, discard = false)
      ReceiptStatus.Accepted, ReceiptStatus.Echoed -> of(OperationPhase.Sent, retry = false, discard = false)
      is ReceiptStatus.Withheld -> of(OperationPhase.Over, retry = false, discard = true)
      is ReceiptStatus.Unconfirmed -> of(OperationPhase.NoReply, retry = false, discard = true)
      is ReceiptStatus.Held -> {
        val left = leftBefore(status.progress)
        when (outcome) {
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true)
          ControlOutcome.RetryOffered -> of(if (left) OperationPhase.NoReply else OperationPhase.Held, retry = true, discard = false)
          ControlOutcome.AwaitingHost, ControlOutcome.Checking, null -> of(if (left) OperationPhase.Checking else OperationPhase.Held, retry = false, discard = false)
        }
      }
      ReceiptStatus.Uncertain, ReceiptStatus.Failed ->
        when (outcome) {
          ControlOutcome.RetryOffered -> of(OperationPhase.NoReply, retry = true, discard = false)
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true)
          ControlOutcome.AwaitingHost -> of(OperationPhase.NoReply, retry = false, discard = false)
          ControlOutcome.Checking, null -> of(OperationPhase.Checking, retry = false, discard = false)
        }
      ReceiptStatus.NotSent, is ReceiptStatus.Rejected -> {
        val phase = if (status is ReceiptStatus.Rejected) OperationPhase.Rejected else OperationPhase.NotSent
        val hostMessage = (status as? ReceiptStatus.Rejected)?.reason?.ifBlank { null }
        when (outcome) {
          ControlOutcome.RetryOffered -> of(phase, retry = true, discard = true, hostMessage)
          ControlOutcome.Superseded -> of(OperationPhase.Over, retry = false, discard = true, hostMessage)
          ControlOutcome.AwaitingHost, ControlOutcome.Checking, null -> of(phase, retry = false, discard = true, hostMessage)
        }
      }
    }
  }

  private fun leftBefore(progress: ReceiptStatus.Progress): Boolean =
    progress == ReceiptStatus.Sending || progress == ReceiptStatus.Uncertain || progress == ReceiptStatus.Failed || progress == ReceiptStatus.Accepted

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
      is ControlCommand.ResumeQueue -> DecisionSummary.ResumeQueue
      is ControlCommand.CancelQueued -> DecisionSummary.CancelQueued
      is ControlCommand.SendQueued -> DecisionSummary.SendQueued
      is ControlCommand.MoveQueued -> DecisionSummary.MoveQueued
      is ControlCommand.EditQueued -> DecisionSummary.EditQueued(command.run, command.text, command.dropped, command.model)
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
