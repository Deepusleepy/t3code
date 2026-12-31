package dev.deepu.fast.core.engine

import dev.deepu.fast.core.present.derive.TypedFeed
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.engine.blob.ModelBlobs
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
import kotlinx.serialization.json.buildJsonObject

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

  private fun refusal(intent: ThreadIntent, state: ThreadState?, freshness: Freshness, grant: Grant = Grant()) = ThreadIntents.refusal(intent, state, freshness, grant)

  private fun refusal(command: ControlCommand, shown: RequestShown?, state: ThreadState?, freshness: Freshness, grant: Grant = Grant()) = ThreadIntents.refusal(command, shown, state, freshness, grant)

  private fun respond(shown: RequestShown, request: RuntimeRequestId = rq1) = ThreadIntent.Respond(request, shown, ApprovalDecision.Accept, null)

  @Test
  fun aDecisionGoesOnlyWhenItsCardOffersItUnderTheGrantHeldNow() {
    val state =
      TypedFeed.inline(
        """
        {"runs": [{"id": "r1", "ordinal": 1, "status": "waiting", "startedAt": 0}],
         "items": [{"id": "i1", "runId": "r1", "type": "approval_request", "status": "waiting", "requestId": "rq1", "requestKind": "permission", "prompt": "Use the T3 tools?",
           "options": [{"decision": "accept", "label": "Allow"}, {"decision": "acceptAlways", "label": "Always allow in this project", "scope": "project"}, {"decision": "decline", "label": "Deny"}]}],
         "runtimeRequests": [{"id": "rq1", "kind": "permission", "status": "pending", "responseCapability": {"type": "live", "providerSessionId": "ps1"}, "createdAt": 1}]}
        """,
      )
    val shown = assertNotNull(RequestShown.of(state, rq1))
    fun granted(vararg scopes: String) = Grant().also { it.learn(scopes.toList()) }
    val operate = granted("orchestration:read", "orchestration:operate")
    val settings = granted("orchestration:read", "orchestration:operate", "settings:write")
    val readOnly = granted("orchestration:read")
    fun decide(decision: ApprovalDecision) = ThreadIntent.Respond(rq1, shown, decision, null)
    fun retried(decision: ApprovalDecision) = ControlCommand.Respond(T1, rq1, decision, null)

    assertEquals(Refusal.NotAnswerable, refusal(decide(ApprovalDecision.AcceptAlways), state, Freshness.Current, operate))
    assertEquals(Refusal.NotAnswerable, refusal(retried(ApprovalDecision.AcceptAlways), shown, state, Freshness.Current, operate), "a retry after pairing again with less")
    assertEquals(Refusal.NotAnswerable, refusal(retried(ApprovalDecision.AcceptAlways), shown, state, Freshness.Current, readOnly))
    assertNull(refusal(decide(ApprovalDecision.Accept), state, Freshness.Current, operate))
    assertNull(refusal(decide(ApprovalDecision.AcceptAlways), state, Freshness.Current, settings))
    assertNull(refusal(decide(ApprovalDecision.AcceptAlways), state, Freshness.Current, Grant()), "a credential that names no scopes withholds nothing")
    assertEquals(Refusal.NotAnswerable, refusal(decide(ApprovalDecision.AcceptForSession), state, Freshness.Current, settings), "the card never offered it")
  }

  @Test
  fun aDecisionGoesOnlyWhileTheThreadIsCurrentAndTheRequestStillWaitsAsItWasShown() {
    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    assertNull(refusal(respond(shown), pending, Freshness.Current))
    assertEquals(Refusal.NotCurrent, refusal(respond(shown), pending, Freshness.Syncing))
    assertEquals(Refusal.NotCurrent, refusal(respond(shown), pending, Freshness.Stale(StaleReason.Offline)))
    assertEquals(Refusal.NotCurrent, refusal(respond(shown), null, Freshness.Current))
    assertEquals(Refusal.UnknownRequest, refusal(respond(shown, RuntimeRequestId("rq9")), pending, Freshness.Current))
    assertNull(RequestShown.of(pending, RuntimeRequestId("rq9")))
    val resolved = pending.then(event(113).replacing("event", "payload", "status", value = "resolved").at(125))
    assertEquals(Refusal.RequestClosed, refusal(respond(shown), resolved, Freshness.Current))
    assertEquals(Refusal.RequestClosed, refusal(ThreadIntent.Dismiss(rq1, shown), resolved, Freshness.Current))
  }

  @Test
  fun aCardThatSaysSomethingElseRefusesTheDecisionMadeOnTheOldOneButAStatusTickDoesNot() {
    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    val ticked = pending.then(event(52).replacing("event", "payload", "updatedAt", value = "2026-12-15T10:00:00.000Z").at(125))
    assertEquals(shown, RequestShown.of(ticked, rq1))
    assertNull(refusal(respond(shown), ticked, Freshness.Current))
    val reworded = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125))
    assertNotEquals(shown, RequestShown.of(reworded, rq1))
    assertEquals(Refusal.RequestChanged, refusal(respond(shown), reworded, Freshness.Current))
    assertEquals(Refusal.RequestChanged, refusal(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), shown, reworded, Freshness.Current))
  }

  @Test
  fun aDecisionWithNoRecordOfWhatWasShownNeverGoes() {
    val pending = through(113)
    for (command in listOf(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), ControlCommand.Answer(T1, rq1, emptyMap()), ControlCommand.Dismiss(T1, rq1))) {
      assertEquals(Refusal.RequestChanged, refusal(command, null, pending, Freshness.Current), "$command")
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
        "$command" to listOf(refusal(command, shown, unshown, Freshness.Current), ThreadGate.answer(view, Departure.Control(command, shown), 7, Grant()))
      }
    assertEquals(commands.associate { "$it" to listOf(Refusal.PromptNotShown, GateAnswer.Over(OverReason.PromptNotShown)) }, refused)
    val intents = ApprovalDecision.entries.map { ThreadIntent.Respond(rq1, shown, it, null) } + ThreadIntent.Dismiss(rq1, shown)
    assertEquals(intents.associate { "$it" to Refusal.PromptNotShown }, intents.associate { "$it" to refusal(it, unshown, Freshness.Current) })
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
    assertEquals(notCurrent, ThreadGate.answer(null, Departure.Message(T1, null), 7, Grant()), "a plain message that has not left waits for its thread, which may hold paused work")
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), Departure.Message(T1, null), 7, Grant()))
    assertEquals(GateAnswer.Go, ThreadGate.answer(null, Departure.Message(T1, null, pausedSeen = null), 7, Grant()), "one that may have landed depends on nothing the thread shows")
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), steer, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(null, steer, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(running), steer, 8, Grant()), "current on another session proves nothing about this one")
    assertEquals(notCurrent, ThreadGate.answer(view(running, Freshness.Syncing), steer, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(running, Freshness.Stale(StaleReason.Diverged)), steer, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(ended, Freshness.Syncing, source = ViewSource.Paint), steer, 7, Grant()), "a stored tail proves nothing")
    assertEquals(runEnded, ThreadGate.answer(view(ended), steer, 7, Grant()))
    assertEquals(runEnded, ThreadGate.answer(view(ended, Freshness.Stale(StaleReason.Offline)), steer, 7, Grant()), "a run the host said ended stays ended")
    assertEquals(runEnded, ThreadGate.answer(view(through(60)), steer, 7, Grant()), "a current thread that does not hold the run")
    assertEquals(denied, ThreadGate.answer(view(null, Freshness.Forbidden), steer, 7, Grant()), "a denial ends nothing")
    assertEquals(GateAnswer.Over(OverReason.TargetThreadGone), ThreadGate.answer(view(running, Freshness.Deleted), steer, 7, Grant()))
    assertEquals(GateAnswer.Over(OverReason.TargetThreadGone), ThreadGate.answer(view(through(123)), steer, 7, Grant()))

    val stop = Departure.Control(ControlCommand.Stop(T1, r1), null)
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(running), stop, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(running), stop, 8, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(ended, Freshness.Syncing), stop, 7, Grant()))
    assertEquals(denied, ThreadGate.answer(view(null, Freshness.Forbidden), stop, 7, Grant()))
    assertEquals(GateAnswer.Over(OverReason.RunEnded), ThreadGate.answer(view(ended), stop, 7, Grant()))

    val pending = through(113)
    val shown = assertNotNull(RequestShown.of(pending, rq1))
    val approve = Departure.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), shown)
    val reworded = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125))
    assertEquals(GateAnswer.Go, ThreadGate.answer(view(pending), approve, 7, Grant()))
    assertEquals(notCurrent, ThreadGate.answer(view(pending, Freshness.Stale(StaleReason.Diverged)), approve, 7, Grant()))
    assertEquals(GateAnswer.Over(OverReason.RequestChanged), ThreadGate.answer(view(reworded), approve, 7, Grant()))
    val unshown = through(113, without = 52)
    val blind = Departure.Control(ControlCommand.Respond(T1, rq1, ApprovalDecision.Accept, null), assertNotNull(RequestShown.of(unshown, rq1)))
    assertEquals(GateAnswer.Over(OverReason.PromptNotShown), ThreadGate.answer(view(unshown), blind, 7, Grant()), "a request with no card can never be approved")
  }

  @Test
  fun aPushHooksApprovalAnsweredForOneBranchOrOverrideDoesNotGoForAnother() {
    val pending = through(113)
    fun hooks(branch: String) =
      buildJsonObject {
        put("branch", JsonPrimitive(branch))
        put("files", JsonArray(listOf(JsonPrimitive(".git/hooks/pre-push"))))
        put("commands", JsonArray(emptyList()))
      }
    fun asked(hooks: JsonObject?, override: String?) =
      pending.then(event(52).replacing("event", "payload", "pushHooks", value = hooks).replacing("event", "payload", "fullAccessOverride", value = override?.let(::JsonPrimitive)).at(125))
    val main = asked(hooks("main"), null)
    val shown = assertNotNull(RequestShown.of(main, rq1))
    assertNull(refusal(respond(shown), main, Freshness.Current))
    assertEquals(Refusal.RequestChanged, refusal(respond(shown), asked(hooks("release"), null), Freshness.Current))
    assertEquals(Refusal.RequestChanged, refusal(respond(shown), asked(hooks("main"), "ask_rule"), Freshness.Current))
    assertEquals(Refusal.RequestChanged, refusal(respond(shown), asked(null, null), Freshness.Current))
  }

  @Test
  fun twoCardsWhoseTextHashesAlikeAreStillDifferentCards() {
    assertEquals("Delete Aa?".hashCode(), "Delete BB?".hashCode())
    val pending = through(113)
    val one = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete Aa?").at(125))
    val other = pending.then(event(52).replacing("event", "payload", "prompt", value = "Delete BB?").at(125))
    val shown = assertNotNull(RequestShown.of(one, rq1))
    assertNotEquals(shown, RequestShown.of(other, rq1))
    assertEquals(Refusal.RequestChanged, refusal(respond(shown), other, Freshness.Current))
  }

  @Test
  fun aStopGoesOnlyToTheRunItWasDrawnForWhileThatRunIsExecuting() {
    val running = through(72)
    assertNull(refusal(ThreadIntent.Stop(r1), running, Freshness.Current))
    assertEquals(Refusal.NotCurrent, refusal(ThreadIntent.Stop(r1), running, Freshness.Syncing))
    assertEquals(Refusal.RunEnded, refusal(ThreadIntent.Stop(RunId("r2")), running, Freshness.Current))
    val ended = through(73)
    assertEquals(Refusal.RunEnded, refusal(ThreadIntent.Stop(r1), ended, Freshness.Current))
    assertEquals(Refusal.RunEnded, refusal(ControlCommand.Stop(T1, r1), null, ended, Freshness.Current))
    val queued = through(70).then(event(68).replacing("event", "payload", "status", value = "queued").at(71))
    assertEquals(Refusal.RunNotExecuting, refusal(ThreadIntent.Stop(r1), queued, Freshness.Current))
    assertNull(refusal(ThreadIntent.Send("hello", emptyList(), SendMode.Steer(r1), 1), queued, Freshness.Current))
  }

  @Test
  fun aMessageIsAlwaysTakenUnlessItTargetsARunTheThreadDoesNotShowAsActive() {
    val running = through(72)
    val ended = through(73)
    fun send(mode: SendMode) = ThreadIntent.Send("hello", emptyList(), mode, 1)
    for (freshness in listOf(Freshness.Current, Freshness.Syncing, Freshness.Stale(StaleReason.Offline))) {
      assertNull(refusal(send(SendMode.Auto), ended, freshness))
      assertNull(refusal(send(SendMode.Queue), null, freshness))
      assertNull(refusal(send(SendMode.Steer(r1)), running, freshness))
      assertEquals(Refusal.RunEnded, refusal(send(SendMode.Steer(r1)), ended, freshness))
      assertEquals(Refusal.RunEnded, refusal(send(SendMode.Restart(r1)), ended, freshness))
      assertEquals(Refusal.NotCurrent, refusal(send(SendMode.Steer(r1)), null, freshness))
    }
  }

  @Test
  fun nothingGoesToADeletedThreadOrOneTheGrantMayNotRead() {
    val deleted = through(123)
    val live = through(72)
    val shown = assertNotNull(RequestShown.of(through(113), rq1))
    val intents = listOf(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1), ThreadIntent.Stop(r1), respond(shown), ThreadIntent.Retry(dev.deepu.fast.core.persist.OperationId("op")))
    for (intent in intents) {
      assertEquals(Refusal.ThreadDeleted, refusal(intent, deleted, Freshness.Current), "$intent")
      assertEquals(Refusal.ThreadDeleted, refusal(intent, live, Freshness.Deleted), "$intent")
      assertEquals(Refusal.Forbidden, refusal(intent, live, Freshness.Forbidden), "$intent")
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

  @Test
  fun consentToRestartForASkillNeverMovesToAnotherAttemptOfTheSameRun() {
    val state = through(70)
    val active = state.runs[r1.value]!!.copy(status = RunStatus.Running, activeAttemptId = "attempt-a")
    val queued = active.copy(id = RunId("waiting"), status = RunStatus.Queued, activeAttemptId = null)
    val held = state.copy(runs = state.runs.put(r1.value, active).put(queued.id.value, queued))
    val send = ThreadIntent.SendQueued(queued.id, r1)
    val plain = ThreadIntents.command(send, T1, held) as ControlCommand.SendQueued
    assertEquals("attempt-a", plain.observedAttemptId)
    assertNull(plain.restartForSkillAttemptId)
    val consent = send.copy(restartForSkillAttemptId = plain.observedAttemptId)
    val confirmed = ThreadIntents.command(consent, T1, held) as ControlCommand.SendQueued
    val payload = CommandWire.control(confirmed, "confirmed")
    assertEquals(confirmed, CommandWire.readControl(payload, "confirmed"))
    assertNull(refusal(confirmed, null, held, Freshness.Current))
    val replaced = held.copy(runs = held.runs.put(r1.value, active.copy(activeAttemptId = "attempt-b")))
    assertEquals(Refusal.RunEnded, refusal(consent, replaced, Freshness.Current))
    assertEquals(Refusal.RunEnded, refusal(confirmed, null, replaced, Freshness.Current))
  }

  @Test
  fun aSelectionLimitSurvivesTheShownCardAndGatesBothTapAndReplay() {
    val state = TypedFeed.inline(
      """
      {"runs":[{"id":"r1","ordinal":1,"status":"waiting","startedAt":0}],
       "items":[{"id":"i1","runId":"r1","type":"user_input_request","status":"waiting","requestId":"rq1",
         "questions":[{"id":"q","header":"H","question":"Which?","options":[{"label":"A","description":null},{"label":"B","description":null}],"multiSelect":true,"maxSelections":1}]}],
       "runtimeRequests":[{"id":"rq1","kind":"user_input","status":"pending","responseCapability":{"type":"live","providerSessionId":"ps1"},"createdAt":1}]}
      """,
    )
    val shown = assertNotNull(RequestShown.of(state, rq1))
    val restored = ModelBlobs.shown.decode(ModelBlobs.shown.encode(shown))
    val tooMany = mapOf("q" to AnswerValue.Multi(listOf("A", "B")))
    assertEquals(Refusal.NotAnswerable, refusal(ThreadIntent.Answer(rq1, shown, tooMany), state, Freshness.Current))
    assertEquals(Refusal.NotAnswerable, refusal(ControlCommand.Answer(T1, rq1, tooMany), restored, state, Freshness.Current))
    assertNull(refusal(ControlCommand.Answer(T1, rq1, mapOf("q" to AnswerValue.Multi(listOf("A")))), restored, state, Freshness.Current))
  }
}
