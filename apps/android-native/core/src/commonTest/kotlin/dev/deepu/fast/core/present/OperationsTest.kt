package dev.deepu.fast.core.present

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.HoldReason
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.OperationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OperationsTest {
  private val thread = ThreadId("t1")
  private val id = OperationId("op1")
  private val message = OperationKind.Message("m1", "hello", MessageShown(MessageId("m1"), "hello", emptyList(), SendMode.Auto, 0))
  private val stop = OperationKind.Control(ControlCommand.Stop(thread, RunId("r1")), null)

  private data class Row(val phase: OperationPhase, val retry: Boolean, val discard: Boolean)

  private fun row(kind: OperationKind, status: ReceiptStatus, waitingOn: WaitReason? = null, outcome: ControlOutcome? = null): Row {
    val model = Operations.describe(Receipt(id, thread, kind, status, waitingOn), outcome)!!
    return Row(model.phase, model.canRetry, model.canDiscard)
  }

  @Test
  fun aHeldMessageThatWasWithheldOffersDiscardOnly() {
    for (reason in listOf(OverReason.TargetRunEnded, OverReason.TargetThreadGone)) {
      assertEquals(Row(OperationPhase.Over, retry = false, discard = true), row(message, ReceiptStatus.Withheld(reason), WaitReason.GrantReplaced), "$reason")
      assertEquals(Row(OperationPhase.NoReply, retry = false, discard = true), row(message, ReceiptStatus.Unconfirmed(reason), WaitReason.GrantReplaced), "$reason")
    }
    assertEquals(Row(OperationPhase.Held, retry = true, discard = true), row(message, ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.NotSent)))
  }

  @Test
  fun aMessageHeldAfterItMayHaveLeftNeverSaysItWasNotSent() {
    for (before in listOf(ReceiptStatus.Sending, ReceiptStatus.Uncertain, ReceiptStatus.Failed)) {
      assertEquals(Row(OperationPhase.NoReply, retry = true, discard = true), row(message, ReceiptStatus.Held(HoldReason.OlderGrant, before)), "$before")
    }
    assertEquals(Row(OperationPhase.Rejected, retry = true, discard = true), row(message, ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.Rejected("busy"))))
  }

  @Test
  fun aSavedMessageThatNothingHoldsIsSendingAndMayBeDiscarded() {
    assertEquals(Row(OperationPhase.Sending, retry = false, discard = true), row(message, ReceiptStatus.Saved))
  }

  @Test
  fun aMessageOnTheWireIsSendingAndAnAcceptedOneIsSentWithNoAction() {
    assertEquals(Row(OperationPhase.Sending, retry = false, discard = false), row(message, ReceiptStatus.Sending))
    assertEquals(Row(OperationPhase.Sent, retry = false, discard = false), row(message, ReceiptStatus.Accepted))
  }

  @Test
  fun aWaitingMessageOffersRetry() {
    assertEquals(Row(OperationPhase.Waiting, retry = true, discard = true), row(message, ReceiptStatus.Saved, WaitReason.NoSession))
    assertEquals(Row(OperationPhase.Resending, retry = true, discard = true), row(message, ReceiptStatus.Uncertain))
    assertEquals(WaitReason.NoSession, Operations.describe(Receipt(id, thread, message, ReceiptStatus.Saved, WaitReason.NoSession), null)!!.waitingOn)
  }

  @Test
  fun aControlThatMayHaveLandedIsCheckingWithNoActionUntilTheThreadIsRead() {
    for (status in listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed)) {
      assertEquals(Row(OperationPhase.Checking, retry = false, discard = false), row(stop, status, outcome = ControlOutcome.Checking), "$status")
      assertEquals(Row(OperationPhase.Checking, retry = false, discard = false), row(stop, status, outcome = null), "$status")
    }
  }

  @Test
  fun aControlThatProvablyDidNotLandSaysSoWhileTheThreadIsReadAndMayBeDiscarded() {
    for (outcome in listOf(ControlOutcome.Checking, null)) {
      assertEquals(Row(OperationPhase.NotSent, retry = false, discard = true), row(stop, ReceiptStatus.NotSent, outcome = outcome), "$outcome")
      assertEquals(Row(OperationPhase.Rejected, retry = false, discard = true), row(stop, ReceiptStatus.Rejected("x"), outcome = outcome), "$outcome")
    }
  }

  @Test
  fun aControlThatMayHaveLandedAndStillAppliesOffersTheSameTapAgainOnly() {
    for (status in listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed)) assertEquals(Row(OperationPhase.NoReply, retry = true, discard = false), row(stop, status, outcome = ControlOutcome.RetryOffered), "$status")
  }

  @Test
  fun aControlThatProvablyDidNotLandOffersRetryAndDiscard() {
    assertEquals(Row(OperationPhase.NotSent, retry = true, discard = true), row(stop, ReceiptStatus.NotSent, outcome = ControlOutcome.RetryOffered))
    assertEquals(Row(OperationPhase.Rejected, retry = true, discard = true), row(stop, ReceiptStatus.Rejected("busy"), outcome = ControlOutcome.RetryOffered))
    assertEquals("busy", Operations.describe(Receipt(id, thread, stop, ReceiptStatus.Rejected("busy")), ControlOutcome.RetryOffered)!!.hostMessage)
  }

  @Test
  fun aSupersededOrWithheldControlIsOverWithDiscardOnly() {
    for (status in listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent, ReceiptStatus.Rejected("x"))) {
      assertEquals(Row(OperationPhase.Over, retry = false, discard = true), row(stop, status, outcome = ControlOutcome.Superseded), "$status")
    }
    assertEquals(Row(OperationPhase.Over, retry = false, discard = true), row(stop, ReceiptStatus.Withheld(OverReason.RunEnded)))
  }

  @Test
  fun aMessageWhoseReplyWasLostSaysItMayHaveGoneThroughAndRetriesTheSameCommand() {
    assertEquals(Row(OperationPhase.NoReply, retry = true, discard = true), row(message, ReceiptStatus.Failed))
    assertEquals(true, Operations.describe(Receipt(id, thread, message, ReceiptStatus.Failed), null)!!.mayHaveLanded)
  }

  @Test
  fun onlyAMessageThatProvablyDidNotLandIsNotSentOrRejectedAndCarriesTheHostsReason() {
    assertEquals(Row(OperationPhase.NotSent, retry = true, discard = true), row(message, ReceiptStatus.NotSent))
    assertEquals(Row(OperationPhase.Rejected, retry = true, discard = true), row(message, ReceiptStatus.Rejected("thread busy")))
    for (status in listOf(ReceiptStatus.NotSent, ReceiptStatus.Rejected("x"))) assertEquals(false, Operations.describe(Receipt(id, thread, message, status), null)!!.mayHaveLanded, "$status")
    assertEquals("thread busy", Operations.describe(Receipt(id, thread, message, ReceiptStatus.Rejected("thread busy")), null)!!.hostMessage)
    assertNull(Operations.describe(Receipt(id, thread, message, ReceiptStatus.Rejected(" ")), null)!!.hostMessage)
  }

  @Test
  fun anUnreadableStoredDecisionIsHeldAndCanOnlyBeDiscarded() {
    val model = Operations.describe(Receipt(id, thread, OperationKind.UnreadableControl, ReceiptStatus.Held(HoldReason.Unreadable, ReceiptStatus.NotSent)), null)!!
    assertEquals(ActionKind.Unreadable, model.kind)
    assertEquals(Row(OperationPhase.Held, retry = false, discard = true), Row(model.phase, model.canRetry, model.canDiscard))
  }

  @Test
  fun aRefusedIntentIsRefusedWithDiscardOnly() {
    val refused = Operations.refused(id, ActionKind.Respond, Refusal.RequestChanged)
    assertEquals(Row(OperationPhase.Refused, retry = false, discard = true), Row(refused.phase, refused.canRetry, refused.canDiscard))
    assertEquals(Refusal.RequestChanged, refused.refusal)
  }

  @Test
  fun anEchoedOperationNeedsNoModel() {
    assertNull(Operations.describe(Receipt(id, thread, message, ReceiptStatus.Echoed), null))
    assertNull(Operations.describe(Receipt(id, thread, stop, ReceiptStatus.Echoed), null))
  }

  @Test
  fun aDecisionSummarySaysWhatTheUserChose() {
    val respond = OperationKind.Control(ControlCommand.Respond(thread, RuntimeRequestId("rq1"), ApprovalDecision.AcceptForSession, "  be careful "), null)
    assertEquals(DecisionSummary.Respond(ChoiceKind.AllowForSession, null, "be careful"), Operations.describe(Receipt(id, thread, respond, ReceiptStatus.Sending), null)!!.decision)
    val answer = OperationKind.Control(ControlCommand.Answer(thread, RuntimeRequestId("rq2"), mapOf("q1" to AnswerValue.Multi(listOf("Unit", "UI")))), null)
    assertEquals(DecisionSummary.Answer(listOf(AnsweredPrompt(null, listOf("Unit", "UI")))), Operations.describe(Receipt(id, thread, answer, ReceiptStatus.Sending), null)!!.decision)
    assertEquals(DecisionSummary.Stop, Operations.describe(Receipt(id, thread, stop, ReceiptStatus.Sending), null)!!.decision)
  }
}
