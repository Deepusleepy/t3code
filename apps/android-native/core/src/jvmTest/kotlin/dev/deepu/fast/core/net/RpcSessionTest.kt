package dev.deepu.fast.core.net

import dev.deepu.fast.core.testing.FakeSockets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class RpcSessionTest {
  private val empty = JsonObject(emptyMap())

  @Test
  fun unaryCallsUseFreshDecimalIdsAndResolveByExit() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    val first = async { session.call("server.probe", empty) }
    val second = async { session.call("server.probe", empty) }
    runCurrent()
    val a = server.next()
    val b = server.next()
    assertEquals("Request", a.string("_tag"))
    assertNotEquals(a.string("id"), b.string("id"))
    assertTrue(a.string("id")!!.all { it.isDigit() })
    server.exitSuccess(b.string("id")!!, JsonPrimitive("second"))
    server.exitSuccess(a.string("id")!!, JsonPrimitive("first"))
    assertEquals(JsonPrimitive("first"), first.await())
    assertEquals(JsonPrimitive("second"), second.await())
    session.close()
  }

  @Test
  fun eachChunkIsAckedOnceWhenTakenEvenWithManyValues() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    val stream = session.stream("orchestration.subscribeShell", empty)
    val request = server.next()
    val id = request.string("id")!!
    server.chunk(id, JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive(3))
    server.chunk(id, JsonPrimitive(4))
    runCurrent()
    assertTrue(server.fromClient.isEmpty, "no ack before the consumer takes the chunk")
    assertEquals(3, (stream.next() as StreamEvent.Values).values.size)
    val ack = server.next(skipControl = false)
    assertEquals(JsonObject(mapOf("_tag" to JsonPrimitive("Ack"), "requestId" to JsonPrimitive(id))), ack)
    stream.next()
    assertEquals("Ack", server.next(skipControl = false).string("_tag"))
    stream.cancel()
    assertEquals("Interrupt", server.next(skipControl = false).string("_tag"))
    session.close()
  }

  @Test
  fun envelopeArraysRouteInOrder() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    val stream = session.stream("orchestration.subscribeThread", empty)
    val id = server.next().string("id")!!
    server.push("""[{"_tag":"Pong"},{"_tag":"Chunk","requestId":"$id","values":[{"kind":"synchronized"}]},{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":null}}]""")
    assertIs<StreamEvent.Values>(stream.next())
    assertIs<StreamEvent.Ended>(stream.next())
    session.close()
  }

  @Test
  fun pingsAfterFiveSecondsIdleAndTimesOutWithoutTraffic() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    advanceTimeBy(4_900)
    assertTrue(server.fromClient.isEmpty)
    advanceTimeBy(200)
    assertEquals("Ping", server.next(skipControl = false).string("_tag"))
    server.push("""{"_tag":"Pong"}""")
    advanceTimeBy(4_000)
    assertTrue(server.fromClient.isEmpty, "inbound traffic resets the idle timer")
    advanceTimeBy(20_000)
    assertEquals(SessionEnd.LivenessTimeout, session.ended.await())
  }

  @Test
  fun defectAndSocketLossFailOutstandingWork() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    val call = async { runCatching { session.call("server.probe", empty) } }
    val stream = session.stream("orchestration.subscribeShell", empty)
    runCurrent()
    server.push("""{"_tag":"Defect","defect":"Protocol error"}""")
    assertIs<ConnectionLost>(call.await().exceptionOrNull())
    assertIs<StreamEvent.Lost>(stream.next())
    assertFailsWith<ConnectionLost> { session.call("server.probe", empty) }
  }

  @Test
  fun refusedUpgradeReportsHttpCode() = runTest {
    val sockets = FakeSockets(refuseWith = { 401 })
    val failure = assertFailsWith<ConnectionLost> { RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime }) }
    assertEquals(401, (failure.end as SessionEnd.Closed).httpCode)
  }

  @Test
  fun typedFailuresSurfaceTheirError() = runTest {
    val sockets = FakeSockets()
    val session = RpcSession.open(sockets, "ws://h/ws", emptyList(), backgroundScope, { testScheduler.currentTime })
    val server = sockets.nextConnection()
    val call = async { runCatching { session.call("orchestration.dispatchCommand", empty) } }
    val id = server.next().string("id")!!
    server.push("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"EnvironmentAuthorizationError","message":"Permission required","requiredScope":"orchestration:operate"}}]}}""")
    val failure = call.await().exceptionOrNull() as RpcFailed
    assertEquals("EnvironmentAuthorizationError", failure.typedError?.string("_tag"))
    session.close()
  }
}
