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
    assertEquals(IntentResult.Retried(true), lease.submit(ThreadIntent.Retry(operation)))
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
    assertEquals(IntentRefusal.RequestClosed, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Retry(operation))).reason)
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
    assertEquals(IntentRefusal.RunEnded, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Stop(r1))).reason)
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
    assertEquals(IntentRefusal.NotCurrent, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Stop(r2))).reason)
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
    assertEquals(IntentRefusal.RunEnded, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Send("faster", emptyList(), SendMode.Steer(r1), 2))).reason)
    val current = lease.send("faster", SendMode.Steer(r2), 3)
    rig.pass(1_000)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[current]?.status)
    assertEquals("r2", rig.ledger.committed.values.single().obj("dispatchMode")?.string("targetRunId"))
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
}
