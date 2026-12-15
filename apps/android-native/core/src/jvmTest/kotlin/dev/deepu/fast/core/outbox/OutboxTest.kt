package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.LegacyCommand
import dev.deepu.fast.core.persist.LegacyHost
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.OperationKind
import dev.deepu.fast.core.persist.StoredStatus
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class OutboxTest {
  private val env = EnvironmentId("e1")
  private val t1 = ThreadId("t1")
  private val t2 = ThreadId("t2")

  /** The host side of dispatch: commits each command id once and answers a repeat from its receipt, as upstream does. */
  private class Receipts(host: FakeHost, private val answer: (ClientRequest) -> Reply? = { null }) {
    val committed = LinkedHashMap<String, JsonObject>()

    init {
      host.onCall(CommandWire.DISPATCH) { request ->
        answer(request) ?: run {
          committed.getOrPut(request.payload.string("commandId")!!) { request.payload }
          Reply.Success(JsonObject(mapOf("sequence" to JsonPrimitive(committed.size))))
        }
      }
    }

    fun texts() = committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("text") }
  }

  private class Rig(val storage: Storage, val outbox: Outbox, val gen: Long)

  private suspend fun TestScope.rig(storage: Storage? = null): Rig {
    val opened = storage ?: TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val gen = opened.user.registration(env)?.owner?.gen ?: opened.pair("e1").owner.gen
    val outbox = Outbox(env, opened.user, backgroundScope, { testScheduler.currentTime })
    outbox.load()
    return Rig(opened, outbox, gen)
  }

  /** What the engine's link does: keep one session up, and tell the outbox when it changes. */
  private fun TestScope.link(host: FakeHost, rig: Rig, replyTimeoutMs: Long = 2_000): Job =
    backgroundScope.launch {
      while (true) {
        val session =
          try {
            RpcSession.open(host, "ws://host/ws", emptyList(), backgroundScope, { testScheduler.currentTime }, Liveness(replyTimeoutMs = replyTimeoutMs))
          } catch (lost: ConnectionLost) {
            null
          }
        if (session != null) {
          try {
            rig.outbox.connect(RpcCommandPort(session), rig.gen)
            session.ended.await()
          } finally {
            rig.outbox.disconnect()
            session.cancel()
          }
        }
        delay(100)
      }
    }

  private suspend fun Outbox.awaitStatus(id: OperationId, status: ReceiptStatus) = receipts.first { it[id]?.status == status }

  private suspend fun Outbox.message(text: String, revision: Long, thread: ThreadId = t1, mode: SendMode = SendMode.Auto): OperationId =
    (send(MessageCommand(thread, text, emptyList(), mode), revision) as SendResult.Submitted).id

  @Test
  fun aQueuedMessageUsesTheExplicitQueueFormWithNoDeliveryIntent() = runTest {
    val host = FakeHost(backgroundScope)
    val receipts = Receipts(host)
    val rig = rig()
    link(host, rig)
    val modes = listOf(SendMode.Queue, SendMode.Auto, SendMode.Steer(RunId("r1")), SendMode.Restart(RunId("r1")))
    val ids = modes.mapIndexed { index, mode -> rig.outbox.message("m$index", index.toLong() + 1, ThreadId("t$index"), mode) }
    for (id in ids) rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val forms = receipts.committed.values.map { Triple(it["dispatchMode"], it["deliveryIntent"], it["explicitQueue"]) }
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
    val receipts = Receipts(host)
    val rig = rig()
    link(host, rig)
    val first = rig.outbox.send(MessageCommand(t1, "hi", emptyList(), SendMode.Auto), 4)
    val second = rig.outbox.send(MessageCommand(t1, "hi", emptyList(), SendMode.Auto), 4)
    val id = (first as SendResult.Submitted).id
    assertEquals(SendResult.Duplicate(id), second)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, host.requestsFor(CommandWire.DISPATCH).size)
    assertEquals(listOf("hi"), receipts.texts())
  }

  @Test
  fun aKillAtAnyFrameBoundaryDeliversEachMessageOnceInOrderUnderOneCommandId() = runTest {
    for (boundary in 0..6) for (clientSide in listOf(false, true)) {
      val host = FakeHost(backgroundScope)
      if (clientSide) host.faults.killAfterClientFrame = boundary else host.faults.killAtServerFrame = boundary
      val receipts = Receipts(host)
      val rig = rig()
      val link = link(host, rig)
      val a = rig.outbox.message("a", 1)
      val b = rig.outbox.message("b", 2)
      rig.outbox.awaitStatus(a, ReceiptStatus.Accepted)
      rig.outbox.awaitStatus(b, ReceiptStatus.Accepted)
      val label = "boundary $boundary ${if (clientSide) "client" else "server"}"
      assertEquals(listOf("a", "b"), receipts.texts(), label)
      val sentIds = host.requestsFor(CommandWire.DISPATCH).groupBy({ it.payload.string("text") }, { it.payload })
      for ((text, payloads) in sentIds) assertEquals(1, payloads.distinct().size, "$label: $text was resent with a different command")
      assertEquals(emptyList(), rig.storage.user.operations(env), label)
      link.cancel()
      rig.storage.close()
    }
  }

  @Test
  fun aLostReplyOnAHealthySocketResendsTheSameCommand() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 1
    val receipts = Receipts(host) { if (silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("once", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val sent = host.requestsFor(CommandWire.DISPATCH)
    assertEquals(2, sent.size)
    assertEquals(sent[0].payload, sent[1].payload)
    assertEquals(sent[0].connection, sent[1].connection)
    assertEquals(listOf("once"), receipts.texts())
  }

  @Test
  fun aMessageWaitsForTheEarlierOneButStopAndDecisionsDoNot() = runTest {
    val host = FakeHost(backgroundScope)
    val receipts = Receipts(host)
    host.faults.delay(5_000) { it.tag == "Exit" && it.requestId == host.requestsFor(CommandWire.DISPATCH).firstOrNull { r -> r.payload.string("text") == "first" }?.id }
    val rig = rig()
    link(host, rig)
    val first = rig.outbox.message("first", 1)
    val second = rig.outbox.message("second", 2)
    rig.outbox.awaitStatus(first, ReceiptStatus.Sending)
    val stop = rig.outbox.control(ControlCommand.Stop(t1, RunId("run-a")))
    val approve = rig.outbox.control(ControlCommand.Respond(t1, RuntimeRequestId("q1"), ApprovalDecision.Accept, null))
    rig.outbox.awaitStatus(stop, ReceiptStatus.Accepted)
    rig.outbox.awaitStatus(approve, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.Saved, rig.outbox.receipts.value.getValue(second).status)
    assertEquals(listOf("first"), receipts.texts())
    assertEquals("run-a", receipts.committed.values.single { it.string("type") == "run.interrupt" }.string("runId"))
    rig.outbox.awaitStatus(second, ReceiptStatus.Accepted)
    assertEquals(listOf("first", "run.interrupt", "runtime-request.respond", "second"), receipts.committed.values.map { it.string("text") ?: it.string("type") })
  }

  @Test
  fun aProvenRefusalRetriesAsANewCommandForTheSameMessage() = runTest {
    val host = FakeHost(backgroundScope)
    var refuse = true
    val receipts = Receipts(host) { request -> if (refuse) Reply.Fail(HostWire.dispatchRefusal(request.payload.string("commandId")!!, "OrchestratorCommandRejectedError")) else null }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("try", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Rejected("OrchestratorCommandRejectedError"))
    refuse = false
    assertTrue(rig.outbox.retry(id))
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    val (refused, accepted) = host.requestsFor(CommandWire.DISPATCH).map { it.payload }
    assertTrue(refused.string("commandId") != accepted.string("commandId"))
    assertEquals(refused.string("messageId"), accepted.string("messageId"))
    assertEquals(listOf("try"), receipts.texts())
  }

  @Test
  fun anUnknownOutcomeStopsAfterTheAttemptBudgetAndOneTapResendsTheSameCommand() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 3
    Receipts(host) { if (silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("stubborn", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Failed)
    assertTrue(rig.outbox.retry(id))
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, host.requestsFor(CommandWire.DISPATCH).map { it.payload }.distinct().size)
  }

  @Test
  fun anEchoIsFinalSoALateRefusalChangesNothing() = runTest {
    val host = FakeHost(backgroundScope)
    Receipts(host) { request -> Reply.Fail(HostWire.dispatchRefusal(request.payload.string("commandId")!!, "OrchestratorCommandRejectedError")) }
    host.faults.delay(5_000) { it.tag == "Exit" }
    val rig = rig()
    link(host, rig)
    val id = rig.outbox.message("seen", 1)
    rig.outbox.awaitStatus(id, ReceiptStatus.Sending)
    val messageId = rig.outbox.receipts.value.getValue(id).messageId!!
    rig.outbox.echoed(t1, messageId)
    rig.outbox.awaitStatus(id, ReceiptStatus.Echoed)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(ReceiptStatus.Echoed, rig.outbox.receipts.value.getValue(id).status)
    assertEquals(emptyList(), rig.storage.user.operations(env))
    assertFalse(rig.outbox.retry(id))
  }

  @Test
  fun messagesFromAnOlderGrantWaitForConfirmationAndKeepTheirCommand() = runTest {
    val host = FakeHost(backgroundScope)
    val receipts = Receipts(host)
    val before = rig()
    val id = before.outbox.message("before re-pair", 1)
    before.outbox.close()
    before.storage.pair("e1")
    val after = rig(before.storage)
    link(host, after)
    after.outbox.awaitStatus(id, ReceiptStatus.Held(HoldReason.OlderGrant))
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(emptyList(), host.requestsFor(CommandWire.DISPATCH))
    val queuedCommand = before.storage.user.operations(env).single().commandId
    assertTrue(after.outbox.confirm(id))
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(queuedCommand), receipts.committed.keys.toList())
  }

  @Test
  fun aSendCutByProcessDeathIsResentAsTheSameCommandAfterRestart() = runTest {
    val first = FakeHost(backgroundScope)
    val arrived = CompletableDeferred<Unit>()
    Receipts(first) {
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
    val sentBefore = first.requestsFor(CommandWire.DISPATCH).single().payload
    val second = FakeHost(backgroundScope)
    val receipts = Receipts(second)
    val restarted = rig(dying.storage)
    assertEquals(ReceiptStatus.Uncertain, restarted.outbox.receipts.value.getValue(id).status)
    link(second, restarted)
    restarted.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(sentBefore), receipts.committed.values.toList())
  }

  @Test
  fun aControlIssuedOfflineIsNeverSentOnItsOwn() = runTest {
    val host = FakeHost(backgroundScope)
    Receipts(host)
    val rig = rig()
    val stop = rig.outbox.control(ControlCommand.Stop(t2, RunId("r9")))
    assertEquals(ReceiptStatus.NotSent, rig.outbox.receipts.value.getValue(stop).status)
    link(host, rig)
    val probe = rig.outbox.message("after", 1)
    rig.outbox.awaitStatus(probe, ReceiptStatus.Accepted)
    assertEquals(ReceiptStatus.NotSent, rig.outbox.receipts.value.getValue(stop).status)
    assertTrue(rig.outbox.retry(stop))
    rig.outbox.awaitStatus(stop, ReceiptStatus.Accepted)
  }

  @Test
  fun aLostDecisionReplyIsKeptForTheUserNotReplayed() = runTest {
    val host = FakeHost(backgroundScope)
    var silent = 1
    val receipts = Receipts(host) { if (it.payload.string("type") != "message.dispatch" && silent-- > 0) Reply.Silent else null }
    val rig = rig()
    link(host, rig)
    rig.outbox.awaitStatus(rig.outbox.message("connected", 1), ReceiptStatus.Accepted)
    val answer = rig.outbox.control(ControlCommand.Answer(t1, RuntimeRequestId("q1"), mapOf("size" to AnswerValue.Single("Small"))))
    rig.outbox.awaitStatus(answer, ReceiptStatus.Uncertain)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    val decisions = { host.requestsFor(CommandWire.DISPATCH).map { it.payload }.filter { it.string("type") == "runtime-request.respond" } }
    assertEquals(1, decisions().size)
    assertTrue(rig.outbox.retry(answer))
    rig.outbox.awaitStatus(answer, ReceiptStatus.Accepted)
    val (lost, retried) = decisions()
    assertEquals(lost, retried)
    assertEquals(json("""{"size":"Small"}"""), receipts.committed.values.single { it.string("type") == "runtime-request.respond" }["answers"])
  }

  @Test
  fun aDecisionImportedFromTheOldAppIsHeldThenSentOnceAsTheSameCommand() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val payload = """{"type":"runtime-request.respond","commandId":"c-old","threadId":"t1","requestId":"q1","decision":"accept"}"""
    storage.user.commitLegacyImport(
      listOf(LegacyHost(env, "Desk", "https://desk", "{}", 1)),
      listOf(LegacyCommand("c-old", env, t1, OperationKind.Control, null, payload, StoredStatus.Pending, 1, 2, 3)),
    )
    val host = FakeHost(backgroundScope)
    val receipts = Receipts(host)
    val rig = rig(storage)
    link(host, rig)
    val id = OperationId("c-old")
    rig.outbox.awaitStatus(id, ReceiptStatus.Held(HoldReason.Imported))
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    assertEquals(emptyList(), host.requestsFor(CommandWire.DISPATCH))
    assertTrue(rig.outbox.confirm(id))
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(json(payload)), receipts.committed.values.toList())
    assertEquals(emptyList(), storage.user.operations(env))
  }

  private fun json(text: String) = WireJson.parseToJsonElement(text) as JsonObject

  @Test
  fun sendingToAnUnknownHostIsRefusedLocally() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val outbox = Outbox(env, storage.user, backgroundScope, { testScheduler.currentTime })
    outbox.load()
    assertIs<SendResult.NotRegistered>(outbox.send(MessageCommand(t1, "x", emptyList(), SendMode.Auto), 1))
    assertNull(outbox.receipts.value.values.firstOrNull())
  }
}
