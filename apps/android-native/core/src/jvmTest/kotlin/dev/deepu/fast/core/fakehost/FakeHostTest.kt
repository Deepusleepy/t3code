package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.engine.ConfigMemory
import dev.deepu.fast.core.engine.StreamAsk
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class FakeHostTest {
  private fun json(text: String) = WireJson.parseToJsonElement(text) as JsonObject

  private suspend fun TestScope.session(host: FakeHost, liveness: Liveness = Liveness()) =
    WireSession.open(host, "ws://host/ws", emptyList(), backgroundScope, { testScheduler.currentTime }, liveness)

  private sealed interface Event {
    data class Values(val values: List<JsonElement>) : Event

    data class Ended(val end: StreamEnd) : Event
  }

  private class Opened(private val events: Channel<Event>, private val handle: StreamHandle) {
    suspend fun next(): Event = events.receive().also { if (it is Event.Values) handle.ack() }
  }

  private fun WireSession.stream(tag: String, payload: JsonObject): Opened {
    val events = Channel<Event>(Channel.UNLIMITED)
    val handle =
      subscribe(
        tag,
        payload.toString(),
        object : StreamSink {
          override fun chunk(text: String, start: Int, end: Int) {
            events.trySend(Event.Values((WireJson.parseToJsonElement(text.substring(start, end)) as JsonArray).toList()))
          }

          override fun ended(end: StreamEnd) {
            events.trySend(Event.Ended(end))
          }
        },
      )
    return Opened(events, handle)
  }

  private suspend fun WireSession.values(tag: String, payload: JsonObject, count: Int): List<JsonElement> {
    val stream = stream(tag, payload)
    val out = ArrayList<JsonElement>()
    while (out.size < count) out += (stream.next() as Event.Values).values
    return out
  }

  private suspend fun WireSession.call(tag: String, payload: JsonObject) = call(tag, payload.toString()) { it.readRaw() }

  private val snapshot =
    json("""{"kind":"snapshot","snapshotSequence":4,"projection":{"thread":{"id":"t1","projectId":"p1","title":"x"},"runs":[{"id":"r1","threadId":"t1","attemptIds":["a1"]}],"turnItems":[{"id":"i1","runId":"r1","item":{"id":"i1","messageId":"m1"}}]}}""")

  @Test
  fun theIdTableEncodesExactlyAsUpstreamDoes() {
    val value = json("""{"rows":[{"id":"row:a","count":7,"parentIds":["row:b"],"item":{"ownerId":"row:b","legacyId":3}},{"id":"row:b","count":3,"parentIds":[],"item":{"ownerId":null,"legacyId":0}}]}""")
    val expected = json("""{"rows":[{"id":0,"count":7,"parentIds":[1],"item":{"ownerId":1,"legacyId":2}},{"id":1,"count":3,"parentIds":[],"item":{"ownerId":null,"legacyId":3}}],"ids":["row:a","row:b",3,0]}""")
    assertEquals(expected, HostWire.withIdTable(value, null))
  }

  @Test
  fun aThreadSubscriptionGetsTheFormsItsRequestAskedFor() = runTest {
    val host = FakeHost(backgroundScope)
    host.onStream("orchestration.subscribeThread") { it.emit(snapshot, HostWire.threadSynchronized) }
    val session = session(host)
    val plain = session.values("orchestration.subscribeThread", json("""{"threadId":"t1"}"""), 1)
    assertEquals(listOf<JsonElement>(snapshot), plain)
    val compact = session.values("orchestration.subscribeThread", json("""{"threadId":"t1","acceptCompactIds":true,"acceptBoundedSnapshot":true,"requestCompletionMarker":true}"""), 2)
    val projection = (compact[0] as JsonObject)["projection"] as JsonObject
    assertEquals(JsonArray(listOf("t1", "p1", "r1", "a1", "i1", "m1").map(::JsonPrimitive)), (compact[0] as JsonObject)["ids"])
    assertEquals(json("""{"id":0,"projectId":1,"title":"x"}"""), projection["thread"])
    assertEquals(json("""{"id":4,"runId":2,"item":{"id":4,"messageId":5}}"""), (projection["turnItems"] as JsonArray)[0])
    assertEquals(HostWire.threadSynchronized, compact[1])
    session.close()
  }

  @Test
  fun aStreamAskedForBeforeTheHostProvedItselfHandsOverOnlyWhatThePairedHostSaid() = runTest {
    for (answering in listOf("paired", "other")) {
      val host = FakeHost(backgroundScope)
      host.onStream("subscribeServerConfig") { it.emit(json("""{"version":1,"type":"snapshot","config":{"environment":{"environmentId":"$answering","serverVersion":"0.9.0"}}}""")) }
      host.onStream("orchestration.subscribeShell") { stream -> for (n in 0 until 3) stream.emit(JsonPrimitive(n)) }
      host.faults.delay(80) { it.text.contains("environmentId") }
      val session = asking(host, "orchestration.subscribeShell")
      testScheduler.advanceTimeBy(60)
      runCurrent()
      assertEquals(1, host.sent.count { it.tag == "Chunk" && !it.text.contains("environmentId") }, "the stream was not answered before the config")
      assertFalse(session.info.isCompleted)
      testScheduler.advanceTimeBy(60)
      runCurrent()
      assertEquals(answering == "paired", session.info.isCompleted && !session.info.isCancelled)
      if (answering == "paired") {
        val received = Received()
        session.subscribe("orchestration.subscribeShell", "{}", received)
        assertEquals<List<JsonElement>>(listOf(JsonPrimitive(0)), received.values)
        assertEquals(1, host.requestsFor("orchestration.subscribeShell").size)
      }
      session.close()
    }
  }

  @Test
  fun whatWasAskedForTooEarlyAndIsNotWantedAfterAllIsCalledOff() = runTest {
    val host = FakeHost(backgroundScope)
    host.onStream("subscribeServerConfig") { it.emit(json("""{"version":1,"type":"snapshot","config":{"environment":{"environmentId":"paired","serverVersion":"0.9.0"}}}""")) }
    host.onStream("orchestration.subscribeShell") { stream -> for (n in 0 until 3) stream.emit(JsonPrimitive(n)) }
    val session = asking(host, "orchestration.subscribeShell")
    session.info.await()
    val received = Received()
    session.subscribe("orchestration.subscribeShell", """{"other":1}""", received)
    testScheduler.advanceTimeBy(3_000)
    runCurrent()
    assertEquals<List<JsonElement>>(listOf(JsonPrimitive(0)), received.values)
    assertEquals(1, host.sent.count { it.tag == "Exit" })
    session.close()
  }

  @Test
  fun aHostThatIsNotKnownYetCannotFillTheMemory() = runTest {
    val host = FakeHost(backgroundScope)
    host.onStream("subscribeServerConfig") {}
    val big = JsonPrimitive("x".repeat(1_000_000))
    host.onStream("orchestration.subscribeShell") { stream -> stream.emit(big) }
    val session = asking(host, *Array(6) { "orchestration.subscribeShell" })
    testScheduler.advanceTimeBy(1_000)
    runCurrent()
    assertFalse(session.info.isCompleted)
    assertFalse(session.ended.isCompleted)
    assertEquals(6, host.sent.count { it.tag == "Exit" })
    session.close()
  }

  private suspend fun TestScope.asking(host: FakeHost, vararg tags: String): WireSession {
    val session = WireSession.open(host, "ws://host/ws", emptyList(), backgroundScope, { testScheduler.currentTime }, configMemory = ConfigMemory("paired", "app"))
    for (tag in tags) session.askAhead(StreamAsk(tag, "{}"))
    return session
  }

  private class Received : StreamSink {
    val values = ArrayList<JsonElement>()

    override fun chunk(text: String, start: Int, end: Int) {
      values.addAll(WireJson.parseToJsonElement(text.substring(start, end)) as JsonArray)
    }

    override fun ended(end: StreamEnd) = Unit
  }

  @Test
  fun aKillAtAFrameBoundaryDeliversEveryEarlierFrameAndNoLaterOne() = runTest {
    val deliveredBeforeFrame = listOf(emptyList(), listOf(0), listOf(0, 1, 2), listOf(0, 1, 2))
    for (boundary in 0..3) {
      val host = FakeHost(backgroundScope)
      host.onStream("subscribeServerConfig") { it.emit(json("""{"version":1,"type":"snapshot","config":{"environment":{"serverVersion":"0.9.0"}}}""")) }
      host.onStream("orchestration.subscribeShell") { stream -> for (n in 0 until 3) stream.emit(JsonPrimitive(n)) }
      val session = session(host)
      session.info.await()
      testScheduler.advanceTimeBy(10)
      runCurrent()
      host.faults.killAtServerFrame = host.sent.size + boundary
      val stream = session.stream("orchestration.subscribeShell", JsonObject(emptyMap()))
      val received = ArrayList<JsonElement>()
      while (true) {
        when (val event = stream.next()) {
          is Event.Values -> received += event.values
          else -> break
        }
        if (received.size == 3) break
      }
      assertEquals<List<JsonElement>>(deliveredBeforeFrame[boundary].map { JsonPrimitive(it) }, received, "boundary $boundary")
      if (boundary < 3) assertIs<ConnectionLost>(runCatching { session.call("server.probe", JsonObject(emptyMap())) }.exceptionOrNull())
    }
  }

  @Test
  fun extraDelayReordersRepliesAndADropLosesOne() = runTest {
    val host = FakeHost(backgroundScope)
    host.onCall("echo") { Reply.Success(it.payload) }
    host.faults.delay(500) { it.tag == "Exit" && it.text.contains("\"first\"") }
    host.faults.drop { it.text.contains("\"lost\"") }
    val session = session(host, Liveness(replyTimeoutMs = 2_000))
    val order = ArrayList<String>()
    val first = async { session.call("echo", json("""{"v":"first"}""")).also { order += "first" } }
    val second = async { session.call("echo", json("""{"v":"second"}""")).also { order += "second" } }
    first.await()
    second.await()
    assertEquals(listOf("second", "first"), order)
    assertFailsWith<ReplyTimeout> { session.call("echo", json("""{"v":"lost"}""")) }
    assertEquals(3, host.requestsFor("echo").size)
    session.close()
  }

  @Test
  fun recordedFramesReplayUnderTheNewSubscription() = runTest {
    val trace = Golden.json("detail/trace-stream")["chunks"] as JsonArray
    val recorded = trace.filter { (it as JsonObject)["_tag"] == JsonPrimitive("Chunk") }.flatMap { ((it as JsonObject)["values"] as JsonArray).toList() }
    val host = FakeHost(backgroundScope)
    host.onStream("orchestration.subscribeThread") { it.replay(JsonArray(trace.filter { chunk -> (chunk as JsonObject)["_tag"] == JsonPrimitive("Chunk") })) }
    val session = session(host)
    val replayed = session.values("orchestration.subscribeThread", json("""{"threadId":"t1","requestCompletionMarker":true}"""), recorded.size)
    assertEquals(recorded, replayed)
    session.close()
  }

  @Test
  fun compactIdsApplyOnlyToABoundedSnapshot() = runTest {
    val host = FakeHost(backgroundScope)
    host.onStream("orchestration.subscribeThread") { it.emit(snapshot) }
    val session = session(host)
    val unbounded = session.values("orchestration.subscribeThread", json("""{"threadId":"t1","acceptCompactIds":true}"""), 1)
    assertEquals(listOf<JsonElement>(snapshot), unbounded)
    val bounded = session.values("orchestration.subscribeThread", json("""{"threadId":"t1","acceptCompactIds":true,"acceptBoundedSnapshot":true}"""), 1)
    assertEquals(JsonArray(listOf("t1", "p1", "r1", "a1", "i1", "m1").map(::JsonPrimitive)), (bounded[0] as JsonObject)["ids"])
    session.close()
  }

  @Test
  fun theHostSendsNoNewChunkUntilTheLastOneIsAcknowledged() = runTest {
    val host = FakeHost(backgroundScope)
    lateinit var open: HostStream
    host.onStream("orchestration.subscribeShell") { open = it }
    val session = session(host)
    val stream = session.stream("orchestration.subscribeShell", JsonObject(emptyMap()))
    testScheduler.advanceTimeBy(10)
    runCurrent()
    open.emit(JsonPrimitive(1))
    open.emit(JsonPrimitive(2))
    open.emit(JsonPrimitive(3))
    open.end()
    testScheduler.advanceTimeBy(100)
    runCurrent()
    val requestId = host.requestsFor("orchestration.subscribeShell").single().id
    assertEquals(listOf("Chunk"), host.sent.filter { it.connection == 0 && it.requestId == requestId }.map { it.tag })
    assertEquals(listOf<JsonElement>(JsonPrimitive(1)), (stream.next() as Event.Values).values)
    assertEquals(listOf<JsonElement>(JsonPrimitive(2), JsonPrimitive(3)), (stream.next() as Event.Values).values)
    assertIs<Event.Ended>(stream.next())
    session.close()
  }

  @Test
  fun aRecordedCompactSnapshotReplaysByteForByte() = runTest {
    val compact = HostWire.withIdTable(snapshot, "projection")
    val host = FakeHost(backgroundScope)
    host.onStream("orchestration.subscribeThread") { it.replay(JsonArray(listOf(JsonObject(mapOf("values" to JsonArray(listOf(compact))))))) }
    val session = session(host)
    val replayed = session.values("orchestration.subscribeThread", json("""{"threadId":"t1","acceptCompactIds":true,"acceptBoundedSnapshot":true}"""), 1)
    assertEquals(listOf<JsonElement>(compact), replayed)
    session.close()
  }
}
