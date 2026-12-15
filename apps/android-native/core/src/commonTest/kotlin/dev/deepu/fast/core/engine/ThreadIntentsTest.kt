package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What a tap is checked against: the thread as it is now, never as it was drawn. */
class ThreadIntentsTest {
  private val trace = Golden.json("trace/lifecycle")
  private val events = (trace.getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
  private val rq1 = RuntimeRequestId("rq1")
  private val r1 = RunId("r1")

  private fun event(sequence: Long): JsonObject = events.first { (it.getValue("sequence") as JsonPrimitive).content.toLong() == sequence }

  private fun JsonObject.at(sequence: Long): JsonObject = JsonObject(this + ("sequence" to JsonPrimitive(sequence)))

  private fun through(sequence: Long): ThreadState {
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    for (event in events) if ((event.getValue("sequence") as JsonPrimitive).content.toLong() <= sequence) state = state.reduced(decodeThread(event.toString()))
    return state
  }

  private fun ThreadState.then(event: JsonObject): ThreadState = reduced(decodeThread(event.toString()))

  private fun respond(version: RequestVersion, request: RuntimeRequestId = rq1) = ThreadIntent.Respond(request, version, ApprovalDecision.Accept, null)

  @Test
  fun aDecisionGoesOnlyWhileTheThreadIsCurrentAndTheRequestStillWaitsAsItWasShown() {
    val pending = through(113)
    val shown = assertNotNull(ThreadIntents.version(pending, rq1))
    assertNull(ThreadIntents.refusal(respond(shown), pending, Freshness.Current))
    assertEquals(IntentRefusal.NotCurrent, ThreadIntents.refusal(respond(shown), pending, Freshness.Syncing))
    assertEquals(IntentRefusal.NotCurrent, ThreadIntents.refusal(respond(shown), pending, Freshness.Stale(StaleReason.Offline)))
    assertEquals(IntentRefusal.NotCurrent, ThreadIntents.refusal(respond(shown), null, Freshness.Current))
    assertEquals(IntentRefusal.UnknownRequest, ThreadIntents.refusal(respond(shown, RuntimeRequestId("rq9")), pending, Freshness.Current))
    assertNull(ThreadIntents.version(pending, RuntimeRequestId("rq9")))
    val resolved = pending.then(event(113).replacing("event", "payload", "status", value = "resolved").at(125))
    assertEquals(IntentRefusal.RequestClosed, ThreadIntents.refusal(respond(shown), resolved, Freshness.Current))
    assertEquals(IntentRefusal.RequestClosed, ThreadIntents.refusal(ThreadIntent.Dismiss(rq1, shown), resolved, Freshness.Current))
  }

  @Test
  fun aCardThatSaysSomethingElseRefusesTheDecisionMadeOnTheOldOneButAStatusTickDoesNot() {
    val pending = through(113)
    val shown = assertNotNull(ThreadIntents.version(pending, rq1))
    val ticked = pending.then(event(52).replacing("event", "payload", "updatedAt", value = "2026-12-15T10:00:00.000Z").at(125))
    assertEquals(shown, ThreadIntents.version(ticked, rq1))
    assertNull(ThreadIntents.refusal(respond(shown), ticked, Freshness.Current))
    val reworded = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125))
    assertNotEquals(shown, ThreadIntents.version(reworded, rq1))
    assertEquals(IntentRefusal.RequestChanged, ThreadIntents.refusal(respond(shown), reworded, Freshness.Current))
    assertEquals(IntentRefusal.RequestChanged, ThreadIntents.refusal(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), shown, reworded, Freshness.Current))
    assertNull(ThreadIntents.refusal(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), null, reworded, Freshness.Current))
  }

  @Test
  fun aStopGoesOnlyToTheRunItWasDrawnForWhileThatRunIsStillActive() {
    val running = through(72)
    assertNull(ThreadIntents.refusal(ThreadIntent.Stop(r1), running, Freshness.Current))
    assertEquals(IntentRefusal.NotCurrent, ThreadIntents.refusal(ThreadIntent.Stop(r1), running, Freshness.Syncing))
    assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(ThreadIntent.Stop(RunId("r2")), running, Freshness.Current))
    val ended = through(73)
    assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(ThreadIntent.Stop(r1), ended, Freshness.Current))
    assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(ControlCommand.Stop(T1, r1), null, ended, Freshness.Current))
  }

  @Test
  fun aMessageIsAlwaysTakenUnlessItTargetsARunTheThreadNoLongerShowsAsActive() {
    val running = through(72)
    val ended = through(73)
    fun send(mode: SendMode) = ThreadIntent.Send("hello", emptyList(), mode, 1)
    for (freshness in listOf(Freshness.Current, Freshness.Syncing, Freshness.Stale(StaleReason.Offline))) {
      assertNull(ThreadIntents.refusal(send(SendMode.Auto), ended, freshness))
      assertNull(ThreadIntents.refusal(send(SendMode.Queue), null, freshness))
      assertNull(ThreadIntents.refusal(send(SendMode.Steer(r1)), running, freshness))
      assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(send(SendMode.Steer(r1)), ended, freshness))
      assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(send(SendMode.Restart(r1)), ended, freshness))
      assertEquals(IntentRefusal.RunEnded, ThreadIntents.refusal(send(SendMode.Steer(r1)), null, freshness))
    }
  }

  @Test
  fun nothingGoesToADeletedThreadOrOneTheGrantMayNotRead() {
    val deleted = through(123)
    val live = through(72)
    val intents = listOf(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1), ThreadIntent.Stop(r1), respond(RequestVersion(0)), ThreadIntent.Retry(dev.deepu.fast.core.persist.OperationId("op")))
    for (intent in intents) {
      assertEquals(IntentRefusal.ThreadDeleted, ThreadIntents.refusal(intent, deleted, Freshness.Current), "$intent")
      assertEquals(IntentRefusal.ThreadDeleted, ThreadIntents.refusal(intent, live, Freshness.Deleted), "$intent")
      assertEquals(IntentRefusal.Forbidden, ThreadIntents.refusal(intent, live, Freshness.Forbidden), "$intent")
    }
  }

  @Test
  fun eachControlNamesTheThreadAndWhatTheUserActedOn() {
    assertEquals(ControlCommand.Stop(T1, r1), ThreadIntents.command(ThreadIntent.Stop(r1), T1))
    assertEquals(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, "ok"), ThreadIntents.command(ThreadIntent.Respond(rq1, RequestVersion(1), ApprovalDecision.Accept, "ok"), T1))
    assertEquals(ControlCommand.Dismiss(T1, rq1), ThreadIntents.command(ThreadIntent.Dismiss(rq1, RequestVersion(1)), T1))
    assertNull(ThreadIntents.command(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1), T1))
    assertEquals(RequestVersion(7), ThreadIntents.version(ThreadIntent.Dismiss(rq1, RequestVersion(7))))
    assertNull(ThreadIntents.version(ThreadIntent.Stop(r1)))
  }
}
