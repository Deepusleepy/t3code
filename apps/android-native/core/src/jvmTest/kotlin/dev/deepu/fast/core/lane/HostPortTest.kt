package dev.deepu.fast.core.lane

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.lane.wire.ArchiveThread
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.lane.wire.ForceStopOutcome
import dev.deepu.fast.core.lane.wire.ForceStopThread
import dev.deepu.fast.core.lane.wire.ForceStopped
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.RenameThread
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.Registry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class HostPortTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)
  private val thread = ThreadId("thread-1")

  private suspend fun TestScope.paired(): Pair<CoreRig, HostPort> {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig to (rig.core as Registry).port(env)!!
  }

  private fun <T> CoreRig.finish(pending: Deferred<T>, stepMs: Long = 100, limitMs: Long = 60_000): T {
    var waited = 0L
    while (!pending.isCompleted && waited < limitMs) {
      pass(stepMs)
      waited += stepMs
    }
    return pending.getCompleted()
  }

  private fun CoreRig.dispatches() = host.requestsFor(CommandLedger.DISPATCH)

  private fun CoroutineScope.archive(port: HostPort, commandId: String) = async { port.command(PlainRpcs.archiveThread, ArchiveThread(commandId, thread)) }

  @Test
  fun aCommandLandsOnceAndAnswersWithItsSequence() = runTest {
    val (rig, port) = paired()
    val outcome = rig.finish(archive(port, "c-1"))
    assertIs<Dispatched>(assertIs<Outcome.Ok<Dispatched>>(outcome).value)
    assertEquals(listOf("thread.archive"), rig.world.ledger.committed.values.map { it.string("type") })
    rig.assertQuiet()
  }

  @Test
  fun aCommandWhoseReplyIsLostIsSentOnceMoreWithTheSameIdAndLandsOnce() = runTest {
    val (rig, port) = paired()
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    val pending = archive(port, "c-lost")
    rig.pass(50)
    rig.host.connections.last().kill()
    val outcome = assertIs<Outcome.Ok<Dispatched>>(rig.finish(pending))
    assertEquals(listOf("c-lost", "c-lost"), rig.dispatches().map { it.payload.string("commandId") })
    assertEquals(1, rig.world.ledger.committed.size)
    assertEquals(rig.world.sequenceNow, outcome.value.sequence)
  }

  @Test
  fun aCommandThatLeftAndLostItsReplyStaysUnconfirmedWhenNoSessionComesBack() = runTest {
    val (rig, port) = paired()
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    val pending = archive(port, "c-gone")
    rig.pass(50)
    rig.host.refuseUpgrades = 503
    rig.host.connections.last().kill()
    assertEquals(Outcome.Unconfirmed, rig.finish(pending))
    assertEquals(1, rig.dispatches().size)
  }

  @Test
  fun aCallWhoseReplyIsLostIsNotSentAgain() = runTest {
    val (rig, port) = paired()
    rig.host.onCall(PlainRpcs.forceStopThread.tag) { Reply.Success(JsonObject(mapOf("outcome" to JsonPrimitive("killed"), "sharedWithThreadIds" to JsonArray(emptyList())))) }
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"killed\"") }
    val pending = async { port.call(PlainRpcs.forceStopThread, ForceStopThread(thread, RunId("run-1"))) }
    rig.pass(50)
    rig.host.connections.last().kill()
    assertEquals(Outcome.Unconfirmed, rig.finish(pending))
    assertEquals(1, rig.host.requestsFor(PlainRpcs.forceStopThread.tag).size)
    val again = async { port.call(PlainRpcs.forceStopThread, ForceStopThread(thread, RunId("run-1"))) }
    assertEquals(ForceStopOutcome.Killed, assertIs<Outcome.Ok<ForceStopped>>(rig.finish(again)).value.outcome)
  }

  @Test
  fun aRefusedCommandSaysWhyAndCommitsNothing() = runTest {
    val (rig, port) = paired()
    CommandLedger(rig.host) { request -> CommandLedger.refusal(request) }
    val outcome = rig.finish(async { port.command(PlainRpcs.renameThread, RenameThread("c-rename", thread, "New name")) })
    assertEquals(Outcome.Refused("OrchestratorCommandRejectedError", "Command rejected"), outcome)
    assertEquals(1, rig.dispatches().size)
  }

  @Test
  fun aReplyThisBuildCannotReadIsUnreadableAndTheSessionStaysUp() = runTest {
    val (rig, port) = paired()
    rig.host.onCall(PlainRpcs.ensureScratch.tag) { Reply.Success(JsonObject(mapOf("path" to JsonPrimitive("/tmp")))) }
    val outcome = rig.finish(async { port.call(PlainRpcs.ensureScratch, Unit) })
    assertIs<Outcome.Unreadable>(outcome)
    assertEquals(1, rig.host.connections.count { it.open })
    assertIs<Outcome.Ok<Dispatched>>(rig.finish(archive(port, "c-after")))
  }

  @Test
  fun withNoSessionWithinTheWaitNothingLeavesAndItIsOffline() = runTest {
    val (rig, port) = paired()
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass()
    val outcome = rig.finish(archive(port, "c-offline"))
    assertEquals(Outcome.Offline, outcome)
    assertEquals(0, rig.dispatches().size)
  }

  @Test
  fun aRevokedGrantIsNotPermitted() = runTest {
    val (rig, port) = paired()
    val descriptor = HttpResponse(200, """{"environmentId":"${FakeWorld.ENVIRONMENT}","label":"host","orchestrationProtocolVersion":2}""")
    rig.host.onHttp { if (it.url.endsWith("/environment")) descriptor else HttpResponse(401, """{"credentialFailureReason":"session_revoked"}""") }
    rig.host.refuseUpgrades = 401
    rig.host.killAll()
    rig.pass(1_000)
    val outcome = rig.finish(archive(port, "c-revoked"))
    assertEquals(Outcome.NotPermitted, outcome)
    assertEquals(0, rig.dispatches().size)
  }
}
