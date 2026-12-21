package dev.deepu.fast.core.engine

import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.RequestShown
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ControlFollowUpTest {
  private val id = OperationId("stop")
  private val stop = OperationKind.Control(ControlCommand.Stop(T1, RunId("r1")), null)

  private fun running(): ThreadState = through(72)

  private fun through(sequence: Long): ThreadState {
    val trace = Golden.json("trace/lifecycle")
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    for (step in trace.getValue("steps") as JsonArray) {
      val event = (step as JsonObject).getValue("value") as JsonObject
      if ((event.getValue("sequence") as JsonPrimitive).content.toLong() <= sequence) state = state.reduced(decodeThread(event.toString()))
    }
    return state
  }

  private val rq1 = RuntimeRequestId("rq1")

  private fun ThreadState.withApproval(change: (TurnItem.ApprovalRequest) -> TurnItem.ApprovalRequest?): ThreadState {
    var card: TurnItem.ApprovalRequest? = null
    items.forEach { if (it is TurnItem.ApprovalRequest && it.requestId == rq1) card = it }
    val item = assertNotNull(card)
    val changed = change(item)
    return copy(items = if (changed == null) items.remove(item.header.id.value) else items.put(item.header.id.value, changed))
  }

  private fun ThreadState.withRequest(status: RequestStatus): ThreadState = copy(requests = requests.put(rq1.value, assertNotNull(requests[rq1.value]).copy(status = status)))

  private fun receipts(status: ReceiptStatus, attempt: Long) = mapOf(id to Receipt(id, T1, stop, status, attempt = attempt))

  @Test
  fun aRetryWhoseAttemptIsUnseenIsCheckedAgainAndNeverInheritsTheRefusalBeforeIt() {
    val tracker = ControlFollowUp(T1, Grant())
    val state = running()
    tracker.receipts(receipts(ReceiptStatus.Rejected("busy"), attempt = 1), completions = 0)
    tracker.resolve(state, Freshness.Current, completions = 0) {}
    assertEquals(ControlOutcome.RetryOffered, tracker.outcomes[id])

    assertTrue(tracker.receipts(receipts(ReceiptStatus.Failed, attempt = 2), completions = 0), "an ambiguous new attempt needs a catch-up")
    assertEquals(ControlOutcome.Checking, tracker.outcomes[id])
    tracker.resolve(state, Freshness.Current, completions = 0) {}
    assertEquals(ControlOutcome.Checking, tracker.outcomes[id], "no catch-up has happened since that attempt")

    assertFalse(tracker.receipts(receipts(ReceiptStatus.Failed, attempt = 2), completions = 0), "the same attempt again asks for nothing more")
    tracker.resolve(state, Freshness.Current, completions = 1) {}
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
        ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.Uncertain),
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

  @Test
  fun aDecisionThatMayHaveLandedKeepsItsRequestUntilTheHostResolvesIt() {
    val pending = through(113)
    val allow = OperationId("allow")
    val kind = OperationKind.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), assertNotNull(RequestShown.of(pending, rq1)))
    val unresolved =
      listOf(
        "a changed prompt" to pending.withApproval { it.copy(prompt = "a different question") },
        "a missing card" to pending.withApproval { null },
        "a card that cannot be answered" to pending.withApproval { it.copy(prompt = " ", reason = null) },
        "no state" to null,
      )
    for (status in listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.Uncertain))) {
      for ((case, state) in unresolved) {
        val tracker = ControlFollowUp(T1, Grant())
        val released = ArrayList<OperationId>()
        val receipt = Receipt(allow, T1, kind, status, attempt = 1)
        tracker.receipts(mapOf(allow to receipt), completions = 0)
        tracker.resolve(state, Freshness.Current, completions = 1) { released += it }
        val seen = assertNotNull(Operations.describe(receipt, tracker.outcomes[allow]), "$status, $case")
        assertEquals(emptyList(), released, "$status, $case: nothing proves the host moved past the request")
        assertNotEquals(ControlOutcome.Superseded, tracker.outcomes[allow], "$status, $case")
        assertFalse(seen.freesItsCard || seen.canDiscard || seen.canRetry, "$status, $case: the card stays held, with nothing to tap, as $seen")

        tracker.resolve(pending, Freshness.Current, completions = 1) { released += it }
        assertEquals(ControlOutcome.RetryOffered, tracker.outcomes[allow], "$status, $case: the card as the user saw it is back")

        tracker.resolve(pending.withRequest(RequestStatus.Resolved), Freshness.Current, completions = 1) { released += it }
        assertEquals(ControlOutcome.Superseded, tracker.outcomes[allow], "$status, $case")
        assertEquals(listOf(allow), released, "$status, $case: the host resolved the request")
      }
    }
  }

  @Test
  fun aDecisionTheHostRefusedFreesItsCardWhenThePromptChanged() {
    val pending = through(113)
    val allow = OperationId("allow")
    val kind = OperationKind.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), assertNotNull(RequestShown.of(pending, rq1)))
    for (status in listOf(ReceiptStatus.Rejected("busy"), ReceiptStatus.NotSent)) {
      val tracker = ControlFollowUp(T1, Grant())
      val receipt = Receipt(allow, T1, kind, status, attempt = 1)
      tracker.receipts(mapOf(allow to receipt), completions = 0)
      tracker.resolve(pending.withApproval { it.copy(prompt = "a different question") }, Freshness.Current, completions = 1) {}
      val seen = assertNotNull(Operations.describe(receipt, tracker.outcomes[allow]))
      assertTrue(seen.freesItsCard && seen.canDiscard && !seen.canRetry, "$status: it provably did not apply, as $seen")
    }
  }
}

