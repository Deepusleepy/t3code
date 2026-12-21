package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.Departure
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.present.Refusal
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

class ThreadIntentsTest {
  private val trace = Golden.json("trace/lifecycle")
  private val events = (trace.getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
  private val rq1 = RuntimeRequestId("rq1")
  private val r1 = RunId("r1")

  private fun event(sequence: Long): JsonObject = events.first { (it.getValue("sequence") as JsonPrimitive).content.toLong() == sequence }

  private fun JsonObject.at(sequence: Long): JsonObject = JsonObject(this + ("sequence" to JsonPrimitive(sequence)))

  private fun through(sequence: Long, without: Long? = null): ThreadState {
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    for (event in events) {
      val at = (event.getValue("sequence") as JsonPrimitive).content.toLong()
      if (at <= sequence && at != without) state = state.reduced(decodeThread(event.toString()))
    }
    return state
  }

  private fun ThreadState.then(event: JsonObject): ThreadState = reduced(decodeThread(event.toString()))

  private fun respond(shown: RequestShown, request: RuntimeRequestId = rq1) = ThreadIntent.Respond(request, shown, ApprovalDecision.Accept, null)

  @Test
  fun aDecisionGoesOnlyWhileTheThreadIsCurrentAndTheRequestStillWaitsAsItWasShown() {
    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    assertNull(ThreadIntents.refusal(respond(shown), pending, Freshness.Current))
    assertEquals(Refusal.NotCurrent, ThreadIntents.refusal(respond(shown), pending, Freshness.Syncing))
    assertEquals(Refusal.NotCurrent, ThreadIntents.refusal(respond(shown), pending, Freshness.Stale(StaleReason.Offline)))
    assertEquals(Refusal.NotCurrent, ThreadIntents.refusal(respond(shown), null, Freshness.Current))
    assertEquals(Refusal.UnknownRequest, ThreadIntents.refusal(respond(shown, RuntimeRequestId("rq9")), pending, Freshness.Current))
    assertNull(RequestShown.of(pending, RuntimeRequestId("rq9")))
    val resolved = pending.then(event(113).replacing("event", "payload", "status", value = "resolved").at(125))
    assertEquals(Refusal.RequestClosed, ThreadIntents.refusal(respond(shown), resolved, Freshness.Current))
    assertEquals(Refusal.RequestClosed, ThreadIntents.refusal(ThreadIntent.Dismiss(rq1, shown), resolved, Freshness.Current))
  }

  @Test
  fun aCardThatSaysSomethingElseRefusesTheDecisionMadeOnTheOldOneButAStatusTickDoesNot() {
    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    val ticked = pending.then(event(52).replacing("event", "payload", "updatedAt", value = "2026-12-15T10:00:00.000Z").at(125))
    assertEquals(shown, RequestShown.of(ticked, rq1))
    assertNull(ThreadIntents.refusal(respond(shown), ticked, Freshness.Current))
    val reworded = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125))
    assertNotEquals(shown, RequestShown.of(reworded, rq1))
    assertEquals(Refusal.RequestChanged, ThreadIntents.refusal(respond(shown), reworded, Freshness.Current))
    assertEquals(Refusal.RequestChanged, ThreadIntents.refusal(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), shown, reworded, Freshness.Current))
  }

  @Test
  fun aDecisionWithNoRecordOfWhatWasShownNeverGoes() {
    val pending = through(113)
    for (command in listOf(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), ControlCommand.Answer(T1, rq1, emptyMap()), ControlCommand.Dismiss(T1, rq1))) {
      assertEquals(Refusal.RequestChanged, ThreadIntents.refusal(command, null, pending, Freshness.Current), "$command")
    }
  }

  @Test
  fun aRequestWhoseCardHasNotArrivedTakesNoDecisionAtEitherGate() {
    val unshown = through(113, without = 52)
    val shown = assertNotNull(RequestShown.of(unshown, rq1))
    assertNull(shown.card)
    val view = ThreadView(1, unshown, ViewSource.Live, Freshness.Current, emptyMap(), 7)
    val commands = ApprovalDecision.entries.map { ControlCommand.Respond(T1, rq1, it, null) } + ControlCommand.Answer(T1, rq1, emptyMap()) + ControlCommand.Dismiss(T1, rq1)
    val refused =
      commands.associate { command ->
        "$command" to listOf(ThreadIntents.refusal(command, shown, unshown, Freshness.Current), ThreadGate.answer(view, Departure.Control(command, shown), 7))
      }
    assertEquals(commands.associate { "$it" to listOf(Refusal.PromptNotShown, GateAnswer.Over(OverReason.PromptNotShown)) }, refused)
    val intents = ApprovalDecision.entries.map { ThreadIntent.Respond(rq1, shown, it, null) } + ThreadIntent.Dismiss(rq1, shown)
    assertEquals(intents.associate { "$it" to Refusal.PromptNotShown }, intents.associate { "$it" to ThreadIntents.refusal(it, unshown, Freshness.Current) })
  }

  @Test
  fun theGateLetsACommandLeaveOnlyOnTheSessionItsThreadIsCurrentOnAndCallsOverOnlyWhatAViewProves() {
    fun view(state: ThreadState?, freshness: Freshness = Freshness.Current, currentOn: Long = 7, source: ViewSource = ViewSource.Live) =
      ThreadView(1, state, source, freshness, emptyMap(), if (freshness == Freshness.Current) currentOn else Subscription.NO_SESSION)
    val running = through(72)
    val ended = through(73)
    val steer = Departure.Message(T1, r1)
    val notCurrent = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
    val denied = GateAnswer.Wait(WaitReason.AccessDenied)
    val runEnded = GateAnswer.Over(OverReason.TargetRunEnded)
    assertEquals(notCurrent, ThreadGate.answer(null, Departure.Message(T1, null), 7), "a plain message that has not left waits for its thread, which may hold paused work")
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), Departure.Message(T1, null), 7))
    assertEquals(GateAnswer.Go, ThreadGate.answer(null, Departure.Message(T1, null, pausedSeen = null), 7), "one that may have landed depends on nothing the thread shows")
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), steer, 7))
    assertEquals(notCurrent, ThreadGate.answer(null, steer, 7))
    assertEquals(notCurrent, ThreadGate.answer(view(running), steer, 8), "current on another session proves nothing about this one")
    assertEquals(notCurrent, ThreadGate.answer(view(running, Freshness.Syncing), steer, 7))
    assertEquals(notCurrent, ThreadGate.answer(view(running, Freshness.Stale(StaleReason.Diverged)), steer, 7))
    assertEquals(notCurrent, ThreadGate.answer(view(ended, Freshness.Syncing, source = ViewSource.Paint), steer, 7), "a stored tail proves nothing")
    assertEquals(runEnded, ThreadGate.answer(view(ended), steer, 7))
    assertEquals(runEnded, ThreadGate.answer(view(ended, Freshness.Stale(StaleReason.Offline)), steer, 7), "a run the host said ended stays ended")
    assertEquals(runEnded, ThreadGate.answer(view(through(60)), steer, 7), "a current thread that does not hold the run")
    assertEquals(denied, ThreadGate.answer(view(null, Freshness.Forbidden), steer, 7), "a denial ends nothing")
    assertEquals(GateAnswer.Over(OverReason.TargetThreadGone), ThreadGate.answer(view(running, Freshness.Deleted), steer, 7))
    assertEquals(GateAnswer.Over(OverReason.TargetThreadGone), ThreadGate.answer(view(through(123)), steer, 7))

    val stop = Departure.Control(ControlCommand.Stop(T1, r1), null)
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), stop, 7))
    assertEquals(notCurrent, ThreadGate.answer(view(running), stop, 8))
    assertEquals(notCurrent, ThreadGate.answer(view(ended, Freshness.Syncing), stop, 7))
    assertEquals(denied, ThreadGate.answer(view(null, Freshness.Forbidden), stop, 7))
    assertEquals(GateAnswer.Over(OverReason.RunEnded), ThreadGate.answer(view(ended), stop, 7))

    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    val approve = Departure.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), shown)
    val reworded = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125))
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(pending), approve, 7))
    assertEquals(notCurrent, ThreadGate.answer(view(pending, Freshness.Stale(StaleReason.Diverged)), approve, 7))
    assertEquals(GateAnswer.Over(OverReason.RequestChanged), ThreadGate.answer(view(reworded), approve, 7))
    val unshown = through(113, without = 52)
    val blind = Departure.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), assertNotNull(RequestShown.of(unshown, rq1)))
    assertEquals(GateAnswer.Over(OverReason.PromptNotShown), ThreadGate.answer(view(unshown), blind, 7), "a request with no card can never be approved")
  }

  @Test
  fun twoCardsWhoseTextHashesAlikeAreStillDifferentCards() {
    assertEquals("Delete Aa?".hashCode(), "Delete BB?".hashCode())
    val pending = through(113)
    val one = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete Aa?").at(125))
    val other = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete BB?").at(125))
    val shown = assertNotNull(RequestShown.of(one, rq1))
    assertNotEquals(shown, RequestShown.of(other, rq1))
    assertEquals(Refusal.RequestChanged, ThreadIntents.refusal(respond(shown), other, Freshness.Current))
  }

  @Test
  fun aStopGoesOnlyToTheRunItWasDrawnForWhileThatRunIsExecuting() {
    val running = through(72)
    assertNull(ThreadIntents.refusal(ThreadIntent.Stop(r1), running, Freshness.Current))
    assertEquals(Refusal.NotCurrent, ThreadIntents.refusal(ThreadIntent.Stop(r1), running, Freshness.Syncing))
    assertEquals(Refusal.RunEnded, ThreadIntents.refusal(ThreadIntent.Stop(RunId("r2")), running, Freshness.Current))
    val ended = through(73)
    assertEquals(Refusal.RunEnded, ThreadIntents.refusal(ThreadIntent.Stop(r1), ended, Freshness.Current))
    assertEquals(Refusal.RunEnded, ThreadIntents.refusal(ControlCommand.Stop(T1, r1), null, ended, Freshness.Current))
    val queued = through(70).then(event(68).replacing("event", "payload", "status", value = "queued").at(71))
    assertEquals(Refusal.RunNotExecuting, ThreadIntents.refusal(ThreadIntent.Stop(r1), queued, Freshness.Current))
    assertNull(ThreadIntents.refusal(ThreadIntent.Send("hello", emptyList(), SendMode.Steer(r1), 1), queued, Freshness.Current))
  }

  @Test
  fun aMessageIsAlwaysTakenUnlessItTargetsARunTheThreadDoesNotShowAsActive() {
    val running = through(72)
    val ended = through(73)
    fun send(mode: SendMode) = ThreadIntent.Send("hello", emptyList(), mode, 1)
    for (freshness in listOf(Freshness.Current, Freshness.Syncing, Freshness.Stale(StaleReason.Offline))) {
      assertNull(ThreadIntents.refusal(send(SendMode.Auto), ended, freshness))
      assertNull(ThreadIntents.refusal(send(SendMode.Queue), null, freshness))
      assertNull(ThreadIntents.refusal(send(SendMode.Steer(r1)), running, freshness))
      assertEquals(Refusal.RunEnded, ThreadIntents.refusal(send(SendMode.Steer(r1)), ended, freshness))
      assertEquals(Refusal.RunEnded, ThreadIntents.refusal(send(SendMode.Restart(r1)), ended, freshness))
      assertEquals(Refusal.NotCurrent, ThreadIntents.refusal(send(SendMode.Steer(r1)), null, freshness))
    }
  }

  @Test
  fun nothingGoesToADeletedThreadOrOneTheGrantMayNotRead() {
    val deleted = through(123)
    val live = through(72)
    val shown = assertNotNull(RequestShown.of(through(113), rq1))
    val intents = listOf(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1), ThreadIntent.Stop(r1), respond(shown), ThreadIntent.Retry(dev.deepu.fast.core.persist.OperationId("op")))
    for (intent in intents) {
      assertEquals(Refusal.ThreadDeleted, ThreadIntents.refusal(intent, deleted, Freshness.Current), "$intent")
      assertEquals(Refusal.ThreadDeleted, ThreadIntents.refusal(intent, live, Freshness.Deleted), "$intent")
      assertEquals(Refusal.Forbidden, ThreadIntents.refusal(intent, live, Freshness.Forbidden), "$intent")
    }
  }

  @Test
  fun eachControlNamesTheThreadAndWhatTheUserActedOn() {
    assertEquals(ControlCommand.Stop(T1, r1), ThreadIntents.command(ThreadIntent.Stop(r1), T1))
    val shown = assertNotNull(RequestShown.of(through(113), rq1))
    assertEquals(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, "ok"), ThreadIntents.command(ThreadIntent.Respond(rq1, shown, ApprovalDecision.Accept, "ok"), T1))
    assertEquals(ControlCommand.Dismiss(T1, rq1), ThreadIntents.command(ThreadIntent.Dismiss(rq1, shown), T1))
    assertNull(ThreadIntents.command(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1), T1))
    assertEquals(shown, ThreadIntents.shown(ThreadIntent.Dismiss(rq1, shown)))
    assertNull(ThreadIntents.shown(ThreadIntent.Stop(r1)))
  }
}
