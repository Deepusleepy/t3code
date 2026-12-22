package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.SendTarget
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineIntentTest {
  private val lifecycle = Trace("lifecycle")
  private val rq1 = RuntimeRequestId("rq1")
  private val r1 = RunId("r1")
  private val r2 = RunId("r2")

  private fun run(id: String, status: String, sequence: Long): JsonObject =
    lifecycle.event(68).replacing("event", "payload", "id", value = id).replacing("event", "payload", "status", value = status).at(sequence)

  private fun EngineRig.dispatches() = host.requestsFor(CommandLedger.DISPATCH)

  private suspend fun ThreadLease.send(text: String, mode: SendMode, revision: Long): OperationId =
    assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(submit(ThreadIntent.Send(text, emptyList(), mode, revision))).result).operation.id

  private suspend fun TestScope.unansweredApproval(): Triple<EngineRig, HostThread, ThreadLease> {
    val rig = EngineRig(this)
    rig.liveness = Liveness(replyTimeoutMs = 2_000)
    val thread = rig.thread(lifecycle, through = 113)
    var unanswered = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && unanswered-- > 0) Reply.Silent else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    return Triple(rig, thread, lease)
  }

  private suspend fun EngineRig.decide(lease: ThreadLease): OperationId {
    val version = assertNotNull(RequestShown.of(lease.view.value.live(), RuntimeRequestId("rq1")))
    val operation = assertIs<IntentResult.Issued>(lease.submit(ThreadIntent.Respond(RuntimeRequestId("rq1"), version, ApprovalDecision.Accept, null))).operation
    val outcomes = ArrayList<ControlOutcome?>()
    repeat(3_000) {
      pass(1)
      val outcome = lease.view.value.controls[operation]
      if (outcomes.lastOrNull() != outcome || outcomes.isEmpty()) outcomes += outcome
    }
    assertEquals(listOf(null, ControlOutcome.Checking, ControlOutcome.RetryOffered), outcomes)
    return operation
  }

  @Test
  fun anApprovalWhoseReplyIsLostIsCheckedOnTheSameSocketAndGoesAgainOnlyOnATap() = runTest {
    val (rig, thread, lease) = unansweredApproval()
    val operation = rig.decide(lease)
    assertEquals(ReceiptStatus.Uncertain, rig.engine.receipts.value[operation]?.status)
    assertEquals(listOf<Long?>(null, 113), thread.asks)
    assertEquals(1, rig.host.connections.size)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.pass(120_000)
    assertEquals(1, rig.dispatches().size)
    assertTrue(rig.ledger.committed.isEmpty())
    assertEquals(IntentResult.Retried(Reopened.Going), lease.submit(ThreadIntent.Retry(operation)))
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[operation]?.status)
    assertTrue(lease.view.value.controls.isEmpty())
    assertEquals(2, rig.dispatches().size)
    assertEquals(1, rig.dispatches().map { it.payload.string("commandId") }.distinct().size)
    assertEquals(listOf<String?>("runtime-request.respond"), rig.ledger.kinds())
    rig.assertQuiet()
  }

  @Test
  fun anUnansweredApprovalThatTheThreadMovedPastIsNeverOfferedAgain() = runTest {
    val (rig, thread, lease) = unansweredApproval()
    val operation = rig.decide(lease)
    thread.happen(lifecycle.event(113).replacing("event", "payload", "status", value = "resolved").at(125))
    rig.pass(100)
    assertEquals(ControlOutcome.Superseded, lease.view.value.controls[operation])
    assertEquals(Refusal.RequestClosed, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Retry(operation))).reason)
    rig.pass(60_000)
    assertEquals(1, rig.dispatches().size)
    assertTrue(rig.ledger.committed.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aStopDrawnForARunThatEndedIsRefusedAndNeverMovesToTheRunThatStartedSince() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertTrue(lease.view.value.live().runs["r1"]!!.status.isActive)
    thread.happen(lifecycle.event(73), run("r2", "running", 74))
    rig.pass(100)
    assertEquals(Refusal.RunEnded, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Stop(r1))).reason)
    rig.pass(1_000)
    assertTrue(rig.dispatches().isEmpty())
    assertIs<IntentResult.Issued>(lease.submit(ThreadIntent.Stop(r2)))
    rig.pass(1_000)
    val stop = rig.ledger.committed.values.single()
    assertEquals("run.interrupt", stop.string("type"))
    assertEquals("r2", stop.string("runId"))
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    assertEquals(Refusal.NotCurrent, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Stop(r2))).reason)
    assertEquals(1, rig.dispatches().size)
    rig.assertQuiet()
  }

  @Test
  fun aSteerSavedOfflineIsCheckedAgainOnceTheThreadCaughtUpAndDoesNotLeaveForARunThatEnded() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(100)
    assertEquals(ReceiptStatus.Saved, rig.engine.receipts.value[steer]?.status)
    thread.happen(lifecycle.event(73), run("r2", "running", 74))
    rig.host.refuseUpgrades = null
    rig.pass(60_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.engine.receipts.value[steer]?.status)
    assertTrue(rig.dispatches().isEmpty())
    assertEquals(Refusal.RunEnded, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Send("faster", emptyList(), SendMode.Steer(r1), 2))).reason)
    val current = lease.send("faster", SendMode.Steer(r2), 3)
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[current]?.status)
    assertEquals("r2", rig.ledger.committed.values.single().obj("dispatchMode")?.string("targetRunId"))
    rig.assertQuiet()
  }

  @Test
  fun aTapOnAWaitingSteerRestartsAThreadStreamThatGaveUpAndItLeavesOnce() = runTest {
    val rig = EngineRig(this)
    rig.limits = StreamLimits(maxFaults = 2)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.refusal = json("""{"_tag":"ThreadUnavailable"}""")
    thread.endStreams()
    rig.pass(100)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(60_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertEquals(ReceiptStatus.Saved, rig.engine.receipts.value[steer]?.status)
    thread.refusal = null
    rig.pass(60_000)
    assertTrue(rig.dispatches().isEmpty(), "a stream that gave up stays down until a tap")
    assertIs<IntentResult.Retried>(lease.submit(ThreadIntent.Retry(steer)))
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[steer]?.status)
    assertEquals(listOf<String?>("faster"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aTapOnAWaitingSteerWhileTheLinkBacksOffConnectsAtOnce() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 426
    rig.host.killAll()
    rig.pass(100)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(120_000)
    val refused = rig.host.connections.size
    while (rig.host.connections.size == refused) rig.pass(100)
    rig.host.refuseUpgrades = null
    rig.pass(1_000)
    assertTrue(rig.dispatches().isEmpty(), "the link is waiting out its backoff")
    assertIs<IntentResult.Retried>(lease.submit(ThreadIntent.Retry(steer)))
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[steer]?.status)
    assertEquals(listOf<String?>("faster"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aSteerSavedOfflineWaitsForTheThreadToCatchUpAndThenLeavesOnce() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.host.refuseUpgrades = null
    rig.pass(60_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[steer]?.status)
    assertEquals(listOf<String?>("faster"), rig.ledger.texts())
    val reconnected = rig.host.requests.filter { it.connection == rig.host.connections.last().index }.map { it.tag }
    assertTrue(reconnected.indexOf(SubscribeWire.THREAD) < reconnected.indexOf(CommandLedger.DISPATCH), "$reconnected")
    val marker = rig.host.sent.last { it.tag == "Chunk" && it.text.contains("\"synchronized\"") && it.requestId == rig.host.requests.last { request -> request.tag == SubscribeWire.THREAD }.id }
    val accepted = rig.host.sent.last { it.tag == "Exit" && it.text.contains("\"sequence\"") }
    assertTrue(marker.index < accepted.index)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateChangesNothing() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val env = EnvironmentId("e1")
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertTrue(rig.engine.saveDraft(T1, 5, "newer"))
    assertFalse(rig.engine.saveDraft(T1, 3, "older, saved late"))
    assertEquals("newer", rig.storage.user.draft(env, T1)?.text)
    lease.send("newer", SendMode.Auto, 5)
    assertIs<SubmitResult.Duplicate>(assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("newer", emptyList(), SendMode.Auto, 5))).result)
    rig.pass(1_000)
    assertFalse(rig.engine.saveDraft(T1, 5, "newer"))
    assertFalse(rig.engine.saveDraft(T1, 4, "older, saved after the send"))
    assertNull(rig.storage.user.draft(env, T1)?.text)
    assertEquals(listOf<String?>("newer"), rig.ledger.texts())
    assertTrue(rig.engine.saveDraft(T1, 6, "typed after the tap"))
    assertEquals("typed after the tap", rig.storage.user.draft(env, T1)?.text)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateFromTheGrantBeforeAPairingChangesNothing() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    assertTrue(old.saveDraft(T1, 1, "base"))
    rig.repair()
    assertEquals("base", rig.storage.user.draft(env, T1)?.text, "pairing again keeps the last saved draft")
    assertTrue(rig.engine.saveDraft(T1, 2, "typed after pairing"))
    assertFalse(old.saveDraft(T1, 3, "typed before pairing, saved late"))
    rig.restart()
    assertEquals("typed after pairing", rig.storage.user.draft(env, T1)?.text)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateFromAGrantThePairingItselfStoppedChangesNothing() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    assertTrue(old.saveDraft(T1, 1, "base"))
    rig.storage.pair("e1")
    assertFalse(old.saveDraft(T1, 3, "typed before pairing, saved late"))
    rig.repair()
    assertTrue(rig.engine.saveDraft(T1, 2, "typed after pairing"))
    assertFalse(old.saveDraft(T1, 4, "typed before pairing, saved later still"))
    rig.restart()
    assertEquals("typed after pairing", rig.storage.user.draft(env, T1)?.text)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateFromAClosedEngineOfTheSameGrantChangesNothing() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    assertTrue(old.saveDraft(T1, 1, "base"))
    rig.reopen()
    assertTrue(rig.engine.saveDraft(T1, 2, "typed in the new editor"))
    assertFalse(old.saveDraft(T1, 3, "typed in the closed editor, saved late"))
    assertTrue(rig.engine.saveDraft(T1, 3, "newest edit"))
    rig.restart()
    assertEquals("newest edit", rig.storage.user.draft(env, T1)?.text)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateFromAnEngineWhoseScopeEndedChangesNothing() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    val parent = Job(backgroundScope.coroutineContext[Job])
    rig.scope = backgroundScope + parent
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    assertTrue(old.saveDraft(T1, 1, "base"))
    parent.cancelAndJoin()
    rig.scope = backgroundScope
    rig.open()
    assertTrue(rig.engine.saveDraft(T1, 2, "typed in the new editor"))
    assertFalse(old.saveDraft(T1, 3, "typed in the ended editor, saved late"))
    rig.restart()
    assertEquals("typed in the new editor", rig.storage.user.draft(env, T1)?.text)
    rig.assertQuiet()
  }

  @Test
  fun aForgetCancelledWhileItStopsTheEngineStillStopsIt() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    val lease = old.lease(T1)
    rig.pass(2_000)
    rig.disk.holding = true
    val saving = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { old.saveDraft(T1, 1, "typed while forgetting") }
    val forget = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.storage.forgetHost(env) }
    forget.cancel()
    testScheduler.runCurrent()
    rig.disk.release()
    forget.join()
    saving.await()
    rig.storage.forgetHost(env)
    assertNull(rig.storage.user.registration(env))
    assertNull(rig.storage.user.draft(env, T1))
    thread.happen(lifecycle.event(73))
    rig.pass(200)
    assertEquals(0, thread.openStreams)
    assertEquals(Seq(70), lease.view.value.state?.cursor)
    rig.assertQuiet()
  }

  @Test
  fun aMessageTheHostAcceptedIsNotSentAgainAfterARepairThatWasCancelled() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    rig.start()
    val env = EnvironmentId("e1")
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.host.faults.delay(150) { it.tag == "Exit" && it.text.contains("\"sequence\"") }
    assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("delivered", emptyList(), SendMode.Auto, 1))).result)
    rig.pass(15)
    rig.disk.holding = true
    rig.pass(500)
    val pairing = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.storage.pair("e1") }
    pairing.cancel()
    testScheduler.runCurrent()
    rig.disk.release()
    pairing.join()
    rig.restart()
    rig.pass(2_000)
    assertEquals(1, rig.host.requestsFor(CommandLedger.DISPATCH).size)
    assertEquals(1, rig.ledger.committed.size)
    assertEquals(emptyList(), rig.storage.user.operations(env))
    rig.assertQuiet()
  }

  @Test
  fun aForgetWhoseEngineScopeEndsMidShutdownReturnsAndLeavesStorageUsable() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    val parent = Job(backgroundScope.coroutineContext[Job])
    rig.scope = backgroundScope + parent
    rig.start()
    val env = EnvironmentId("e1")
    rig.owners.holding = true
    val forget = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.storage.forgetHost(env) }
    testScheduler.runCurrent()
    parent.cancel()
    rig.owners.release()
    rig.pass(1_000)
    assertTrue(forget.isCompleted)
    assertNull(rig.storage.user.registration(env))
    assertEquals(EnvironmentId("e2"), rig.storage.pair("e2").owner.env)
  }

  @Test
  fun aSendWhoseEngineScopeEndsBeforeItIsHandledStillAnswersItsCaller() = runTest {
    val rig = EngineRig(this)
    val parent = Job(backgroundScope.coroutineContext[Job])
    rig.scope = backgroundScope + parent
    rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(5_000)
    val sending = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { lease.submit(ThreadIntent.Send("draft", emptyList(), SendMode.Auto, 1)) } }
    backgroundScope.launch { parent.cancel() }
    rig.pass(1_000)
    assertTrue(sending.isCompleted)
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveThatArrivesLateFromAForgottenHostNeverBringsItsTextBack() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val env = EnvironmentId("e1")
    val old = rig.engine
    assertTrue(old.saveDraft(T1, 1, "old"))
    rig.storage.forgetHost(env)
    assertNull(rig.storage.user.draft(env, T1))
    assertFalse(old.saveDraft(T1, 2, "typed before forgetting, saved late"))
    rig.repair()
    assertNull(rig.storage.user.draft(env, T1))
    rig.assertQuiet()
  }

  private fun EngineRig.responds() = dispatches().map { it.payload }.filter { it.string("type") == "runtime-request.respond" }

  private fun ThreadLease.respond(operation: OperationId, decision: ApprovalDecision) =
    submit(operation, ThreadIntent.Respond(rq1, assertNotNull(RequestShown.of(view.value.live(), rq1)), decision, null, model.value.requests.singleOrNull { it.request == rq1 }?.operation))

  private fun ThreadLease.operation(id: OperationId): OperationModel =
    model.value.let { shown -> shown.requests.mapNotNull { it.operation } + listOfNotNull(shown.stop?.operation) + shown.operations }.single { it.id == id }

  private suspend fun ThreadLease.discard(id: OperationId): IntentResult = submit(ThreadIntent.Discard(operation(id)))

  private suspend fun ThreadLease.tap(decision: ApprovalDecision): IntentResult = respond(OperationId(freshTap()), decision).await()

  private var taps = 0

  private fun freshTap() = "tap-${++taps}"

  @Test
  fun aSecondTapAfterAnOlderReceiptsSnapshotSendsNoSecondCommand() = runTest {
    val (rig, _, lease) = unansweredApproval()
    rig.host.latencyMs = 50
    val message = lease.submit(OperationId("message"), ThreadIntent.Send("meanwhile", emptyList(), SendMode.Auto, 1))
    rig.testRunCurrent()
    rig.owners.holding = true
    val first = lease.respond(OperationId("first"), ApprovalDecision.Accept)
    rig.pass(500)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[OperationId("message")]?.status)
    assertFalse(OperationId("first") in rig.engine.receipts.value, "this snapshot reaches the owner after the first tap and does not hold it")
    rig.disk.holding = true
    rig.owners.release()
    rig.pass(100)
    assertFalse(first.isCompleted, "the first decision is still being stored")
    val storing = lease.model.value.requests.single { it.request == rq1 }
    assertEquals(OperationId("first") to OperationPhase.Sending, storing.operation?.let { it.id to it.phase }, "the card shows the decision it is storing")
    assertFalse(storing.answerable)
    val second = lease.respond(OperationId("second"), ApprovalDecision.Decline)
    val third = lease.respond(OperationId("third"), ApprovalDecision.Accept)
    rig.pass(100)
    assertEquals(IntentResult.Issued(OperationId("first")), second.takeIf { it.isCompleted }?.await(), "the owner still holds the key the older snapshot lacks")
    assertEquals(IntentResult.Issued(OperationId("first")), third.takeIf { it.isCompleted }?.await())
    rig.disk.release()
    rig.pass(1_000)
    assertIs<IntentResult.Sent>(message.await())
    assertEquals(IntentResult.Issued(OperationId("first")), first.await())
    assertEquals(IntentResult.Issued(OperationId("first")), second.await())
    assertEquals(IntentResult.Issued(OperationId("first")), third.await())
    assertEquals(1, rig.responds().size)
    rig.assertQuiet()
  }

  @Test
  fun aDecisionTheHostTookIsNotShownOnceItsRequestResolves() = runTest {
    val (rig, thread, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    assertEquals(IntentResult.Retried(Reopened.Going), lease.submit(ThreadIntent.Retry(allow)))
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[allow]?.status)
    thread.happen(lifecycle.event(113).replacing("event", "payload", "status", value = "resolved").at(125))
    rig.pass(100)
    val model = lease.model.value
    assertTrue(model.requests.none { it.request == rq1 })
    assertEquals(emptyList(), model.operations.map { it.id to it.phase }, "a decision the host took is never left showing as sending")
    rig.assertQuiet()
  }

  @Test
  fun aDiscardOrAChoiceMadeOnAnOlderModelIsRefusedOnceTheDecisionWentOutAgain() = runTest {
    val (rig, _, lease) = unansweredApproval()
    var refusals = 2
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && refusals-- > 0) CommandLedger.refusal(request) else null }
    val allow = assertIs<IntentResult.Issued>(lease.tap(ApprovalDecision.Accept)).operation
    rig.pass(1_000)
    val seen = lease.operation(allow)
    assertEquals(OperationPhase.Rejected to true, seen.phase to seen.canDiscard)
    assertEquals(IntentResult.Retried(Reopened.Going), lease.submit(ThreadIntent.Retry(allow)))
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[allow]?.status)
    assertEquals(2, rig.responds().size)

    assertEquals(IntentResult.UnknownOperation, lease.submit(ThreadIntent.Discard(seen)), "the screen showed the attempt before the retry")
    val shown = assertNotNull(RequestShown.of(lease.view.value.live(), rq1))
    assertEquals(IntentResult.Issued(allow), lease.submit(ThreadIntent.Respond(rq1, shown, ApprovalDecision.Decline, null, seen)))
    rig.pass(1_000)
    assertEquals(2, rig.responds().size)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[allow]?.status)

    val decline = assertIs<IntentResult.Issued>(lease.tap(ApprovalDecision.Decline)).operation
    assertNotEquals(allow, decline)
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[decline]?.status)
    assertEquals(listOf<String?>("decline"), rig.ledger.committed.values.map { it.string("decision") })
    rig.assertQuiet()
  }

  @Test
  fun aTapAfterTheOwnerWasEvictedAndReopenedSendsNoSecondCommand() = runTest {
    val (rig, _, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    lease.release()
    rig.pass(200_000)
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(ControlOutcome.RetryOffered, again.view.value.controls[allow])
    assertEquals(IntentResult.Issued(allow), again.tap(ApprovalDecision.Decline))
    rig.pass(1_000)
    assertEquals(1, rig.responds().size)
    assertEquals(IntentResult.Retried(Reopened.Going), again.tap(ApprovalDecision.Accept))
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[allow]?.status)
    assertEquals(1, rig.responds().map { it.string("commandId") }.distinct().size)
    assertEquals(listOf<String?>("accept"), rig.ledger.committed.values.map { it.string("decision") })
    rig.assertQuiet()
  }

  @Test
  fun tappingTheSameChoiceAfterALostReplySendsTheOriginalCommandIdAgain() = runTest {
    val (rig, _, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    assertEquals(IntentResult.Retried(Reopened.Going), lease.tap(ApprovalDecision.Accept))
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[allow]?.status)
    assertEquals(2, rig.responds().size)
    assertEquals(1, rig.responds().map { it.string("commandId") }.distinct().size)
    assertTrue(lease.view.value.controls.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aDifferentChoiceWaitsWhileTheFirstMayHaveLandedAndReplacesItOnceTheHostRefusedIt() = runTest {
    val (rig, _, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    assertEquals(IntentResult.Issued(allow), lease.tap(ApprovalDecision.Decline), "the first may have landed")
    rig.pass(1_000)
    assertEquals(1, rig.responds().size)

    var refused = 1
    rig.host.faults.refuseWrite = { it.contains("runtime-request.respond") && refused-- > 0 }
    assertEquals(IntentResult.Retried(Reopened.Going), lease.tap(ApprovalDecision.Accept))
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(ReceiptStatus.Uncertain, rig.engine.receipts.value[allow]?.status, "a write the socket refused proves nothing about the attempt before it")
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[allow])
    assertEquals(IntentResult.UnknownOperation, lease.discard(allow))
    assertEquals(IntentResult.Issued(allow), lease.tap(ApprovalDecision.Decline))
    rig.pass(1_000)
    assertEquals(1, rig.responds().size)

    var refusals = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && refusals-- > 0) CommandLedger.refusal(request) else null }
    assertEquals(IntentResult.Retried(Reopened.Going), lease.tap(ApprovalDecision.Accept))
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[allow]?.status)
    val decline = assertIs<IntentResult.Issued>(lease.tap(ApprovalDecision.Decline)).operation
    assertNotEquals(allow, decline)
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[decline]?.status)
    assertNull(rig.engine.receipts.value[allow])
    assertEquals(listOf<String?>("decline"), rig.ledger.committed.values.map { it.string("decision") })
    rig.assertQuiet()
  }

  @Test
  fun aChangedPromptOnTheSameStillPendingRequestKeepsTheDecisionThatMayHaveLandedAcrossEvictionAndRestart() = runTest {
    val (rig, thread, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    thread.happen(lifecycle.event(52).replacing("event", "payload", "prompt", value = "A different question").at(125))
    rig.pass(1_000)
    fun ThreadLease.assertHeld(case: String) {
      val card = model.value.requests.single { it.request == rq1 }
      val held = assertNotNull(card.operation, case)
      assertEquals(allow, held.id, case)
      assertFalse(card.answerable || held.canDiscard || held.canRetry, "$case: $held")
      assertEquals(ReceiptStatus.Uncertain, rig.engine.receipts.value[allow]?.status, case)
    }
    lease.assertHeld("after the catch-up")
    assertEquals(IntentResult.Issued(allow), lease.tap(ApprovalDecision.Decline))
    assertEquals(IntentResult.UnknownOperation, lease.discard(allow))
    rig.pass(1_000)

    lease.release()
    rig.pass(200_000)
    val evicted = rig.engine.lease(T1)
    rig.pass(1_000)
    evicted.assertHeld("after an eviction")
    assertEquals(IntentResult.Issued(allow), evicted.tap(ApprovalDecision.Decline))
    rig.pass(1_000)

    evicted.release()
    rig.restart()
    val restarted = rig.engine.lease(T1)
    rig.pass(5_000)
    restarted.assertHeld("after a restart")
    assertEquals(IntentResult.Issued(allow), restarted.tap(ApprovalDecision.Decline))
    rig.pass(1_000)
    assertEquals(1, rig.responds().size, "no second decision left while the first may have landed")

    thread.happen(lifecycle.event(113).replacing("event", "payload", "status", value = "resolved").at(126))
    rig.pass(1_000)
    assertTrue(restarted.model.value.requests.none { it.request == rq1 })
    assertEquals(1, rig.responds().size)
    assertTrue(rig.ledger.committed.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aDecisionThatMayHaveLandedIsReleasedOnceTheHostDeletesTheThread() = runTest {
    val (rig, thread, lease) = unansweredApproval()
    val allow = rig.decide(lease)
    assertEquals(ReceiptStatus.Uncertain, rig.engine.receipts.value[allow]?.status)
    thread.happen(lifecycle.event(123))
    rig.pass(1_000)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    assertEquals(ControlOutcome.Superseded, lease.view.value.controls[allow], "the thread is gone, so nothing is left for the decision to land on")
    rig.restart()
    rig.pass(5_000)
    assertEquals(null, rig.engine.receipts.value[allow]?.status, "the holder was released from storage")
    assertEquals(1, rig.responds().size)
    rig.assertQuiet()
  }

  @Test
  fun aDifferentChoiceTappedAfterTheRefusedOneWasDiscardedIsRefusedAndTheNextTapDecides() = runTest {
    val (rig, _, lease) = unansweredApproval()
    var refusals = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && refusals-- > 0) CommandLedger.refusal(request) else null }
    val allow = assertIs<IntentResult.Issued>(lease.tap(ApprovalDecision.Accept)).operation
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[allow]?.status)
    val discarded = async(start = CoroutineStart.UNDISPATCHED) { lease.discard(allow) }
    val stale = lease.respond(OperationId(freshTap()), ApprovalDecision.Decline)
    rig.pass(1_000)
    assertEquals(IntentResult.Issued(allow), discarded.await())
    assertEquals(IntentResult.UnknownOperation, stale.await(), "the choice it was to replace is gone")
    assertEquals(1, rig.responds().size)
    val decline = assertIs<IntentResult.Issued>(lease.tap(ApprovalDecision.Decline)).operation
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[decline]?.status)
    assertEquals(listOf<String?>("decline"), rig.ledger.committed.values.map { it.string("decision") })
    rig.assertQuiet()
  }

  @Test
  fun aDecisionThatCouldNotBeStoredShowsWhyFreesItsCardAndSendsNothing() = runTest {
    val (rig, _, lease) = unansweredApproval()
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO outbox")) java.io.IOException("disk full") else null }
    val tapped = lease.respond(OperationId("allow"), ApprovalDecision.Accept)
    rig.pass(1_000)
    assertTrue(tapped.isCompleted)
    val shown = lease.model.value
    assertEquals(listOf(OperationId("allow") to Refusal.Storage), shown.operations.map { it.id to it.refusal })
    assertTrue(shown.requests.single { it.request == rq1 }.answerable)
    assertTrue(rig.responds().isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun refusalsKeepTheNewestEightAndAreClearedWhenTheLastHandleCloses() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val taps = (1..10).map { OperationId("stop-$it") }
    for (tap in taps) assertEquals(IntentResult.Refused(Refusal.RunEnded), lease.submit(tap, ThreadIntent.Stop(RunId("gone"))).await())
    rig.pass(100)
    assertEquals(taps.takeLast(8), lease.model.value.operations.map { it.id })
    lease.release()
    rig.pass(1_000)
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(emptyList(), again.model.value.operations.map { it.id })
    rig.assertQuiet()
  }

  @Test
  fun aReopenBeforeTheCloseIsHandledShowsOnlyTheNewVisitsRefusals() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val old = OperationId("stop-old")
    assertEquals(IntentResult.Refused(Refusal.RunEnded), lease.submit(old, ThreadIntent.Stop(RunId("gone"))).await())
    rig.pass(100)
    assertEquals(listOf(old), lease.model.value.operations.map { it.id })
    lease.release()
    val again = rig.engine.lease(T1)
    val fresh = OperationId("stop-new")
    val refused = again.submit(fresh, ThreadIntent.Stop(RunId("gone")))
    rig.pass(1_000)
    assertEquals(IntentResult.Refused(Refusal.RunEnded), refused.await())
    assertEquals(listOf(fresh), again.model.value.operations.map { it.id })
    rig.assertQuiet()
  }

  @Test
  fun aRefusalThatArrivesAfterTheLastCloseIsShownOnTheNextVisit() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val late = OperationId("stop-late")
    val refused = lease.submit(late, ThreadIntent.Stop(RunId("gone")))
    lease.release()
    rig.pass(1_000)
    assertEquals(IntentResult.Refused(Refusal.RunEnded), refused.await())
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(listOf(late), again.model.value.operations.map { it.id })
    again.release()
    rig.pass(1_000)
    assertEquals(emptyList(), rig.engine.lease(T1).also { rig.pass(1_000) }.model.value.operations.map { it.id })
    rig.assertQuiet()
  }

  @Test
  fun anAnswerToACardThatIsNotAnswerableIsRefused() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(lifecycle.event(52).replacing("event", "payload", "prompt", value = " ").at(125))
    rig.pass(100)
    for (decision in listOf(ApprovalDecision.Accept, ApprovalDecision.Decline)) {
      assertEquals(IntentResult.Refused(Refusal.NotAnswerable), lease.tap(decision), "$decision")
    }
    rig.pass(1_000)
    assertTrue(rig.dispatches().isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aSendShowsItsRowBeforeStorageAnswersAndASecondTapThatStoresNothingLeavesNoRow() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    fun pendingRows() = lease.model.value.rows.filterIsInstance<UserMessageRow>().filter { it.delivery is Delivery.Pending }
    rig.disk.holding = true
    val first = async { lease.submit(ThreadIntent.Send("queued", emptyList(), SendMode.Queue, 1)) }
    val again = async { lease.submit(ThreadIntent.Send("queued", emptyList(), SendMode.Queue, 1)) }
    rig.pass(10)
    assertFalse(first.isCompleted)
    assertEquals(listOf("queued", "queued"), pendingRows().map { it.text }, "each tap shows its row before storage answers")
    assertEquals(SendTarget.Queue, (pendingRows().first().delivery as? Delivery.Pending)?.target)
    rig.disk.release()
    rig.pass(100)
    val stored = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(first.await()).result).operation.id
    assertEquals(SubmitResult.Duplicate(stored), assertIs<IntentResult.Sent>(again.await()).result)
    rig.pass(100)
    assertEquals(listOf(stored), pendingRows().map { (it.delivery as? Delivery.Pending)?.operation?.id })
    rig.assertQuiet()
  }

  @Test
  fun aHeldSteerWithAFileShowsItsTargetAndItsFileAfterARestart() = runTest {
    val rig = EngineRig(this)
    val ask = "Make the settings screen load faster on a cold start, it is slow today\nand keep the layout"
    val m1 =
      lifecycle.event(69).replacing("event", "payload", "id", value = "m1").replacing("event", "payload", "role", value = "user")
        .replacing("event", "payload", "createdBy", value = "user").replacing("event", "payload", "text", value = ask)
        .replacing("event", "payload", "streaming", value = false).at(71)
    rig.thread(lifecycle, through = 70).happened += m1
    var refusals = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "message.dispatch" && refusals-- > 0) CommandLedger.refusal(request) else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val file = AttachmentRef("image", "f1", "shot.png", "image/png", 2_048)
    val steer = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("faster\nplease", listOf(file), SendMode.Steer(r1), 1))).result).operation.id
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[steer]?.status)
    lease.release()
    rig.repair()
    rig.restart()
    val reopened = rig.engine.lease(T1)
    rig.pass(1_000)
    assertIs<ReceiptStatus.Held>(rig.engine.receipts.value[steer]?.status)
    val stored = json(rig.storage.user.operations(EnvironmentId("e1")).single { it.id == steer }.payload)
    val mode = assertNotNull(stored.obj("dispatchMode"))
    val messageId = assertNotNull(stored.string("messageId"))
    val rows = reopened.model.value.rows.filterIsInstance<UserMessageRow>().filter { it.key == messageId }
    val row = rows.single()
    val pending = assertIs<Delivery.Pending>(row.delivery)
    assertEquals("steer_active", mode.string("type"))
    assertEquals(SendTarget.Steer(RunId(assertNotNull(mode.string("targetRunId")))), pending.target)
    assertEquals(SendTarget.Steer(r1), pending.target)
    assertEquals(steer to OperationPhase.Rejected, pending.operation.id to pending.operation.phase, "the host refused it before the re-pair, and the screen still says so")
    assertEquals("faster\nplease", row.text)
    assertEquals(listOf(AttachmentChip("f1", "shot.png", "image/png", isImage = true, sizeBytes = 2_048, sentAs = 0)), row.attachments)
    assertEquals("m1", reopened.view.value.live().runs[r1.value]?.userMessageId?.value)
    assertEquals("Make the settings screen load faster on a cold start, it is", pending.targetLabel)
    rig.assertQuiet()
  }

  @Test
  fun aHeldRejectedSteerConfirmedAfterPairingAgainLeavesAfterTheCatchUp() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    var refusals = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "message.dispatch" && refusals-- > 0) CommandLedger.refusal(request) else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[steer]?.status)
    lease.release()
    rig.repair()
    assertTrue(rig.engine.confirm(steer), "it waits for the thread to catch up")
    rig.pass(60_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[steer]?.status)
    assertEquals(2, rig.dispatches().map { it.payload.string("commandId") }.distinct().size)
    assertEquals(listOf<String?>("faster"), rig.ledger.texts())
    rig.assertQuiet()
  }
}
