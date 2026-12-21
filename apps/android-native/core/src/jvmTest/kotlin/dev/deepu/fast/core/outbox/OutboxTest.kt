package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.engine.ConnectFailure
import dev.deepu.fast.core.engine.blob.ThreadBlob
import dev.deepu.fast.core.engine.blob.Out
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.present.SendTarget
import dev.deepu.fast.core.MessageId
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.CountedDispatcher
import dev.deepu.fast.core.engine.HeldDispatcher
import dev.deepu.fast.core.engine.plus
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Operations
import dev.deepu.fast.core.present.mayHaveLanded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class OutboxTest {
  private val env = EnvironmentId("e1")
  private val t1 = ThreadId("t1")
  private val t2 = ThreadId("t2")

  private companion object {
    const val SESSION = 1L
  }

  private class Rig(val storage: Storage, val outbox: Outbox, val gen: Long, val temp: TempStorage?, val errors: List<Throwable>)

  private suspend fun TestScope.rig(storage: Storage? = null, driver: CountingDriver = CountingDriver(), gate: DispatchGate = DispatchGate { _, _ -> GateAnswer.Go }): Rig {
    val temp = if (storage == null) TempStorage() else null
    val opened = storage ?: temp!!.open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver)
    val gen = opened.user.registration(env)?.owner?.gen ?: opened.pair("e1").owner.gen
    val errors = ArrayList<Throwable>()
    val outbox = Outbox.open(opened.hold(Owner(env, gen)), opened.user, backgroundScope, { testScheduler.currentTime }, errors::add, gate)
    return Rig(opened, outbox, gen, temp, errors)
  }

  private fun TestScope.link(host: FakeHost, rig: Rig, replyTimeoutMs: Long = 2_000): Job =
    backgroundScope.launch {
      while (true) {
        val session =
          try {
            WireSession.open(host, "ws://host/ws", emptyList(), backgroundScope, { testScheduler.currentTime }, Liveness(replyTimeoutMs = replyTimeoutMs))
          } catch (refused: ConnectFailure) {
            null
          }
        if (session != null) {
          try {
            rig.outbox.connect(session.commands, SESSION)
            session.ended.await()
          } finally {
            rig.outbox.disconnect()
            session.close()
          }
        }
        delay(100)
      }
    }

  private suspend fun TestScope.session(host: FakeHost) =
    WireSession.open(host, "ws://host/ws", emptyList(), backgroundScope, { testScheduler.currentTime }, Liveness(replyTimeoutMs = 60_000))

  private fun port(session: WireSession) = session.commands

  private fun TestScope.replying(reply: suspend (String) -> DispatchOutcome) = CommandPort { payload -> backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { reply(payload) } }

  private class CountingPort(private val inner: CommandPort) : CommandPort {
    var dispatches = 0

    override fun dispatch(payload: String): Deferred<DispatchOutcome> {
      dispatches++
      return inner.dispatch(payload)
    }
  }

  private fun TestScope.settle() {
    testScheduler.advanceTimeBy(50)
    runCurrent()
  }

  private suspend fun Outbox.awaitStatus(id: OperationId, status: ReceiptStatus) = withTimeout(60_000) { receipts.first { it[id]?.status == status } }

  private fun Outbox.status(id: OperationId) = receipts.value[id]?.status

  private suspend fun Outbox.message(text: String, revision: Long, thread: ThreadId = t1, mode: SendMode = SendMode.Auto): OperationId =
    (send(MessageCommand(thread, text, emptyList(), mode), revision).await() as SubmitResult.Submitted).operation.id

  private fun Outbox.send(command: MessageCommand, revision: Long) = send(OperationId(freshId()), freshId(), command, revision)

  private fun Outbox.control(command: ControlCommand, shown: RequestShown?, session: Long, replaces: Seen? = null) = control(OperationId(freshId()), command, shown, session, replaces)

  private suspend fun Outbox.issue(command: ControlCommand): OperationId = (control(command, null, SESSION).await() as ControlResult.Stored).id

  private suspend fun Outbox.tap(id: OperationId): Boolean = retry(id, receipts.value[id]?.thread ?: t1, SESSION).await() == Reopened.Going

  private fun Outbox.seen(id: OperationId) = Seen(id, receipts.value[id]?.attempt ?: 0)

  private fun dispatches(host: FakeHost) = host.requestsFor(CommandLedger.DISPATCH)

  private fun refuseText(text: String, times: Int = Int.MAX_VALUE): (ClientRequest) -> Reply? {
    var left = times
    return { request -> if (request.payload.string("text") == text && left-- > 0) CommandLedger.refusal(request) else null }
  }

  private fun json(text: String) = WireJson.parseToJsonElement(text) as JsonObject

  @Test
  fun aQueuedMessageUsesTheExplicitQueueFormWithNoDeliveryIntent() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig()
    link(host, rig)
    val modes = listOf(SendMode.Queue, SendMode.Auto, SendMode.Steer(RunId("r1")), SendMode.Restart(RunId("r1")))
    val ids = modes.mapIndexed { index, mode -> rig.outbox.message("m$index", index.toLong() + 1, ThreadId("t$index"), mode) }
    for (id in ids) rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val forms = ledger.committed.values.map { Triple(it["dispatchMode"], it["deliveryIntent"], it["explicitQueue"]) }
    assertEquals(
      listOf(
        Triple(json("""{"type":"queue_after_active"}"""), null, JsonPrimitive(true)),
        Triple(json("""{"type":"start_immediately"}"""), JsonPrimitive("auto"), null),
        Triple(json("""{"type":"steer_active","targetRunId":"r1"}"""), null, null),
        Triple(json("""{"type":"restart_active","targetRunId":"r1"}"""), null, null),
      ),
      forms,
    )
  }

  @Test
  fun aDoubleTapPutsOneMessageOnTheWire() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig()
    link(host, rig)
    val first = rig.outbox.send(MessageCommand(t1, "hi", emptyList(), SendMode.Auto), 4).await()
    val second = rig.outbox.send(MessageCommand(t1, "hi", emptyList(), SendMode.Auto), 4).await()
    val id = (first as SubmitResult.Submitted).operation.id
    assertEquals(SubmitResult.Duplicate(id), second)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, dispatches(host).size)
    assertEquals(listOf("hi"), ledger.texts())
    val messageId = json(first.operation.payload).string("messageId")!!
    val shown = MessageShown(MessageId(messageId), "hi", emptyList(), SendTarget.Auto, first.operation.createdAtMs)
    assertEquals(OperationKind.Message(messageId, "hi", shown), rig.outbox.receipts.value.getValue(id).kind)
  }

  @Test
  fun aKillAtAnyFrameBoundaryDeliversEachMessageOnceInOrderUnderOneCommandId() = runTest {
    for (boundary in 0..6) for (clientSide in listOf(false, true)) {
      val host = FakeHost(backgroundScope)
      if (clientSide) host.faults.killAfterClientFrame = boundary else host.faults.killAtServerFrame = boundary
      val ledger = CommandLedger(host)
      val rig = rig()
      val link = link(host, rig)
      val a = rig.outbox.message("a", 1)
      val b = rig.outbox.message("b", 2)
      rig.outbox.awaitStatus(a, ReceiptStatus.Accepted)
      rig.outbox.awaitStatus(b, ReceiptStatus.Accepted)
      val label = "boundary $boundary ${if (clientSide) "client" else "server"}"
      assertEquals(listOf("a", "b"), ledger.texts(), label)
      val sentIds = dispatches(host).groupBy({ it.payload.string("text") }, { it.payload })
      for ((text, payloads) in sentIds) assertEquals(1, payloads.distinct().size, "$label: $text was resent with a different command")
      assertEquals(emptyList(), rig.storage.user.operations(env), label)
      link.cancel()
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aLostReplyOnAHealthySocketResendsTheSameCommandOnThatSocket() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 1
    val ledger = CommandLedger(host) { if (silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("once", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val sent = dispatches(host)
    assertEquals(2, sent.size)
    assertEquals(sent[0].payload, sent[1].payload)
    assertEquals(sent[0].connection, sent[1].connection)
    assertEquals(listOf("once"), ledger.texts())
  }

  @Test
  fun aDroppedConnectionNeverSpendsResendsOnTheDeadSession() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = true
    CommandLedger(host) { if (silent) Reply.Silent else null }
    val rig = rig()
    rig.outbox.connect(port(session(host)), SESSION)
    val id = rig.outbox.message("blip", 1)
    settle()
    assertEquals(1, dispatches(host).size)
    host.killAll()
    settle()
    assertEquals(ReceiptStatus.Uncertain, rig.outbox.status(id))
    silent = false
    rig.outbox.disconnect()
    rig.outbox.connect(port(session(host)), SESSION)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(0, 1), dispatches(host).map { it.connection })
  }

  @Test
  fun aSendOnASessionThatAlreadyEndedSpendsNoAttempt() = runTest {
    val host = FakeHost(backgroundScope)
    CommandLedger(host)
    val rig = rig()
    val dead = session(host)
    host.killAll()
    settle()
    rig.outbox.connect(port(dead), SESSION)
    val id = rig.outbox.message("early", 1)
    settle()
    assertEquals(ReceiptStatus.Saved, rig.outbox.status(id))
    assertEquals(0, rig.storage.user.operations(env).single().attempts)
    rig.outbox.connect(port(session(host)), SESSION)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, dispatches(host).size)
  }

  @Test
  fun reconnectsNeverDispatchAMessageMoreThanTheAttemptBudget() = runTest {
    val rig = rig()
    val sessions = List(5) { CompletableDeferred<Unit>() }
    val ports = sessions.map { ended -> CountingPort(replying { ended.await(); DispatchOutcome.SessionLost }) }
    rig.outbox.connect(ports[0], SESSION)
    val id = rig.outbox.message("hung", 1)
    settle()
    for (index in 1 until ports.size) {
      sessions[index - 1].complete(Unit)
      rig.outbox.disconnect()
      rig.outbox.connect(ports[index], SESSION)
      settle()
    }
    assertEquals(3, ports.sumOf { it.dispatches })
    assertEquals(ReceiptStatus.Failed, rig.outbox.status(id))
    rig.outbox.close()
    val restarted = rig(rig.storage)
    val port = CountingPort(replying { awaitCancellation() })
    restarted.outbox.connect(port, SESSION)
    settle()
    assertEquals(0, port.dispatches, "the spent budget survives a restart")
  }

  @Test
  fun aMessageWaitsForTheEarlierOneButStopAndDecisionsDoNot() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    host.faults.delay(5_000) { it.tag == "Exit" && it.requestId == dispatches(host).firstOrNull { r -> r.payload.string("text") == "first" }?.id }
    val rig = rig()
    link(host, rig)
    val first = rig.outbox.message("first", 1)
    val second = rig.outbox.message("second", 2)
    rig.outbox.awaitStatus(first, ReceiptStatus.Sending)
    val stop = rig.outbox.issue(ControlCommand.Stop(t1, RunId("run-a")))
    val approve = rig.outbox.issue(ControlCommand.Respond(t1, RuntimeRequestId("q1"), ApprovalDecision.Accept, null))
    rig.outbox.awaitStatus(stop, ReceiptStatus.Accepted)
    rig.outbox.awaitStatus(approve, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.Saved, rig.outbox.status(second))
    assertEquals(listOf("first"), ledger.texts())
    assertEquals("run-a", ledger.committed.values.single { it.string("type") == "run.interrupt" }.string("runId"))
    rig.outbox.awaitStatus(second, ReceiptStatus.Accepted)
    assertEquals(listOf("first", "run.interrupt", "runtime-request.respond", "second"), ledger.kinds())
  }

  @Test
  fun aProvenRefusalRetriesAsANewCommandForTheSameMessage() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host, refuseText("try", times = 1))
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("try", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    assertTrue(rig.outbox.tap(id))
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val (refused, accepted) = dispatches(host).map { it.payload }
    assertTrue(refused.string("commandId") != accepted.string("commandId"))
    assertEquals(refused.string("messageId"), accepted.string("messageId"))
    assertEquals(listOf("try"), ledger.texts())
  }

  @Test
  fun retryingARejectedMessageNeverRunsBesideALaterOneInTheSameThread() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host, refuseText("a", times = 1))
    host.faults.delay(5_000) { it.tag == "Exit" && it.requestId == dispatches(host).firstOrNull { r -> r.payload.string("text") == "b" }?.id }
    val rig = rig()
    link(host, rig)
    val a = rig.outbox.message("a", 1)
    rig.outbox.awaitStatus(a, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    val b = rig.outbox.message("b", 2)
    rig.outbox.awaitStatus(b, ReceiptStatus.Sending)
    assertTrue(rig.outbox.tap(a))
    settle()
    assertEquals(listOf(ReceiptStatus.Saved, ReceiptStatus.Sending), listOf(rig.outbox.status(a), rig.outbox.status(b)))
    rig.outbox.awaitStatus(a, ReceiptStatus.Accepted)
    assertEquals(listOf("b", "a"), ledger.texts())
  }

  @Test
  fun aRetriedRejectionWaitsBehindALaterMessageWhoseOutcomeIsUnknownEvenAfterRestart() = runTest {
    val host = FakeHost(backgroundScope)
    var silentB = 3
    CommandLedger(host) { request ->
      when (request.payload.string("text")) {
        "a" -> CommandLedger.refusal(request)
        "b" -> if (silentB-- > 0) Reply.Silent else null
        else -> null
      }
    }
    val rig = rig()
    link(host, rig, replyTimeoutMs = 1_000)
    val a = rig.outbox.message("a", 1)
    rig.outbox.awaitStatus(a, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    val b = rig.outbox.message("b", 2)
    rig.outbox.awaitStatus(b, ReceiptStatus.Failed)
    assertTrue(rig.outbox.tap(a))
    settle()
    assertEquals(ReceiptStatus.Saved, rig.outbox.status(a))
    rig.outbox.close()
    val restarted = rig(rig.storage)
    assertEquals(listOf(b, a), rig.storage.user.operations(env).map { it.id })
    assertEquals(ReceiptStatus.Failed, restarted.outbox.status(b))
  }

  @Test
  fun anUnknownOutcomeStopsAfterTheAttemptBudgetAndOneTapResendsTheSameCommand() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 3
    CommandLedger(host) { if (silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("stubborn", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Failed)
    assertTrue(rig.outbox.tap(id))
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, dispatches(host).map { it.payload }.distinct().size)
  }

  @Test
  fun anEchoIsFinalSoALateRefusalChangesNothing() = runTest {
    val host = FakeHost(backgroundScope)
    CommandLedger(host, refuseText("seen"))
    host.faults.delay(5_000) { it.tag == "Exit" }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("seen", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Sending)
    val messageId = (rig.outbox.receipts.value.getValue(id).kind as OperationKind.Message).messageId
    rig.outbox.echoed(t1, messageId)
    rig.outbox.awaitStatus(id, ReceiptStatus.Echoed)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(ReceiptStatus.Echoed, rig.outbox.status(id))
    assertEquals(emptyList(), rig.storage.user.operations(env))
    assertFalse(rig.outbox.tap(id))
  }

  @Test
  fun messagesFromAnOlderGrantWaitForConfirmationAndKeepTheirCommand() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val before = rig()
    val id = before.outbox.message("before re-pair", 1)
    before.outbox.close()
    before.storage.pair("e1")
    val after = rig(before.storage)
    link(host, after)
    after.outbox.awaitStatus(id, ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.Saved))
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(emptyList(), dispatches(host))
    val queuedCommand = before.storage.user.operations(env).single().commandId
    assertEquals(Reopened.Going, after.outbox.confirm(id, t1).await())
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(queuedCommand), ledger.committed.keys.toList())
  }

  @Test
  fun aMessageWithheldUnderAnOlderGrantShowsWhyItEndedAndOffersOnlyDiscard() = runTest {
    val gone = DispatchGate { departure, _ -> if (departure is Departure.Message && departure.run != null) GateAnswer.Over(OverReason.TargetRunEnded) else GateAnswer.Go }
    val before = rig(gate = gone)
    before.outbox.connect({ error("nothing may leave") }, SESSION)
    val steer = before.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    before.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
    before.outbox.close()
    before.storage.pair("e1")
    val after = rig(before.storage, gate = gone)
    val receipt = after.outbox.receipts.value.getValue(steer)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), receipt.status)
    val model = assertNotNull(Operations.describe(receipt, null))
    assertEquals(listOf(false, true), listOf(model.canRetry, model.canDiscard))
  }

  @Test
  fun aSendCutByProcessDeathIsResentAsTheSameCommandAfterRestart() = runTest {
    val first = FakeHost(backgroundScope)
    val arrived = CompletableDeferred<Unit>()
    CommandLedger(first) {
      arrived.complete(Unit)
      Reply.Silent
    }
    val dying = rig()
    val link = link(first, dying, replyTimeoutMs = 60_000)
    val id = dying.outbox.message("survives", 1)
    arrived.await()
    link.cancel()
    runCurrent()
    dying.outbox.close()
    val sentBefore = dispatches(first).single().payload
    val second = FakeHost(backgroundScope)
    val ledger = CommandLedger(second)
    val restarted = rig(dying.storage)
    assertEquals(ReceiptStatus.Uncertain, restarted.outbox.status(id))
    link(second, restarted)
    restarted.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(sentBefore), ledger.committed.values.toList())
  }

  @Test
  fun aControlIssuedOfflineIsNeverSentOnItsOwn() = runTest {
    val host = FakeHost(backgroundScope)
    CommandLedger(host)
    val rig = rig()
    val stop = rig.outbox.issue(ControlCommand.Stop(t2, RunId("r9")))
    assertEquals(ReceiptStatus.NotSent to WaitReason.NoSession, rig.outbox.receipts.value.getValue(stop).let { it.status to it.waitingOn })
    assertFalse(rig.outbox.tap(stop), "a control goes only on a live session")
    link(host, rig)
    val probe = rig.outbox.message("after", 1)
    rig.outbox.awaitStatus(probe, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.NotSent, rig.outbox.status(stop))
    assertTrue(rig.outbox.tap(stop))
    rig.outbox.awaitStatus(stop, ReceiptStatus.Accepted)
  }

  @Test
  fun aStopIsSentLiveEvenWhenAMessageCannotBeSavedAndTheMessageWaitsForStorageThenSends() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig()
    val message = rig.outbox.message("unsaved", 1)
    withConnection(rig.temp!!.paths.user) { it.execSQL("CREATE TRIGGER no_attempts BEFORE UPDATE OF attempts ON outbox BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    rig.outbox.connect(port(session(host)), SESSION)
    val stop = rig.outbox.issue(ControlCommand.Stop(t2, RunId("r1")))
    rig.outbox.awaitStatus(stop, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.Saved to WaitReason.Storage, rig.outbox.receipts.value.getValue(message).let { it.status to it.waitingOn })
    assertEquals(listOf("run.interrupt"), ledger.kinds())
    assertTrue(rig.errors.isNotEmpty() && rig.errors.all { it.message.orEmpty().contains("disk says no") }, "each local write failure is reported: ${rig.errors}")
    withConnection(rig.temp.paths.user) { it.execSQL("DROP TRIGGER no_attempts") }
    host.killAll()
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    rig.outbox.connect(port(session(host)), SESSION)
    rig.outbox.awaitStatus(message, ReceiptStatus.Accepted)
    assertEquals(listOf("run.interrupt", "unsaved"), ledger.kinds())
    rig.outbox.awaitStatus(message, ReceiptStatus.Accepted)
  }

  @Test
  fun aLostDecisionReplyIsKeptForTheUserNotReplayed() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 1
    val ledger = CommandLedger(host) { if (it.payload.string("type") != "message.dispatch" && silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    rig.outbox.awaitStatus(rig.outbox.message("connected", 1), ReceiptStatus.Accepted)
    val answer = rig.outbox.issue(ControlCommand.Answer(t1, RuntimeRequestId("q1"), mapOf("size" to AnswerValue.Single("Small"))))
    rig.outbox.awaitStatus(answer, ReceiptStatus.Uncertain)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    val decisions = { dispatches(host).map { it.payload }.filter { it.string("type") == "runtime-request.respond" } }
    assertEquals(1, decisions().size)
    assertTrue(rig.outbox.tap(answer))
    rig.outbox.awaitStatus(answer, ReceiptStatus.Accepted)
    val (lost, retried) = decisions()
    assertEquals(lost, retried)
    assertEquals(json("""{"size":"Small"}"""), ledger.committed.values.single { it.string("type") == "runtime-request.respond" }["answers"])
  }

  @Test
  fun aStoredDecisionWithoutItsCardIsNeverSentAgainAndIsDiscardedOnlyOnceProvenUnsent() = runTest {
    for (attempts in listOf(0, 1)) {
      val first = rig()
      val id = (first.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
      settle()
      first.outbox.close()
      withConnection(first.temp!!.paths.user) { it.execSQL("UPDATE outbox SET shown = NULL, attempts = $attempts WHERE op = '${id.value}'") }
      val storage = first.storage
      val host = FakeHost(backgroundScope)
      CommandLedger(host)
      val rig = rig(storage)
      val linked = link(host, rig)
      settle()
      assertEquals(OperationKind.Control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), null), rig.outbox.receipts.value[id]?.kind)
      assertEquals(if (attempts == 0) ReceiptStatus.NotSent else ReceiptStatus.Uncertain, rig.outbox.status(id))
      assertFalse(rig.outbox.tap(id))
      testScheduler.advanceTimeBy(10_000)
      runCurrent()
      assertEquals(emptyList(), dispatches(host))
      linked.cancel()
      rig.outbox.close()
      val restarted = rig(storage)
      assertEquals(attempts == 0, restarted.outbox.discard(restarted.outbox.seen(id)).await(), "only a decision that never left can be dropped")
      assertEquals(attempts == 0, storage.user.operations(env).isEmpty())
      restarted.outbox.close()
    }
  }

  @Test
  fun aDecisionWhoseCardWasStoredByThePreviousVersionKeepsItsRequestAndWhatItMayHaveDone() = runTest {
    val first = rig()
    val id = (first.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
    settle()
    first.outbox.close()
    val previousCard = Out(256, ModelBlobs.SHOWN_FORMAT - 1).also { ThreadBlob.shown(it, shownQ1) }.w.toBlob().toByteArray().joinToString("") { "%02x".format(it) }
    withConnection(first.temp!!.paths.user) { it.execSQL("UPDATE outbox SET shown = X'$previousCard', attempts = 1 WHERE op = '${id.value}'") }
    val host = FakeHost(backgroundScope)
    CommandLedger(host)
    val rig = rig(first.storage)
    val receipt = rig.outbox.receipts.value.getValue(id)
    assertEquals(OperationKind.Control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), null), receipt.kind, "the command still names its request")
    assertTrue(assertNotNull(Operations.describe(receipt, null)).mayHaveLanded, "it was sent once and no reply came")
    link(host, rig)
    settle()
    val conflicting = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION).await()
    assertEquals(ControlResult.Duplicate(id), conflicting, "another choice on the same request waits for what the first one did")
    assertFalse(rig.outbox.tap(id), "nothing records the card the user decided on, so it is never sent again")
    assertFalse(rig.outbox.discard(rig.outbox.seen(id)).await(), "it may have reached the host")
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(emptyList(), dispatches(host))
  }

  @Test
  fun aControlGoesOnlyOnTheSessionItsThreadWasCheckedOn() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig()
    rig.outbox.connect(port(session(host)), 7)
    val late = (rig.outbox.control(ControlCommand.Stop(t1, RunId("r1")), null, 6).await() as ControlResult.Stored).id
    settle()
    assertEquals(ReceiptStatus.NotSent to WaitReason.SessionChanged, rig.outbox.receipts.value.getValue(late).let { it.status to it.waitingOn })
    assertEquals(Reopened.Waiting, rig.outbox.retry(late, t1, 6).await())
    assertEquals(Reopened.Unknown, rig.outbox.retry(late, t2, 7).await(), "an operation goes again only through its own thread")
    assertTrue(ledger.committed.isEmpty())
    assertEquals(Reopened.Going, rig.outbox.retry(late, t1, 7).await())
    rig.outbox.awaitStatus(late, ReceiptStatus.Accepted)
    assertEquals(listOf("run.interrupt"), ledger.kinds())
  }

  @Test
  fun aDecisionTheUserMayStillSendAgainIsNeverForgottenToMakeRoomUntilItsThreadMovedOn() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 1
    CommandLedger(host) { if (it.payload.string("type") != "message.dispatch" && silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    rig.outbox.awaitStatus(rig.outbox.message("connected", 1), ReceiptStatus.Accepted)
    val answer = rig.outbox.issue(ControlCommand.Dismiss(t1, RuntimeRequestId("q1")))
    rig.outbox.awaitStatus(answer, ReceiptStatus.Uncertain)
    for (index in 2..200) rig.outbox.awaitStatus(rig.outbox.message("m$index", index.toLong()), ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.Uncertain, rig.outbox.status(answer))
    rig.outbox.superseded(answer)
    rig.outbox.awaitStatus(rig.outbox.message("m201", 201), ReceiptStatus.Accepted)
    assertFalse(answer in rig.outbox.receipts.value)
    assertFalse(rig.outbox.tap(answer))
    assertEquals(1, dispatches(host).count { it.payload.string("type") == "thread.user-input.dismiss" })
  }

  @Test
  fun aReconnectRecordsEveryStartingMessageInOneCommit() = runTest {
    val driver = CountingDriver()
    val rig = rig(driver = driver)
    val ids = (1..10).map { rig.outbox.message("m$it", 1, ThreadId("t$it")) }
    val before = driver.commits["user.db"] ?: 0
    val host = FakeHost(backgroundScope)
    CommandLedger(host) { Reply.Silent }
    rig.outbox.connect(port(session(host)), SESSION)
    settle()
    assertEquals(10, dispatches(host).size)
    assertEquals(1, (driver.commits["user.db"] ?: 0) - before)
    assertEquals(List(10) { ReceiptStatus.Sending }, ids.map { rig.outbox.status(it) })
  }

  @Test
  fun aRefundThatCannotBeWrittenLeavesTheMessageRecoverable() = runTest {
    val host = FakeHost(backgroundScope)
    CommandLedger(host)
    val rig = rig()
    withConnection(rig.temp!!.paths.user) { it.execSQL("CREATE TRIGGER no_refund BEFORE UPDATE OF attempts ON outbox WHEN NEW.attempts < OLD.attempts BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    rig.outbox.connect(CountingPort(replying { DispatchOutcome.NotSent }), SESSION)
    val id = rig.outbox.message("refund", 1)
    settle()
    assertTrue(rig.outbox.status(id) != ReceiptStatus.Sending, "a proven non-send is not in flight")
    assertEquals(1, rig.storage.user.operations(env).single().attempts, "memory and disk agree on the unrefunded attempt")
    withConnection(rig.temp.paths.user) { it.execSQL("DROP TRIGGER no_refund") }
    rig.outbox.connect(port(session(host)), SESSION)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, dispatches(host).size)
    assertEquals(1, rig.errors.size, "the failed refund is reported")
  }

  @Test
  fun lateNonSendsGiveTheirAttemptsBackSoTheBudgetIsNeverSpentWithoutASend() = runTest {
    val rig = rig()
    val outcomes = List(3) { CompletableDeferred<DispatchOutcome>() }
    for (outcome in outcomes) {
      rig.outbox.connect({ outcome }, SESSION)
      if (outcome === outcomes[0]) rig.outbox.message("late", 1)
      settle()
      rig.outbox.disconnect()
    }
    val healthy = CountingPort(replying { DispatchOutcome.Accepted })
    rig.outbox.connect(healthy, SESSION)
    settle()
    for (outcome in outcomes) outcome.complete(DispatchOutcome.NotSent)
    settle()
    assertEquals(1, healthy.dispatches, "three proven non-sends left the budget unspent")
    assertEquals(listOf(ReceiptStatus.Accepted), rig.outbox.receipts.value.values.map { it.status })
  }

  @Test
  fun manyNonSendsGiveTheirAttemptsBackInOneCommit() = runTest {
    val driver = CountingDriver()
    val rig = rig(driver = driver)
    val ids = (1..10).map { rig.outbox.message("m$it", 1, ThreadId("t$it")) }
    val before = driver.commits["user.db"] ?: 0
    rig.outbox.connect(CountingPort(replying { DispatchOutcome.NotSent }), SESSION)
    settle()
    assertEquals(2, (driver.commits["user.db"] ?: 0) - before, "one commit records the attempts and one gives them back")
    assertEquals(List(10) { ReceiptStatus.Saved }, ids.map { rig.outbox.status(it) })
    assertEquals(List(10) { 0 }, rig.storage.user.operations(env).map { it.attempts })
  }

  @Test
  fun aFirstSendCommitsOnceBeforeItLeavesAndItsAttemptIsAlreadyDurable() = runTest {
    val driver = CountingDriver()
    val rig = rig(driver = driver)
    var commitsBeforeWire = -1
    var attemptsOnDisk = -1
    val before = driver.commits["user.db"] ?: 0
    rig.outbox.connect(
      replying {
        commitsBeforeWire = (driver.commits["user.db"] ?: 0) - before
        attemptsOnDisk = rig.storage.user.operations(env).single().attempts
        DispatchOutcome.Accepted
      },
      rig.gen,
    )
    val id = rig.outbox.message("first", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, commitsBeforeWire)
    assertEquals(1, attemptsOnDisk, "the attempt is durable before the first byte")
  }

  @Test
  fun anErrorInsideTheOutboxIsReportedAndTheOutboxKeepsAnswering() = runTest {
    val driver = CountingDriver()
    val rig = rig(driver = driver)
    val id = rig.outbox.message("queued", 1)
    driver.failNextWrite = AssertionError("outbox bug")
    rig.outbox.connect(CountingPort(replying { DispatchOutcome.Accepted }), SESSION)
    settle()
    assertTrue(withTimeout(10_000) { rig.outbox.discard(rig.outbox.seen(id)).await() }, "the outbox still answers after an error")
    assertEquals(listOf("outbox bug"), rig.errors.map { it.message })
  }

  @Test
  fun aMessageWhoseAttemptCouldNotBeSavedStaysQueuedSaysWhyAndSendsAfterARestart() = runTest {
    val driver = CountingDriver()
    val before = rig(driver = driver)
    val id = before.outbox.message("queued", 1)
    driver.failNextWrite = java.io.IOException("disk full")
    before.outbox.connect(CountingPort(replying { DispatchOutcome.Accepted }), SESSION)
    settle()
    val receipt = before.outbox.receipts.value.getValue(id)
    assertEquals(ReceiptStatus.Saved to WaitReason.Storage, receipt.status to receipt.waitingOn)
    assertEquals(OperationPhase.Waiting to false, Operations.describe(receipt, null)!!.let { it.phase to it.mayHaveLanded })
    before.outbox.close()
    val after = rig(before.storage)
    after.outbox.connect(CountingPort(replying { DispatchOutcome.Accepted }), SESSION)
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
  }

  @Test
  fun operationsThatNeedNothingMoreAreForgottenOldestFirstAndOneTheUserMustSeeStays() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host, refuseText("refused"))
    val rig = rig()
    link(host, rig)
    val refused = rig.outbox.message("refused", 1, t2)
    rig.outbox.awaitStatus(refused, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    val sent = (1..200).map { index -> rig.outbox.message("m$index", index.toLong()).also { rig.outbox.awaitStatus(it, ReceiptStatus.Accepted) } }
    val kept = rig.outbox.receipts.value
    assertTrue(kept.size <= 66, "the outbox still holds ${kept.size} operations")
    assertEquals(ReceiptStatus.Rejected("OrchestratorCommandRejectedError"), kept[refused]?.status)
    assertEquals(ReceiptStatus.Accepted, kept[sent.last()]?.status)
    assertFalse(sent.first() in kept)
    assertEquals(sent.takeLast(kept.size - 1), kept.keys.filter { it != refused })
    assertEquals((1..200).map { "m$it" }, ledger.texts())
    assertTrue(rig.errors.isEmpty())
  }

  @Test
  fun aMessageIntoARunSavedOfflineWaitsWhileItsThreadCatchesUpAndHoldsBackOnlyItsOwnThread() = runTest {
    var answer: GateAnswer = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
    val asked = ArrayList<Pair<Departure, Long>>()
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig(gate = { departure, session -> if (departure == Departure.Message(t1, RunId("r1"))) (asked.add(departure to session)).let { answer } else GateAnswer.Go })
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    val behind = rig.outbox.message("behind", 2)
    val elsewhere = rig.outbox.message("elsewhere", 1, t2)
    assertEquals(setOf(t1, t2), rig.outbox.awaited.value, "every thread with a message that has not left catches up before it leaves")
    link(host, rig)
    rig.outbox.awaitStatus(elsewhere, ReceiptStatus.Accepted)
    settle()
    assertEquals(listOf<String?>("elsewhere"), ledger.texts())
    assertEquals(listOf(ReceiptStatus.Saved, ReceiptStatus.Saved), listOf(rig.outbox.status(steer), rig.outbox.status(behind)))
    assertEquals(setOf<Pair<Departure, Long>>(Departure.Message(t1, RunId("r1")) to SESSION), asked.toSet())
    assertEquals(WaitReason.ThreadNotCurrent, rig.outbox.receipts.value.getValue(steer).waitingOn)
    assertEquals(setOf(t1), rig.outbox.awaited.value)
    answer = GateAnswer.Go
    settle()
    assertEquals(1, dispatches(host).size)
    rig.outbox.recheck()
    rig.outbox.awaitStatus(behind, ReceiptStatus.Accepted)
    assertEquals(listOf<String?>("elsewhere", "steer", "behind"), ledger.texts())
    assertEquals(null, rig.outbox.receipts.value[steer]?.waitingOn)
    assertEquals(emptySet(), rig.outbox.awaited.value)
    assertEquals(1, host.connections.size)
  }

  @Test
  fun aMessageIntoARunThatEndedBeforeItLeftIsWithheldKeepsItsCommandAndIsNeverSentEvenAfterARestart() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val gone = DispatchGate { departure, _ -> if (departure is Departure.Message && departure.run != null) GateAnswer.Over(OverReason.TargetRunEnded) else GateAnswer.Go }
    val rig = rig(gate = gone)
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Restart(RunId("r1")))
    val command = rig.storage.user.operations(env).first().commandId
    val plain = rig.outbox.message("plain", 2)
    val linked = link(host, rig)
    rig.outbox.awaitStatus(plain, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), rig.outbox.status(steer))
    assertFalse(rig.outbox.tap(steer), "nothing sends a message into a run that is gone")
    assertEquals(listOf<String?>("plain"), ledger.texts())
    linked.cancel()
    rig.outbox.close()
    val again = rig(rig.storage)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), again.outbox.status(steer), "what the user was told is what is stored")
    link(host, again)
    settle()
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), again.outbox.status(steer))
    assertFalse(again.outbox.tap(steer), "a gate that would now let it go sends nothing the user was told will not be sent")
    settle()
    assertEquals(listOf<String?>("plain"), ledger.texts())
    assertEquals(command, rig.storage.user.operations(env).single().commandId)
    assertEquals(emptySet(), again.outbox.awaited.value)
  }

  @Test
  fun aMessageIntoARunThatMayHaveReachedTheHostIsNeverSentAgainOrGivenANewCommandOnceItsRunIsGone() = runTest {
    var answer: GateAnswer = GateAnswer.Go
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host) { if (it.payload.string("text") == "steer") Reply.Silent else null }
    val rig = rig(gate = { departure, _ -> if (departure is Departure.Message && departure.run != null) answer else GateAnswer.Go })
    val linked = link(host, rig)
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    settle()
    assertEquals(1, dispatches(host).size)
    val command = rig.storage.user.operations(env).single().commandId
    answer = GateAnswer.Over(OverReason.TargetRunEnded)
    rig.outbox.awaitStatus(steer, ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded))
    val after = rig.outbox.message("after", 2)
    rig.outbox.awaitStatus(after, ReceiptStatus.Accepted)
    assertFalse(rig.outbox.tap(steer))
    linked.cancel()
    rig.outbox.close()
    val again = rig(rig.storage)
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), again.outbox.status(steer), "what the user was told is what is stored")
    link(host, again)
    settle()
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), again.outbox.status(steer))
    assertFalse(again.outbox.tap(steer), "a gate that would now let it go sends nothing that may already have landed")
    testScheduler.advanceTimeBy(30_000)
    runCurrent()
    assertEquals(listOf("steer", "after"), dispatches(host).map { it.payload.string("text") })
    assertEquals(listOf(command), dispatches(host).filter { it.payload.string("text") == "steer" }.map { it.payload.string("commandId") })
    assertEquals(command, rig.storage.user.operations(env).single().commandId)
    val shown = (again.outbox.receipts.value.getValue(steer).kind as OperationKind.Message).messageId
    again.outbox.echoed(t1, shown)
    again.outbox.awaitStatus(steer, ReceiptStatus.Echoed)
    assertEquals(emptyList(), rig.storage.user.operations(env))
    assertEquals(listOf<String?>("after"), ledger.texts())
  }

  @Test
  fun evidenceThatIsGoneByTheTimeStorageAnsweredTakesTheAttemptBackAndNothingLeaves() = runTest {
    for (online in listOf(false, true)) {
      var asks = 0
      val host = FakeHost(backgroundScope)
      CommandLedger(host)
      val temp = TempStorage()
      val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
      val rig = rig(storage, gate = { _, _ -> if (asks++ == 0) GateAnswer.Go else GateAnswer.Over(OverReason.TargetRunEnded) })
      if (online) {
        link(host, rig)
        settle()
      }
      val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
      if (!online) link(host, rig)
      rig.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
      settle()
      assertTrue(asks >= 2, "asked $asks times")
      assertEquals(emptyList(), dispatches(host), "online=$online")
      val stored = storage.user.operations(env).single()
      assertEquals(Triple(0, null, ReceiptStatus.Withheld(OverReason.TargetRunEnded)), Triple(stored.attempts, stored.firstSentAtMs, stored.status), "online=$online")
      assertTrue(rig.errors.isEmpty())
    }
  }

  @Test
  fun aRefusedMessageTappedWhileItsThreadIsBehindKeepsItsCommandAndIsWithheldOnceItsRunIsOver() = runTest {
    var answer: GateAnswer = GateAnswer.Go
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host, refuseText("steer"))
    val rig = rig(gate = { _, _ -> answer })
    val linked = link(host, rig)
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    rig.outbox.awaitStatus(steer, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    val command = rig.storage.user.operations(env).single().commandId
    answer = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
    assertFalse(rig.outbox.tap(steer))
    settle()
    assertEquals(ReceiptStatus.Rejected("OrchestratorCommandRejectedError") to WaitReason.ThreadNotCurrent, rig.outbox.receipts.value.getValue(steer).let { it.status to it.waitingOn })
    assertEquals(command, rig.storage.user.operations(env).single().commandId, "a tap the gate kept back gives the message no new command")
    answer = GateAnswer.Over(OverReason.TargetRunEnded)
    assertFalse(rig.outbox.tap(steer))
    settle()
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded) to null, rig.outbox.receipts.value.getValue(steer).let { it.status to it.waitingOn })
    answer = GateAnswer.Go
    assertFalse(rig.outbox.tap(steer))
    linked.cancel()
    rig.outbox.close()
    val again = rig(rig.storage)
    link(host, again)
    settle()
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), again.outbox.status(steer))
    assertEquals(command, rig.storage.user.operations(env).single().commandId)
    assertEquals(listOf(command), dispatches(host).map { it.payload.string("commandId") })
    assertEquals(emptyList(), ledger.texts())
  }

  @Test
  fun aProvenReplyStillSettlesAMessageThatWasCalledUnconfirmed() = runTest {
    for (reply in listOf(DispatchOutcome.Accepted, DispatchOutcome.Refused("OrchestratorCommandRejectedError"))) {
      var answer: GateAnswer = GateAnswer.Go
      val arrived = CompletableDeferred<DispatchOutcome>()
      val temp = TempStorage()
      val rig = rig(temp.open(backgroundScope, StandardTestDispatcher(testScheduler)), gate = { _, _ -> answer })
      rig.outbox.connect({ arrived }, SESSION)
      val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
      rig.outbox.awaitStatus(steer, ReceiptStatus.Sending)
      rig.outbox.disconnect()
      rig.outbox.connect({ error("nothing more may leave") }, SESSION + 1)
      answer = GateAnswer.Over(OverReason.TargetRunEnded)
      rig.outbox.awaitStatus(steer, ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded))
      assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), rig.storage.user.operations(env).single().status)
      arrived.complete(reply)
      if (reply is DispatchOutcome.Refused) {
        rig.outbox.awaitStatus(steer, ReceiptStatus.Rejected(reply.reason))
        assertEquals(Reopened.Over, rig.outbox.retry(steer, t1, SESSION + 1).await())
        rig.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
      } else {
        rig.outbox.awaitStatus(steer, ReceiptStatus.Accepted)
        assertEquals(emptyList(), rig.storage.user.operations(env))
      }
      assertTrue(rig.errors.isEmpty(), "$reply: ${rig.errors}")
    }
  }

  @Test
  fun aMessageProvenNeverToHaveLeftIsToldWithheldEvenWhenStorageFirstRefusedToSaySo() = runTest {
    var answer: GateAnswer = GateAnswer.Go
    val arrived = CompletableDeferred<DispatchOutcome>()
    val rig = rig(gate = { _, _ -> answer })
    rig.outbox.connect({ arrived }, SESSION)
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    rig.outbox.awaitStatus(steer, ReceiptStatus.Sending)
    rig.outbox.disconnect()
    rig.outbox.connect({ error("nothing more may leave") }, SESSION + 1)
    answer = GateAnswer.Over(OverReason.TargetRunEnded)
    rig.outbox.awaitStatus(steer, ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded))
    withConnection(rig.temp!!.paths.user) { it.execSQL("CREATE TRIGGER no_withheld BEFORE UPDATE OF status ON outbox WHEN NEW.status = 'Withheld' BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    arrived.complete(DispatchOutcome.NotSent)
    settle()
    assertEquals(ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), rig.outbox.status(steer))
    assertEquals(1, rig.errors.size)
    val kept = rig.storage.user.operations(env).single()
    assertEquals(1 to true, kept.attempts to (kept.firstSentAtMs != null), "the refund rolled back with the withheld mark")
    withConnection(rig.temp.paths.user) { it.execSQL("DROP TRIGGER no_withheld") }
    rig.outbox.recheck()
    rig.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
    rig.outbox.close()
    val again = rig(rig.storage)
    assertEquals(ReceiptStatus.Withheld(OverReason.TargetRunEnded), again.outbox.status(steer), "what the user was told is what is stored")
    assertEquals(1, rig.errors.size)
  }

  @Test
  fun aStoredReasonThisVersionCannotReadCostsOneMessageATapAndIsReported() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val gone = DispatchGate { departure, _ -> if (departure is Departure.Message && departure.run != null) GateAnswer.Over(OverReason.TargetRunEnded) else GateAnswer.Go }
    val rig = rig(gate = gone)
    rig.outbox.connect({ error("nothing may leave") }, SESSION)
    val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
    rig.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
    rig.outbox.close()
    withConnection(rig.temp!!.paths.user) { it.execSQL("UPDATE outbox SET reason = 'ReasonFromANewerVersion'") }
    val again = rig(rig.storage, gate = gone)
    assertEquals(ReceiptStatus.Failed, again.outbox.status(steer))
    assertEquals(1, again.errors.size, "the unreadable row is reported")
    link(host, again)
    val plain = again.outbox.message("plain", 2, t2)
    again.outbox.awaitStatus(plain, ReceiptStatus.Accepted)
    assertEquals(Reopened.Over, again.outbox.retry(steer, t1, SESSION).await())
    again.outbox.awaitStatus(steer, ReceiptStatus.Withheld(OverReason.TargetRunEnded))
    assertEquals(listOf<String?>("plain"), ledger.texts())
  }

  @Test
  fun aStoredControlThatDoesNotReadBackAsItsWriterWroteItRestoresDiscardOnly() = runTest {
    val stop = ControlCommand.Stop(t1, RunId("r1"))
    val allow = ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null)
    val cases =
      listOf<Triple<String, ControlCommand, (JsonObject) -> JsonObject>>(
        Triple("a stop that does not hold the queue", stop) { JsonObject(it - "holdQueue") },
        Triple("a stop whose holdQueue is false", stop) { JsonObject(it + ("holdQueue" to JsonPrimitive(false))) },
        Triple("a response with both answers and a decision", allow) { JsonObject(it + ("answers" to JsonObject(emptyMap()))) },
        Triple("a payload whose command id is not the row's", allow) { JsonObject(it + ("commandId" to JsonPrimitive("someone-else"))) },
      )
    val restored = LinkedHashMap<String, Boolean>()
    for ((case, command, edit) in cases) {
      val rig = rig()
      val id = (rig.outbox.control(command, if (command is ControlCommand.Stop) null else shownQ1, SESSION).await() as ControlResult.Stored).id
      settle()
      rig.outbox.close()
      val stored = WireJson.parseToJsonElement(rig.storage.user.operations(env).single { it.id == id }.payload) as JsonObject
      val payload = edit(stored).toString().replace("'", "''")
      withConnection(rig.temp!!.paths.user) { it.execSQL("UPDATE outbox SET payload = '$payload' WHERE op = '${id.value}'") }
      val again = rig(rig.storage)
      restored[case] = again.outbox.receipts.value[id]?.kind == OperationKind.UnreadableControl
      again.outbox.close()
      rig.storage.close()
    }
    assertEquals(cases.associate { it.first to true }, restored, "discard-only")
  }

  @Test
  fun aStoredControlWhoseStatusCannotBeReadRestoresDiscardOnly() = runTest {
    val rig = rig()
    val id = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
    settle()
    rig.outbox.close()
    withConnection(rig.temp!!.paths.user) { it.execSQL("UPDATE outbox SET status = 'Withheld', reason = 'ReasonFromANewerVersion' WHERE op = '${id.value}'") }
    val again = rig(rig.storage)
    assertEquals(OperationKind.UnreadableControl, again.outbox.receipts.value[id]?.kind)
    assertEquals(1, again.errors.size, "the unreadable row is reported")
  }

  @Test
  fun aControlTheGateProvesOverIsWithheldAndNoTapSendsIt() = runTest {
    var answer: GateAnswer = GateAnswer.Over(OverReason.RequestClosed)
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig(gate = { departure, _ -> if (departure is Departure.Control) answer else GateAnswer.Go })
    link(host, rig)
    rig.outbox.awaitStatus(rig.outbox.message("first", 1), ReceiptStatus.Accepted)
    val stop = rig.outbox.issue(ControlCommand.Stop(t1, RunId("r1")))
    settle()
    assertEquals(ReceiptStatus.Withheld(OverReason.RequestClosed), rig.outbox.status(stop))
    answer = GateAnswer.Go
    assertFalse(rig.outbox.tap(stop))
    settle()
    assertEquals(listOf<String?>("first"), ledger.kinds())
  }

  @Test
  fun aRefusedDecisionKeptBackIsNotSentAndGetsItsNewCommandOnlyAsItLeaves() = runTest {
    var answer: GateAnswer = GateAnswer.Go
    var refusals = 1
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host) { if (refusals-- > 0) CommandLedger.refusal(it) else null }
    val rig = rig(gate = { _, _ -> answer })
    rig.outbox.connect(port(session(host)), SESSION)
    val approve = rig.outbox.issue(ControlCommand.Respond(t1, RuntimeRequestId("q1"), ApprovalDecision.Accept, null))
    rig.outbox.awaitStatus(approve, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    answer = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
    assertFalse(rig.outbox.tap(approve))
    settle()
    assertEquals(ReceiptStatus.Rejected("OrchestratorCommandRejectedError") to WaitReason.ThreadNotCurrent, rig.outbox.receipts.value.getValue(approve).let { it.status to it.waitingOn })
    assertEquals(1, dispatches(host).size)
    answer = GateAnswer.Go
    assertTrue(rig.outbox.tap(approve))
    rig.outbox.awaitStatus(approve, ReceiptStatus.Accepted)
    assertEquals(2, dispatches(host).map { it.payload.string("commandId") }.toSet().size)
    assertEquals(1, ledger.committed.size)
  }

  @Test
  fun noOtherWorkRunsBetweenTheGatesAnswerAndTheWriteOnAnyWayToTheSocket() = runTest {
    val counted = CountedDispatcher(StandardTestDispatcher(testScheduler))
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val gen = storage.pair("e1").owner.gen
    var answeredAt = -1
    val writes = ArrayList<Pair<Int, Int>>()
    val errors = ArrayList<Throwable>()
    val outbox = Outbox.open(storage.hold(Owner(env, gen)), storage.user, backgroundScope + counted, { testScheduler.currentTime }, errors::add, { _, _ -> GateAnswer.Go.also { answeredAt = counted.ran } })
    val replies = ArrayDeque(listOf(DispatchOutcome.Refused("OrchestratorCommandRejectedError"), DispatchOutcome.Accepted, DispatchOutcome.Refused("OrchestratorCommandRejectedError"), DispatchOutcome.Accepted, DispatchOutcome.Accepted))
    val port = CommandPort {
      writes += answeredAt to counted.ran
      answeredAt = -1
      CompletableDeferred(replies.removeFirst())
    }
    outbox.connect(port, SESSION)
    val message = outbox.message("first send", 1)
    outbox.awaitStatus(message, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    assertTrue(outbox.tap(message))
    outbox.awaitStatus(message, ReceiptStatus.Accepted)
    val stop = outbox.issue(ControlCommand.Stop(t1, RunId("r1")))
    outbox.awaitStatus(stop, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    assertTrue(outbox.tap(stop))
    outbox.awaitStatus(stop, ReceiptStatus.Accepted)
    outbox.disconnect()
    val offline = outbox.message("saved offline", 2)
    outbox.connect(port, SESSION)
    outbox.awaitStatus(offline, ReceiptStatus.Accepted)
    assertEquals(5, writes.size)
    for ((answered, written) in writes) assertEquals(answered, written, "the gate answered at task $answered and the command was written at task $written: $writes")
    assertTrue(errors.isEmpty(), "$errors")
    storage.close()
  }

  private val q1 = RuntimeRequestId("q1")

  private val shownQ1 =
    RequestShown(
      RuntimeRequest(q1, RequestKind.Command, RequestStatus.Pending, ResponseCapability.Live(supportsFeedback = false), null, Timestamp(1)),
      ShownCard.Approval(RequestKind.Command, "rm -rf build", null, null, null),
    )

  @Test
  fun twoControlsForOneRequestQueuedBehindAHeldWriteStoreOneCommand() = runTest {
    val host = FakeHost(backgroundScope)
    val ledger = CommandLedger(host)
    val rig = rig()
    link(host, rig)
    rig.outbox.awaitStatus(rig.outbox.message("connected", 1), ReceiptStatus.Accepted)
    val held = rig.outbox.send(MessageCommand(t1, "held", emptyList(), SendMode.Auto), 2)
    val first = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION)
    val second = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION)
    assertFalse(held.isCompleted, "both decisions queue behind the message's write")
    val stored = first.await() as ControlResult.Stored
    assertEquals(ControlResult.Duplicate(stored.id), second.await())
    rig.outbox.awaitStatus(stored.id, ReceiptStatus.Accepted)
    settle()
    assertEquals(listOf<String?>("connected", "held", "runtime-request.respond"), ledger.kinds())
    assertEquals(JsonPrimitive(ApprovalDecision.Decline.wire), ledger.committed.values.single { it.string("type") == "runtime-request.respond" }["decision"])
  }

  private class Scripted(val outcomes: ArrayDeque<DispatchOutcome>) {
    val payloads = ArrayList<String>()
  }

  private fun TestScope.scripted(script: Scripted) = replying { payload ->
    script.payloads += payload
    script.outcomes.removeFirst()
  }

  @Test
  fun aReplaceDecidedBeforeARetryWentOutIsRefusedOnceThatRetryIsUncertain() = runTest {
    for (retryEnds in listOf(DispatchOutcome.NoReply, DispatchOutcome.NotSent)) {
      val script = Scripted(ArrayDeque(listOf(DispatchOutcome.Refused("OrchestratorCommandRejectedError"), retryEnds)))
      val rig = rig()
      rig.outbox.connect(scripted(script), SESSION)
      val allow = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
      rig.outbox.awaitStatus(allow, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
      val seenRefused = rig.outbox.seen(allow)
      assertEquals(Reopened.Going, rig.outbox.retry(allow, t1, SESSION).await())
      settle()
      rig.outbox.connect(scripted(script), SESSION)
      val replace = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION, replaces = seenRefused).await()
      assertEquals(ControlResult.Duplicate(allow), replace, "$retryEnds")
      settle()
      assertEquals(2, script.payloads.size, "$retryEnds")
      assertTrue(script.payloads.none { it.contains(ApprovalDecision.Decline.wire) }, "$retryEnds")
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aDecisionThatMayHaveLandedKeepsItsRequestWhenARetryFindsTheCardChangedAndAcrossARestart() = runTest {
    for (reason in listOf(OverReason.RequestChanged, OverReason.PromptNotShown, OverReason.NotAnswerable)) {
      var answer: GateAnswer = GateAnswer.Go
      val gate = DispatchGate { departure, _ -> if (departure is Departure.Control) answer else GateAnswer.Go }
      val script = Scripted(ArrayDeque(listOf(DispatchOutcome.NoReply)))
      val rig = rig(gate = gate)
      rig.outbox.connect(scripted(script), SESSION)
      val decline = ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null)
      val allow = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
      rig.outbox.awaitStatus(allow, ReceiptStatus.Uncertain)
      answer = GateAnswer.Over(reason)
      rig.outbox.retry(allow, t1, SESSION).await()
      settle()
      assertEquals(ReceiptStatus.Uncertain, rig.outbox.status(allow), "$reason: a retry that did not leave proves nothing about the first attempt")
      assertFalse(rig.outbox.discard(rig.outbox.seen(allow)).await(), "$reason")
      assertEquals(ControlResult.Duplicate(allow), rig.outbox.control(decline, shownQ1, SESSION, replaces = rig.outbox.seen(allow)).await(), "$reason")
      rig.outbox.forget(t1)
      settle()
      assertEquals(ControlResult.Duplicate(allow), rig.outbox.control(decline, shownQ1, SESSION).await(), "$reason: leaving residency frees nothing")
      rig.outbox.close()
      val again = rig(rig.storage, gate = gate)
      again.outbox.connect(scripted(script), SESSION)
      assertEquals(ReceiptStatus.Uncertain, again.outbox.status(allow), "$reason: the holder is stored")
      assertEquals(ControlResult.Duplicate(allow), again.outbox.control(decline, shownQ1, SESSION, replaces = again.outbox.seen(allow)).await(), "$reason")

      answer = GateAnswer.Over(OverReason.RequestClosed)
      assertEquals(Reopened.Over, again.outbox.retry(allow, t1, SESSION).await(), "$reason")
      settle()
      assertTrue(again.outbox.discard(again.outbox.seen(allow)).await(), "$reason: the host resolved the request")
      assertEquals(1, script.payloads.size, "$reason")
      again.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aReplaceWhoseHolderWasDiscardedFirstStoresAndSendsNothing() = runTest {
    val script = Scripted(ArrayDeque(listOf(DispatchOutcome.Refused("OrchestratorCommandRejectedError"))))
    val rig = rig()
    rig.outbox.connect(scripted(script), SESSION)
    val allow = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
    rig.outbox.awaitStatus(allow, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    val seenRefused = rig.outbox.seen(allow)
    val discard = rig.outbox.discard(seenRefused)
    val replace = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION, replaces = seenRefused)
    assertTrue(discard.await())
    assertEquals(ControlResult.Gone, replace.await(), "a replace decided against a holder that is gone stores nothing")
    settle()
    assertEquals(1, script.payloads.size)
    assertTrue(rig.storage.user.operations(env).isEmpty())
    assertTrue(rig.outbox.receipts.value.isEmpty())
  }

  @Test
  fun aRetryTheSocketRefusedWhileTheFirstAttemptIsUnresolvedKeepsTheDecisionUncertain() = runTest {
    for ((firstEnds, after) in listOf(DispatchOutcome.SessionLost to ReceiptStatus.Uncertain, DispatchOutcome.NotSent to ReceiptStatus.NotSent)) {
      val firstReply = CompletableDeferred<DispatchOutcome>()
      val rig = rig()
      rig.outbox.connect(CommandPort { firstReply }, SESSION)
      val allow = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
      settle()
      rig.outbox.disconnect()
      rig.outbox.connect(replying { DispatchOutcome.NotSent }, SESSION)
      settle()
      assertEquals(Reopened.Going, rig.outbox.retry(allow, t1, SESSION).await())
      settle()
      assertEquals(ReceiptStatus.Uncertain, rig.outbox.status(allow), "the first attempt may still land")
      firstReply.complete(firstEnds)
      settle()
      assertEquals(after, rig.outbox.status(allow), "$firstEnds")
      if (after == ReceiptStatus.Uncertain) {
        val seen = rig.outbox.seen(allow)
        assertFalse(rig.outbox.discard(seen).await())
        assertEquals(ControlResult.Duplicate(allow), rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION, replaces = seen).await())
      }
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aDiscardDecidedBeforeARetryWentOutIsRefusedOnceThatRetryIsUncertain() = runTest {
    for (retryEnds in listOf(DispatchOutcome.NoReply, DispatchOutcome.NotSent)) {
      val script = Scripted(ArrayDeque(listOf(DispatchOutcome.Refused("OrchestratorCommandRejectedError"), retryEnds)))
      val rig = rig()
      rig.outbox.connect(scripted(script), SESSION)
      val allow = (rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
      rig.outbox.awaitStatus(allow, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
      val seenRefused = rig.outbox.seen(allow)
      assertEquals(Reopened.Going, rig.outbox.retry(allow, t1, SESSION).await())
      settle()
      assertFalse(rig.outbox.discard(seenRefused).await(), "$retryEnds")
      assertTrue(rig.outbox.receipts.value.containsKey(allow), "$retryEnds")
      assertEquals(1, rig.storage.user.operations(env).count { it.id == allow }, "$retryEnds")
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aDecisionKilledAfterDispatchComesBackUncertainWithItsCommandIdAndIsNeverSentWithoutATap() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = true
    CommandLedger(host) { if (silent && it.payload.string("type") == "runtime-request.respond") Reply.Silent else null }
    val rig = rig()
    val live = port(session(host))
    val marksAtDispatch = ArrayList<Deferred<Long?>>()
    rig.outbox.connect(
      CommandPort { payload ->
        val commandId = json(payload).string("commandId")
        marksAtDispatch += backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { rig.storage.user.operations(env).single { it.commandId == commandId }.firstSentAtMs }
        live.dispatch(payload)
      },
      SESSION,
    )
    val command = ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null)
    val allow = (rig.outbox.control(command, shownQ1, SESSION).await() as ControlResult.Stored).id
    settle()
    val decisions = { dispatches(host).map { it.payload }.filter { it.string("type") == "runtime-request.respond" } }
    assertEquals(1, decisions().size)
    assertNotNull(marksAtDispatch.single().await(), "the attempt is durable before the decision reaches the port")
    rig.outbox.close()
    host.killAll()
    silent = false
    val again = rig(rig.storage)
    assertEquals(ReceiptStatus.Uncertain, again.outbox.status(allow))
    assertEquals(OperationKind.Control(command, shownQ1), again.outbox.receipts.value.getValue(allow).kind)
    assertEquals(ControlResult.Duplicate(allow), again.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION).await())
    link(host, again)
    again.outbox.awaitStatus(again.outbox.message("after", 1), ReceiptStatus.Accepted)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(1, decisions().size, "a restored decision is never sent on its own")
    assertEquals(Reopened.Going, again.outbox.retry(allow, t1, SESSION).await())
    again.outbox.awaitStatus(allow, ReceiptStatus.Accepted)
    val (lost, tapped) = decisions()
    assertEquals(lost, tapped)
  }

  @Test
  fun aDecisionTheGateHeldBackStaysForATapEvenWhenTheGateOpensWhileItIsStored() = runTest {
    var open = false
    val disk = HeldDispatcher(StandardTestDispatcher(testScheduler))
    val storage = TempStorage().open(backgroundScope, disk)
    val rig = rig(storage, gate = { departure, _ -> if (departure is Departure.Control && !open) GateAnswer.Wait(WaitReason.ThreadNotCurrent) else GateAnswer.Go })
    val port = CountingPort(replying { DispatchOutcome.Accepted })
    rig.outbox.connect(port, SESSION)
    settle()
    disk.holding = true
    val issued = rig.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION)
    settle()
    open = true
    disk.release()
    settle()
    val allow = (issued.await() as ControlResult.Stored).id
    settle()
    assertEquals(0, port.dispatches, "a decision the gate held back leaves only on a tap")
    assertEquals(ReceiptStatus.NotSent, rig.outbox.status(allow))
    assertEquals(0 to null, rig.storage.user.operations(env).single { it.id == allow }.let { it.attempts to it.firstSentAtMs })
    assertEquals(Reopened.Going, rig.outbox.retry(allow, t1, SESSION).await())
    settle()
    assertEquals(1, port.dispatches)
  }

  @Test
  fun aRetryThatMustWaitLeavesOnceWhicheverOfTheTapAndTheCatchUpComesFirst() = runTest {
    for (order in listOf("tap, catch-up", "catch-up, tap", "tap and catch-up queued together")) {
      var current = true
      val host = FakeHost(backgroundScope)
      val ledger = CommandLedger(host, refuseText("steer", times = 1))
      val rig = rig(gate = { departure, _ -> if (departure is Departure.Message && departure.run != null && !current) GateAnswer.Wait(WaitReason.ThreadNotCurrent) else GateAnswer.Go })
      val linked = link(host, rig)
      val steer = rig.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
      settle()
      assertTrue(rig.outbox.status(steer) is ReceiptStatus.Rejected)
      current = false
      val reopened =
        when (order) {
          "tap, catch-up" -> {
            val tap = rig.outbox.retry(steer, t1, SESSION)
            runCurrent()
            current = true
            rig.outbox.recheck()
            tap
          }
          "catch-up, tap" -> {
            current = true
            rig.outbox.recheck()
            rig.outbox.retry(steer, t1, SESSION)
          }
          else -> {
            val tap = rig.outbox.retry(steer, t1, SESSION)
            current = true
            rig.outbox.recheck()
            tap
          }
        }
      assertEquals(if (order == "tap, catch-up") Reopened.Waiting else Reopened.Going, reopened.await(), order)
      settle()
      assertEquals(ReceiptStatus.Accepted, rig.outbox.status(steer), order)
      assertEquals(listOf<String?>("steer"), ledger.texts(), order)
      linked.cancel()
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aRefusedMessageWhoseRetryIsArmedShowsWaitingWithNoRetryUntilItLeaves() = runTest {
    for (grant in listOf("same grant", "confirmed under a new grant")) {
      var current = true
      val host = FakeHost(backgroundScope)
      val ledger = CommandLedger(host, refuseText("steer", times = 1))
      val gate = DispatchGate { departure, _ -> if (departure is Departure.Message && departure.run != null && !current) GateAnswer.Wait(WaitReason.ThreadNotCurrent) else GateAnswer.Go }
      val first = rig(gate = gate)
      var linked = link(host, first)
      val steer = first.outbox.message("steer", 1, mode = SendMode.Steer(RunId("r1")))
      settle()
      assertTrue(first.outbox.status(steer) is ReceiptStatus.Rejected, grant)
      current = false
      val rig =
        if (grant == "same grant") {
          assertEquals(Reopened.Waiting, first.outbox.retry(steer, t1, SESSION).await(), grant)
          first
        } else {
          linked.cancel()
          first.outbox.close()
          first.storage.pair("e1")
          val after = rig(first.storage, gate = gate)
          linked = link(host, after)
          settle()
          assertEquals(Reopened.Waiting, after.outbox.confirm(steer, t1).await(), grant)
          after
        }
      settle()
      val armed = assertNotNull(Operations.describe(rig.outbox.receipts.value.getValue(steer), null), grant)
      assertEquals(Triple(OperationPhase.Waiting, false, true), Triple(armed.phase, armed.canRetry, armed.canDiscard), grant)
      current = true
      rig.outbox.recheck()
      settle()
      assertEquals(ReceiptStatus.Accepted, rig.outbox.status(steer), grant)
      assertEquals(listOf<String?>("steer"), ledger.texts(), grant)
      linked.cancel()
      rig.outbox.close()
      rig.storage.close()
    }
  }

  @Test
  fun aDecisionStoredUnderAnOlderGrantIsHeldAndOnlyATapSendsItsOwnCommandUnderTheNewGrant() = runTest {
    val before = rig()
    before.outbox.connect(replying { DispatchOutcome.NoReply }, SESSION)
    settle()
    val allow = (before.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Accept, null), shownQ1, SESSION).await() as ControlResult.Stored).id
    settle()
    assertEquals(ReceiptStatus.Uncertain, before.outbox.status(allow))
    val commandId = before.storage.user.operations(env).single { it.id == allow }.commandId
    before.outbox.close()
    before.storage.pair("e1")
    val after = rig(before.storage)
    val sent = ArrayList<String?>()
    after.outbox.connect(replying { payload -> sent += json(payload).string("commandId"); DispatchOutcome.Accepted }, SESSION)
    settle()
    val receipt = after.outbox.receipts.value.getValue(allow)
    assertEquals(ReceiptStatus.Held(HoldReason.OlderGrant, ReceiptStatus.Uncertain), receipt.status)
    val shown = assertNotNull(Operations.describe(receipt, ControlOutcome.RetryOffered))
    assertEquals(Triple(OperationPhase.NoReply, true, false), Triple(shown.phase, shown.canRetry, shown.canDiscard))
    assertEquals(ControlResult.Duplicate(allow), after.outbox.control(ControlCommand.Respond(t1, q1, ApprovalDecision.Decline, null), shownQ1, SESSION, replaces = after.outbox.seen(allow)).await())
    assertFalse(after.outbox.discard(after.outbox.seen(allow)).await())
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(emptyList(), sent, "a held decision is never sent on its own")
    assertEquals(Reopened.Going, after.outbox.retry(allow, t1, SESSION).await())
    settle()
    assertEquals(ReceiptStatus.Accepted, after.outbox.status(allow))
    assertEquals(listOf<String?>(commandId), sent)
  }
}
