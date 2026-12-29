package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.present.Refusal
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineGateTest {
  private val lifecycle = Trace("lifecycle")
  private val rq1 = RuntimeRequestId("rq1")
  private val r1 = RunId("r1")

  private fun changedCard(): JsonObject = lifecycle.event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125)

  private fun EngineRig.sent(type: String): Int = host.requestsFor(CommandLedger.DISPATCH).count { it.payload.string("type") == type }

  private fun ThreadLease.shown(): RequestShown = assertNotNull(RequestShown.of(view.value.live(), rq1))

  private fun ThreadLease.approval(): ThreadIntent.Respond = ThreadIntent.Respond(rq1, shown(), ApprovalDecision.Accept, null)

  private fun auto(text: String) = ThreadIntent.Send(text, emptyList(), SendMode.Auto, 1)

  private suspend fun TestScope.current(through: Long, rig: EngineRig = EngineRig(this)): Triple<EngineRig, HostThread, ThreadLease> {
    val thread = rig.thread(lifecycle, through)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    return Triple(rig, thread, lease)
  }

  private fun TestScope.tapBehindStorage(rig: EngineRig, lease: ThreadLease, intent: ThreadIntent): Deferred<IntentResult> {
    rig.disk.holding = true
    val earlier = backgroundScope.async { lease.submit(auto("earlier")) }
    rig.pass(10)
    val tapped = backgroundScope.async { lease.submit(intent) }
    rig.pass(50)
    assertFalse(earlier.isCompleted)
    assertFalse(tapped.isCompleted)
    return tapped
  }

  @Test
  fun aDecisionThatWaitedOnStorageIsNotSentOnceItsCardSaysSomethingElse() = runTest {
    val (rig, thread, lease) = current(through = 113)
    val seen = lease.approval()
    val tapped = tapBehindStorage(rig, lease, seen)
    thread.happen(changedCard())
    rig.pass(100)
    assertNotEquals(seen.shown, lease.shown())
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.disk.release()
    rig.pass(2_000)
    assertTrue(tapped.isCompleted, "the caller is still waiting")
    assertEquals(0, rig.sent("runtime-request.respond"), "${tapped.await()}")
    assertEquals(listOf<String?>("earlier"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aRetryOfARefusedDecisionThatWaitedOnStorageIsNotSentOnceItsCardSaysSomethingElse() = runTest {
    val (rig, thread, lease) = current(through = 113)
    rig.commandScript = { request -> CommandLedger.refusal(request) }
    val operation = assertIs<IntentResult.Issued>(lease.submit(lease.approval())).operation
    rig.pass(500)
    assertIs<ReceiptStatus.Rejected>(rig.engine.receipts.value[operation]?.status)
    rig.commandScript = { null }
    val tapped = tapBehindStorage(rig, lease, ThreadIntent.Retry(operation))
    thread.happen(changedCard())
    rig.pass(100)
    rig.disk.release()
    rig.pass(2_000)
    assertTrue(tapped.isCompleted, "the caller is still waiting")
    assertEquals(1, rig.sent("runtime-request.respond"), "${tapped.await()}")
    rig.assertQuiet()
  }

  @Test
  fun aDecisionThatWaitedOnStorageWhileItsThreadLeftMemoryAndCameBackChangedIsNotSent() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 200)
    val (_, thread, lease) = current(through = 113, rig)
    val seen = lease.approval()
    val tapped = tapBehindStorage(rig, lease, seen)
    lease.release()
    rig.pass(500)
    assertEquals(0, thread.openStreams)
    thread.happen(changedCard())
    val again = rig.engine.lease(T1)
    rig.pass(100)
    rig.disk.release()
    rig.pass(1_000)
    assertTrue(tapped.isCompleted, "the caller is still waiting")
    assertNotEquals(seen.shown, again.shown())
    assertEquals(0, rig.sent("runtime-request.respond"), "${tapped.await()}")
    rig.assertQuiet()
  }

  @Test
  fun aNewApprovalDuringStoragePreventsTheSteerFromLeaving() = runTest {
    val (rig, thread, lease) = current(through = 70)
    val tapped = tapBehindStorage(rig, lease, ThreadIntent.Send("redirect", emptyList(), SendMode.Steer(r1), 2))
    thread.happen(lifecycle.event(113))
    rig.pass(100)
    assertNotNull(lease.shown())
    rig.disk.release()
    rig.pass(2_000)
    val operation = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(tapped.await()).result).operation.id
    assertIs<ReceiptStatus.Withheld>(rig.engine.receipts.value[operation]?.status)
    assertEquals(listOf<String?>("earlier"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aRestoredSteerWithARecordedAttemptDoesNotBypassANewApproval() = runTest {
    val (rig, thread) = current(through = 70)
    val id = OperationId("redirect")
    val command = MessageCommand(T1, "Use staging", emptyList(), SendMode.Steer(r1))
    val payload = CommandWire.message(command, "command", "message")
    val grant = rig.storage.hold(rig.owner)
    rig.storage.user.submit(NewSubmission(id, grant, T1, "message", command.text, 1, "command", payload, 1, firstAttemptAtMs = 1))
    grant.release()
    thread.happen(lifecycle.event(113))
    rig.restart()
    rig.pass(5_000)
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.RequestChanged), rig.engine.receipts.value[id]?.status)
    assertEquals(0, rig.sent("message.dispatch"))
    rig.assertQuiet()
  }

  @Test
  fun aStopThatWaitedOnStorageIsNotSentOnceItsRunEnded() = runTest {
    val (rig, thread, lease) = current(through = 70)
    val tapped = tapBehindStorage(rig, lease, ThreadIntent.Stop(r1))
    thread.happen(lifecycle.event(73))
    rig.pass(100)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.disk.release()
    rig.pass(2_000)
    assertTrue(tapped.isCompleted, "the caller is still waiting")
    assertEquals(0, rig.sent("run.interrupt"), "${tapped.await()}")
    rig.assertQuiet()
  }

  @Test
  fun anApprovalOfARequestWhosePromptWasNeverShownIsRefused() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    thread.happened.removeAll { it.long("sequence") == 52L }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    val approval = lease.approval()
    assertNull(approval.shown.card)
    val answer = lease.submit(approval)
    rig.pass(500)
    assertIs<IntentResult.Refused>(answer)
    assertEquals(0, rig.sent("runtime-request.respond"))
    rig.assertQuiet()
  }

  @Test
  fun aRetryQueuedAheadOfTheNewsThatItsCardChangedIsNotSent() = runTest {
    val rig = EngineRig(this)
    rig.liveness = Liveness(replyTimeoutMs = 200)
    var unanswered = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && unanswered-- > 0) Reply.Silent else null }
    val (_, thread, lease) = current(through = 113, rig)
    val operation = assertIs<IntentResult.Issued>(lease.submit(lease.approval())).operation
    rig.pass(2_000)
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[operation])
    val tapped = tapBehindStorage(rig, lease, ThreadIntent.Retry(operation))
    thread.happen(changedCard())
    rig.pass(100)
    assertEquals(ControlOutcome.AwaitingHost, lease.view.value.controls[operation], "the request is still pending, so the decision that may have landed keeps it")
    rig.disk.release()
    rig.pass(2_000)
    assertTrue(tapped.isCompleted, "the caller is still waiting")
    assertEquals(1, rig.sent("runtime-request.respond"), "${tapped.await()}")
    assertFalse("runtime-request.respond" in rig.ledger.kinds())
    rig.assertQuiet()
  }

  @Test
  fun pairingAgainStopsTheOldGrantsEngineBeforeAnythingMoreLeavesThroughIt() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.killAll()
    rig.pass(50)
    assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(lease.submit(auto("through the old grant"))).result)
    val newer = rig.storage.pair("e1").owner
    assertTrue(newer.gen > rig.owner.gen)
    rig.pass(5_000)
    assertEquals(emptyList(), rig.host.requestsFor(CommandLedger.DISPATCH).map { it.payload.string("text") })
    assertEquals(Refusal.NotCurrent, assertIs<IntentResult.Refused>(lease.submit(auto("later"))).reason)
    assertEquals(listOf(rig.owner.gen), rig.storage.user.operations(rig.owner.env).map { it.gen }, "nothing of the old grant's engine is stored under the new grant")
  }

  @Test
  fun pairingAgainNeverWritesTheOldGrantsUnwrittenThreadsToTheCacheItDeletesNext() = runTest {
    val (rig, thread, lease) = current(through = 60)
    thread.happen(*lifecycle.through(70).filter { it.long("sequence")!! > 60 }.toTypedArray())
    rig.pass(1_000)
    assertEquals(70L, lease.view.value.live().cursor.value)
    val before = rig.storage.cacheRevisions.next()
    val newer = rig.storage.pair("e1").owner
    rig.pass(1_000)
    assertEquals(before + 1, rig.storage.cacheRevisions.next(), "the old grant wrote to the cache that pairing deletes")
    assertTrue(newer.gen > rig.owner.gen)
    rig.assertQuiet()
  }
}
