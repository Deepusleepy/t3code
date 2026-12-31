package dev.deepu.fast.core.engine

import androidx.sqlite.execSQL
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineDispatchSafetyTest {
  private val lifecycle = Trace("lifecycle")
  private val t2 = ThreadId("t2")
  private val rq1 = RuntimeRequestId("rq1")
  private val r1 = RunId("r1")

  private fun run(id: String, status: String, sequence: Long): JsonObject =
    lifecycle.event(68).replacing("event", "payload", "id", value = id).replacing("event", "payload", "status", value = status).at(sequence)

  private fun card(prompt: String, sequence: Long): JsonObject = lifecycle.event(52).replacing("event", "payload", "prompt", value = prompt).at(sequence)

  private fun EngineRig.dispatches() = host.requestsFor(CommandLedger.DISPATCH)

  private fun EngineRig.commandIds(): List<String?> = dispatches().map { it.payload.string("commandId") }.distinct()

  private fun EngineRig.status(operation: OperationId): ReceiptStatus? = engine.receipts.value[operation]?.status

  private suspend fun ThreadLease.send(text: String, mode: SendMode, revision: Long): OperationId =
    assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(submit(ThreadIntent.Send(text, emptyList(), mode, revision))).result).operation.id

  private suspend fun ThreadLease.approve(): IntentResult =
    submit(ThreadIntent.Respond(RuntimeRequestId("rq1"), assertNotNull(RequestShown.of(view.value.live(), RuntimeRequestId("rq1"))), ApprovalDecision.Accept, null))

  private suspend fun TestScope.steerWhoseReplyWasLostAndWhoseRunThenEnded(): Triple<EngineRig, ThreadLease, OperationId> {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.thread(lifecycle, through = 60, id = t2)
    rig.host.faults.drop { it.connection == 0 && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(100)
    assertEquals(1, rig.ledger.committed.size)
    thread.happen(lifecycle.event(73))
    rig.pass(100)
    rig.host.killAll()
    rig.pass(60_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    return Triple(rig, lease, steer)
  }

  @Test
  fun aSendOnASocketThatWentSilentReconnectsWithinSecondsAndLandsOnce() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.faults.drop { it.connection == 0 }
    rig.pass(6_000)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.pass(3_000)
    assertEquals(2, rig.host.connections.size, "an action on a silent socket finds out within seconds")
    rig.pass(5_000)
    assertEquals(ReceiptStatus.Accepted, rig.status(steer))
    assertEquals(1, rig.ledger.committed.size)
    rig.assertQuiet()
  }

  @Test
  fun aSteerThatMayHaveLandedStaysUnconfirmedUnderItsOneCommandIdThroughARestartAndATap() = runTest {
    val (rig, _, steer) = steerWhoseReplyWasLostAndWhoseRunThenEnded()
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), rig.status(steer))
    rig.threads.getValue("t1").answers = false
    rig.restart()
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), rig.status(steer))
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.threads.getValue("t1").answers = true
    rig.host.killAll()
    rig.pass(60_000)
    assertEquals(Freshness.Current, again.view.value.freshness)
    assertEquals(IntentResult.Retried(Reopened.Unknown), again.submit(ThreadIntent.Retry(steer)))
    rig.pass(60_000)
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), rig.status(steer))
    assertEquals(1, rig.dispatches().size)
    assertEquals(1, rig.ledger.committed.size)
    rig.assertQuiet()
  }

  @Test
  fun aSteerTheUserWasToldWillNotBeSentIsStillWithheldAfterARestartBeforeItsThreadCaughtUp() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.killAll()
    rig.pass(50)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    thread.happen(lifecycle.event(73))
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.status(steer))
    thread.answers = false
    rig.restart()
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.status(steer))
    rig.pass(60_000)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.status(steer))
    assertTrue(rig.dispatches().isEmpty(), "${rig.dispatches()}")
  }

  @Test
  fun aSteerWhoseWithheldStatusCouldNotBeStoredIsNotShownWithheldAndIsStoredSoOnceItCanBe() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.host.killAll()
    rig.pass(50)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    withConnection(rig.temp.paths.user) { it.execSQL("CREATE TRIGGER no_terminal_status BEFORE UPDATE OF status ON outbox BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    thread.happen(lifecycle.event(73))
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(rig.errors.any { "disk says no" in it.toString() }, "the failed write is reported: ${rig.errors}")
    val stored = rig.storage.user.operations(rig.owner.env).single().status
    assertEquals(stored, rig.status(steer), "what the user is told is what is stored")
    withConnection(rig.temp.paths.user) { it.execSQL("DROP TRIGGER no_terminal_status") }
    rig.errors.clear()
    rig.restart()
    rig.pass(5_000)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.status(steer))
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.storage.user.operations(rig.owner.env).single().status)
    assertTrue(rig.dispatches().isEmpty(), "${rig.dispatches()}")
    rig.assertQuiet()
  }

  private suspend fun TestScope.steerIntoAThreadThisGrantIsThenDenied(mayHaveLeft: Boolean): Triple<EngineRig, HostThread, OperationId> {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.host.faults.drop { it.connection == 0 && it.tag == "Exit" }
    if (!mayHaveLeft) {
      rig.host.killAll()
      rig.pass(50)
    }
    thread.refusal = json("""{"_tag":"EnvironmentAuthorizationError"}""")
    val steer = lease.send("for r1", SendMode.Steer(r1), 1)
    rig.pass(100)
    if (mayHaveLeft) rig.host.killAll()
    rig.pass(2_000)
    assertEquals(Freshness.Forbidden, lease.view.value.freshness)
    assertEquals(WaitReason.AccessDenied, rig.engine.receipts.value[steer]?.waitingOn, "the receipt says what the message waits on")
    return Triple(rig, thread, steer)
  }

  @Test
  fun aSteerIntoAThreadThisGrantWasDeniedWaitsAndIsNeverCalledWithheld() = runTest {
    val (rig, thread, steer) = steerIntoAThreadThisGrantIsThenDenied(mayHaveLeft = false)
    assertEquals(ReceiptStatus.Saved, rig.status(steer))
    assertTrue(rig.dispatches().isEmpty())
    thread.refusal = null
    rig.restart()
    rig.pass(5_000)
    assertEquals(ReceiptStatus.Accepted, rig.status(steer))
    assertEquals(listOf<String?>("for r1"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aSteerThatMayHaveLandedInAThreadThisGrantWasDeniedIsNeverCalledUnconfirmed() = runTest {
    val (rig, thread, steer) = steerIntoAThreadThisGrantIsThenDenied(mayHaveLeft = true)
    assertEquals(ReceiptStatus.Uncertain, rig.status(steer))
    assertEquals(1, rig.dispatches().size)
    thread.refusal = null
    rig.restart()
    rig.pass(5_000)
    assertEquals(ReceiptStatus.Accepted, rig.status(steer))
    assertEquals(1, rig.commandIds().size)
    assertEquals(listOf<String?>("for r1"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aSteerThatMayHaveLandedKeepsItsOneCommandIdWhenConfirmedAfterPairingAgain() = runTest {
    val (rig, lease, steer) = steerWhoseReplyWasLostAndWhoseRunThenEnded()
    lease.release()
    rig.repair()
    rig.pass(1_000)
    rig.engine.confirm(steer)
    rig.pass(60_000)
    assertEquals(1, rig.ledger.committed.size)
    assertEquals(1, rig.commandIds().size)
    rig.assertQuiet()
  }

  @Test
  fun anOperationCannotBeRetriedThroughAnotherThread() = runTest {
    val (rig, lease, steer) = steerWhoseReplyWasLostAndWhoseRunThenEnded()
    lease.release()
    rig.pass(200_000)
    val other = rig.engine.lease(t2)
    rig.pass(1_000)
    assertEquals(IntentResult.UnknownOperation, other.submit(ThreadIntent.Retry(steer)))
    rig.pass(60_000)
    assertEquals(1, rig.ledger.committed.size)
    assertEquals(1, rig.commandIds().size)
    rig.assertQuiet()
  }

  @Test
  fun aSteerTappedWhileTheThreadCatchesUpWaitsAndNeverLeavesForARunThatEndedMeanwhile() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.killAll()
    thread.happen(lifecycle.event(73))
    rig.host.faults.delay(2_000) { it.connection == 1 && it.tag == "Chunk" && !it.text.contains("serverVersion") }
    rig.pass(1_000)
    assertEquals(Freshness.Syncing, lease.view.value.freshness)
    lease.submit(ThreadIntent.Send("faster", emptyList(), SendMode.Steer(r1), 1))
    rig.pass(10_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(rig.dispatches().isEmpty(), "${rig.dispatches()}")
    rig.assertQuiet()
  }

  @Test
  fun aSteerSavedOfflineIsNotSentAfterARestartForARunThatEndedEvenWithNoScreenOpen() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    lease.send("faster", SendMode.Steer(r1), 1)
    thread.happen(lifecycle.event(73))
    rig.host.refuseUpgrades = null
    rig.restart()
    rig.pass(60_000)
    assertTrue(rig.dispatches().isEmpty(), "${rig.dispatches()}")
    rig.assertQuiet()
  }

  @Test
  fun aSteerSavedOfflineLeavesAfterARestartOnlyOnceItsThreadCaughtUpWithNoScreenOpen() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    val steer = lease.send("faster", SendMode.Steer(r1), 1)
    rig.host.refuseUpgrades = null
    rig.restart()
    val asksBefore = thread.asks.size
    rig.pass(60_000)
    assertEquals(ReceiptStatus.Accepted, rig.status(steer))
    assertEquals(asksBefore + 1, thread.asks.size)
    val order = rig.host.requests.filter { it.connection == rig.host.connections.last().index }.map { it.tag }
    assertTrue(order.indexOf(SubscribeWire.THREAD) in 0 until order.indexOf(CommandLedger.DISPATCH), "$order")
    assertEquals(listOf<String?>("faster"), rig.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun aRefusedApprovalIsNotSentAgainOnceItsCardSaysSomethingElse() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    var refusals = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && refusals-- > 0) CommandLedger.refusal(request) else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val operation = assertIs<IntentResult.Issued>(lease.approve()).operation
    rig.pass(1_000)
    assertIs<ReceiptStatus.Rejected>(rig.status(operation))
    thread.happen(card("Delete the branch?", 125))
    rig.pass(100)
    assertEquals(Refusal.RequestChanged, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Retry(operation))).reason)
    rig.pass(1_000)
    assertTrue(rig.ledger.committed.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun anUnansweredApprovalIsNotSentAgainOnceItsThreadLeftMemoryAndItsCardSaysSomethingElse() = runTest {
    val rig = EngineRig(this)
    rig.liveness = Liveness(replyTimeoutMs = 200)
    val thread = rig.thread(lifecycle, through = 113)
    var unanswered = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && unanswered-- > 0) Reply.Silent else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val operation = assertIs<IntentResult.Issued>(lease.approve()).operation
    rig.pass(2_000)
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[operation])
    lease.release()
    rig.pass(200_000)
    thread.happen(card("Delete the branch?", 125))
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(Refusal.RequestChanged, assertIs<IntentResult.Refused>(again.submit(ThreadIntent.Retry(operation))).reason)
    rig.pass(1_000)
    assertTrue(rig.ledger.committed.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun twoCardsThatHashAlikeAreStillDifferentCards() = runTest {
    assertEquals("Delete Aa?".hashCode(), "Delete BB?".hashCode())
    val rig = EngineRig(this)
    rig.liveness = Liveness(replyTimeoutMs = 200)
    val thread = rig.thread(lifecycle, through = 113)
    thread.happened += card("Delete Aa?", 125)
    var unanswered = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && unanswered-- > 0) Reply.Silent else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val operation = assertIs<IntentResult.Issued>(lease.approve()).operation
    rig.pass(2_000)
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[operation])
    thread.happen(card("Delete BB?", 126))
    rig.pass(100)
    assertEquals(Refusal.RequestChanged, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Retry(operation))).reason)
    rig.pass(1_000)
    assertTrue(rig.ledger.committed.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun anAnswerTheUserMayStillSendAgainOutlivesAnyNumberOfSettledMessages() = runTest {
    val rig = EngineRig(this)
    rig.liveness = Liveness(replyTimeoutMs = 200)
    rig.thread(lifecycle, through = 113)
    var unanswered = 1
    rig.commandScript = { request -> if (request.payload.string("type") == "runtime-request.respond" && unanswered-- > 0) Reply.Silent else null }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val operation = assertIs<IntentResult.Issued>(lease.approve()).operation
    rig.pass(2_000)
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[operation])
    repeat(70) { index ->
      lease.send("message $index", SendMode.Auto, index + 1L)
      rig.pass(20)
    }
    assertEquals(70, rig.ledger.texts().size)
    assertEquals(ReceiptStatus.Uncertain, rig.status(operation))
    assertEquals(ControlOutcome.RetryOffered, lease.view.value.controls[operation])
    assertEquals(IntentResult.Retried(Reopened.Going), lease.submit(ThreadIntent.Retry(operation)))
    rig.pass(1_000)
    assertEquals(1, rig.ledger.committed.values.count { it.string("type") == "runtime-request.respond" })
    assertEquals(null, lease.view.value.controls[operation])
    rig.assertQuiet()
  }

  @Test
  fun aSendThatCannotBeStoredAnswersItsCallerWithTheFailure() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.driver.failNextWrite = IOException("disk full")
    val answer = backgroundScope.async { runCatching { lease.submit(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1)) } }
    rig.pass(1_000)
    assertTrue(answer.isCompleted, "the caller is still waiting")
    assertIs<IOException>(answer.await().exceptionOrNull())
    assertTrue(rig.dispatches().isEmpty())
  }

  @Test
  fun aRequestThroughAThreadThatLeftMemoryOrAnEngineThatClosedIsAnsweredAndNeverLeftWaiting() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 1_000)
    rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.release()
    rig.pass(5_000)
    val hello = ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1)
    val throughAThreadThatLeft = backgroundScope.async { lease.submit(hello) }
    rig.pass(1_000)
    assertTrue(throughAThreadThatLeft.isCompleted, "the caller is still waiting")
    assertEquals(Refusal.NotCurrent, assertIs<IntentResult.Refused>(throughAThreadThatLeft.await()).reason)
    rig.engine.close()
    assertNull(rig.engine.open(T1))
    assertTrue(rig.dispatches().isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aStopForARunThatIsOnlyQueuedIsRefused() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(run("r1", "queued", 71))
    rig.pass(100)
    assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Stop(r1)))
    rig.pass(1_000)
    assertTrue(rig.dispatches().isEmpty())
    rig.assertQuiet()
  }

  private fun queued(id: String, sequence: Long, held: Boolean): JsonObject =
    run(id, "queued", sequence).replacing("event", "payload", "queueHeld", value = held).replacing("event", "payload", "queuePosition", value = 0L)

  private fun EngineRig.resumeIds(): List<String?> = dispatches().filter { it.payload.string("type") == "queue.resume" }.map { it.payload.string("commandId") }.distinct()

  @Test
  fun everyHoldOfTheQueueResumesOnceEvenWhenTappedTwice() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    val tap = async { lease.submit(ThreadIntent.ResumeQueue()) }
    val doubleTap = async { lease.submit(ThreadIntent.ResumeQueue()) }
    rig.pass(100)
    assertEquals(assertIs<IntentResult.Issued>(tap.await()).operation, assertIs<IntentResult.Issued>(doubleTap.await()).operation)
    assertEquals(1, rig.resumeIds().size, "a double tap during the first flight sends one resume")
    thread.happen(run("rb", "running", 75), run("rb", "completed", 76), queued("rd", 77, held = true))
    rig.pass(1_000)
    assertIs<IntentResult.Issued>(lease.submit(ThreadIntent.ResumeQueue()))
    rig.pass(100)
    val resumes = rig.resumeIds()
    assertEquals(2, resumes.size, "the second hold resumes with its own command")
    assertTrue(resumes.none { it == null })
    rig.assertQuiet()
  }

  private fun EngineRig.messages() = dispatches().filter { it.payload.string("type") == "message.dispatch" }

  @Test
  fun aSendThatWouldStartPausedMessagesTheUserNeverSawWaitsForATap() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    val send = lease.send("go", SendMode.Auto, 1)
    rig.pass(1_000)
    assertTrue(rig.messages().isEmpty(), "the composer never showed the paused message this send would start")
    assertEquals(WaitReason.WouldStartPaused, rig.engine.receipts.value[send]?.waitingOn)
    lease.tap(lease.shown(send))
    rig.pass(100)
    assertEquals(1, rig.messages().size, "a tap on the warning sends it anyway")
    rig.assertQuiet()
  }

  @Test
  fun aSendWhoseComposerShowedThePausedMessagesGoesAtOnce() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    assertEquals(1, lease.model.value.composer.releasesHeld)
    lease.submit(ThreadIntent.Send("go", emptyList(), SendMode.Auto, 1, pausedSeen = setOf(RunId("rb"))))
    rig.pass(100)
    assertEquals(1, rig.messages().size)
    rig.assertQuiet()
  }

  @Test
  fun aSendThatMayHaveLandedGoesAgainUnderItsOwnIdEvenOnceSomethingPaused() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.host.faults.drop { it.connection == 0 && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.send("go", SendMode.Auto, 1)
    rig.pass(100)
    assertEquals(1, rig.messages().size)
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    rig.host.killAll()
    rig.pass(60_000)
    assertEquals(1, rig.messages().mapNotNull { it.payload.string("commandId") }.distinct().size)
    assertTrue(rig.messages().size > 1, "the resend of a send that may have landed is never held back")
    rig.assertQuiet()
  }

  private fun ThreadLease.shown(operation: OperationId): OperationModel =
    model.value.rows.filterIsInstance<UserMessageRow>().mapNotNull { (it.delivery as? Delivery.Pending)?.operation }.single { it.id == operation }

  private suspend fun ThreadLease.tap(row: OperationModel) {
    assertTrue(row.canRetry)
    assertIs<IntentResult.Retried>(submit(ThreadIntent.Retry(row)))
  }

  @Test
  fun aRetryTapStartsOnlyThePausedMessagesItsOwnRowWarnedAbout() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(queued("ra", 74, held = true))
    rig.pass(100)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(100)
    val sent = lease.submit(ThreadIntent.Send("go", emptyList(), SendMode.Auto, 1, pausedSeen = setOf(RunId("ra"))))
    val send = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(sent).result).operation.id
    rig.pass(100)
    val offline = lease.shown(send)
    assertEquals(WaitReason.NoSession, offline.waitingOn)
    thread.happen(queued("rb", 75, held = true))
    rig.host.refuseUpgrades = null
    rig.pass(60_000)
    assertEquals(WaitReason.WouldStartPaused, rig.engine.receipts.value[send]?.waitingOn)
    lease.tap(offline)
    rig.pass(1_000)
    assertTrue(rig.messages().isEmpty(), "a tap on a row that warned of nothing starts nothing paused")
    val warned = lease.shown(send)
    assertEquals(WaitReason.WouldStartPaused, warned.waitingOn)
    assertEquals(setOf(RunId("ra"), RunId("rb")), warned.startsPaused)
    thread.happen(queued("rd", 76, held = true))
    rig.pass(100)
    lease.tap(warned)
    rig.pass(1_000)
    assertTrue(rig.messages().isEmpty(), "a pause that appeared after the warning needs a tap of its own")
    lease.tap(lease.shown(send))
    rig.pass(1_000)
    assertEquals(1, rig.messages().size, "a tap on the warning that names every paused message sends it")
    rig.assertQuiet()
  }

  @Test
  fun aSendBesidePausedWorkIntoAThreadWhoseStreamGaveUpGoesByWhatTheThreadLastShowed() = runTest {
    val rig = EngineRig(this)
    rig.limits = StreamLimits(maxFaults = 2)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    thread.refusal = json("""{"_tag":"ThreadUnavailable"}""")
    thread.endStreams()
    rig.pass(100)
    assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("go", emptyList(), SendMode.Auto, 1, pausedSeen = setOf(RunId("rb")))))
    rig.pass(100)
    assertTrue(rig.messages().isEmpty(), "while the thread may still catch up, a send beside paused work waits for it")
    rig.pass(60_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertEquals(1, rig.messages().size, "a thread that gave up is judged by what it last showed")
    rig.assertQuiet()
  }

  @Test
  fun aSendIntoAThreadWhoseStreamGaveUpWarnsOfPausedWorkItLastShowedAndATapSendsIt() = runTest {
    val rig = EngineRig(this)
    rig.limits = StreamLimits(maxFaults = 2)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.refusal = json("""{"_tag":"ThreadUnavailable"}""")
    thread.happen(queued("rb", 74, held = true))
    rig.pass(100)
    thread.endStreams()
    rig.pass(100)
    val send = lease.send("go", SendMode.Auto, 1)
    rig.pass(60_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertTrue(rig.messages().isEmpty())
    val warned = lease.shown(send)
    assertEquals(WaitReason.WouldStartPaused, warned.waitingOn)
    lease.tap(warned)
    rig.pass(60_000)
    assertEquals(1, rig.messages().size, "a tap on the warning sends it though the thread never catches up")
    rig.assertQuiet()
  }

  @Test
  fun aSendWithNoPausedWorkShownOrKnownGoesWithoutWaitingForTheThreadToCatchUp() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 73)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.refusal = json("""{"_tag":"ThreadUnavailable"}""")
    thread.endStreams()
    rig.pass(100)
    assertNotEquals<Freshness>(Freshness.Current, lease.view.value.freshness)
    lease.send("go", SendMode.Auto, 1)
    rig.pass(100)
    assertEquals(1, rig.messages().size)
    rig.assertQuiet()
  }

  @Test
  fun aRejectedSkillOffersConsentForTheObservedAttemptAndDispatchesOnlyAfterConfirmation() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    thread.happen(run("r1", "running", 71).replacing("event", "payload", "activeAttemptId", value = "a1"), queued("q", 72, false))
    rig.commandScript = { request ->
      if (request.payload.string("type") == "queued-message.promote-to-steer" && request.payload.string("restartForSkillAttemptId") == null)
        Reply.Fail(CommandLedger.refusal(request).error.replacing("code", value = "skill_requires_new_turn"))
      else null
    }
    rig.start()
    val lease = rig.engine.lease(T1)
    val models = rig.models(lease)
    rig.pass(1_000)
    val send = ThreadIntent.SendQueued(RunId("q"), r1)
    val id = assertIs<IntentResult.Issued>(lease.submit(send)).operation
    rig.pass(1_000)
    val prompt = models.last().operations.single { it.id == id }
    assertTrue(prompt.canRestartSkill)
    assertNull(prompt.skill?.restartForSkillAttemptId)
    assertEquals(1, rig.dispatches().count { it.payload.string("type") == "queued-message.promote-to-steer" })
    val consent = prompt.confirmSkillRestart()
    assertIs<IntentResult.Issued>(lease.submit(send.copy(seen = consent, restartForSkillAttemptId = consent.skill?.restartForSkillAttemptId)))
    rig.pass(1_000)
    assertEquals(listOf(null, "a1"), rig.dispatches().filter { it.payload.string("type") == "queued-message.promote-to-steer" }.map { it.payload.string("restartForSkillAttemptId") })
    rig.assertQuiet()
  }
}
