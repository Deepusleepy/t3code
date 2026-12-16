package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.HoldReason
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.Operations
import dev.deepu.fast.core.present.freesItsCard
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ControlFollowUpTest {
  private val id = OperationId("stop")
  private val stop = OperationKind.Control(ControlCommand.Stop(T1, RunId("r1")), null)

  private fun running(): ThreadState {
    val trace = Golden.json("trace/lifecycle")
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    for (step in trace.getValue("steps") as JsonArray) {
      val event = (step as JsonObject).getValue("value") as JsonObject
      if ((event.getValue("sequence") as JsonPrimitive).content.toLong() <= 72) state = state.reduced(decodeThread(event.toString()))
    }
    return state
  }

  private fun receipts(status: ReceiptStatus, attempt: Long) = mapOf(id to Receipt(id, T1, stop, status, attempt = attempt))

  @Test
  fun aRetryWhoseAttemptIsUnseenIsCheckedAgainAndNeverInheritsTheRefusalBeforeIt() {
    val tracker = ControlFollowUp(T1)
    val state = running()
    tracker.receipts(receipts(ReceiptStatus.Rejected("busy"), attempt = 1), completions = 0)
    tracker.resolve(state, completions = 0) {}
    assertEquals(ControlOutcome.RetryOffered, tracker.outcomes[id])

    assertTrue(tracker.receipts(receipts(ReceiptStatus.Failed, attempt = 2), completions = 0), "an ambiguous new attempt needs a catch-up")
    assertEquals(ControlOutcome.Checking, tracker.outcomes[id])
    tracker.resolve(state, completions = 0) {}
    assertEquals(ControlOutcome.Checking, tracker.outcomes[id], "no catch-up has happened since that attempt")

    assertFalse(tracker.receipts(receipts(ReceiptStatus.Failed, attempt = 2), completions = 0), "the same attempt again asks for nothing more")
    tracker.resolve(state, completions = 1) {}
    assertEquals(ControlOutcome.RetryOffered, tracker.outcomes[id])
  }

  @Test
  fun aTapDoesWhatTheModelTheUserSawOffered() {
    val statuses =
      listOf(
        ReceiptStatus.Saved,
        ReceiptStatus.Sending,
        ReceiptStatus.Uncertain,
        ReceiptStatus.Accepted,
        ReceiptStatus.Failed,
        ReceiptStatus.Rejected("busy"),
        ReceiptStatus.Withheld(OverReason.RunEnded),
        ReceiptStatus.Unconfirmed(OverReason.RunEnded),
        ReceiptStatus.NotSent,
        ReceiptStatus.Held(HoldReason.OlderGrant),
      )
    val outcomes = listOf(null, ControlOutcome.Checking, ControlOutcome.RetryOffered, ControlOutcome.Superseded)
    for (status in statuses) {
      for (outcome in outcomes) {
        val receipt = Receipt(id, T1, stop, status, attempt = 3)
        val seen = Operations.describe(receipt, outcome)!!
        val holder = Holder.Known(receipt, stop)
        val case = "$status, $outcome"
        assertEquals(seen.canRetry, ControlFollowUp.tap(holder, seen, same = true) == Tap.Retry, case)
        assertEquals(seen.freesItsCard, ControlFollowUp.tap(holder, seen, same = false) == Tap.Replace, case)
        assertEquals(Tap.Drop, ControlFollowUp.tap(holder, seen.copy(id = OperationId("other")), same = false), "a holder the user never saw: $case")
        assertEquals(Tap.Drop, ControlFollowUp.tap(holder, null, same = true), "a holder the user never saw: $case")
      }
    }
    assertEquals(Tap.Issue, ControlFollowUp.tap(null, null, same = false))
    assertEquals(Tap.Drop, ControlFollowUp.tap(Holder.Submitted(id), Operations.submitting(id), same = true))
  }
}
