package dev.deepu.fast.core.golden

import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.AccessTokenResult
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.sync.Applied
import dev.deepu.fast.core.sync.Collection
import dev.deepu.fast.core.sync.DeltaMismatch
import dev.deepu.fast.core.sync.HistoryMerge
import dev.deepu.fast.core.sync.ThreadReducer
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class GoldenWireTest {
  @Test
  fun everyServerFixtureParsesAsFrames() {
    val serverFrames = Golden.manifest().filter { it.string("direction") == "server" }
    for (entry in serverFrames) {
      val name = entry.string("name")!!
      val trace = (dev.deepu.fast.core.net.WireJson.parseToJsonElement(Golden.text(name)) as? JsonObject)?.get("chunks") as? kotlinx.serialization.json.JsonArray
      val frames = trace?.flatMap { RpcFrames.parse(it.toString()) } ?: RpcFrames.parse(Golden.text(name))
      assertTrue(frames.isNotEmpty(), entry.string("name"))
      assertTrue(frames.none { it is ServerFrame.Unknown }, entry.string("name"))
    }
    assertTrue(serverFrames.size > 100)
  }

  @Test
  fun framingVariantsDecode() {
    assertIs<ServerFrame.Ping>(RpcFrames.parse(Golden.text("framing/ping")).single())
    assertIs<ServerFrame.Eof>(RpcFrames.parse(Golden.text("framing/eof")).single())
    val array = RpcFrames.parse(Golden.text("framing/envelope-array"))
    assertEquals(2, array.size)
    assertIs<ServerFrame.Pong>(array[0])
    assertEquals("6", (array[1] as ServerFrame.Chunk).requestId)
    val nullExit = RpcFrames.parse(Golden.text("framing/exit-success-null")).single() as ServerFrame.Exit
    assertEquals(JsonNull, (nullExit.result as ExitResult.Success).value)
    val typed = RpcFrames.parse(Golden.text("framing/exit-typed-encoded")).single() as ServerFrame.Exit
    val fail = (typed.result as ExitResult.Failure).causes.single() as FailureCause.Fail
    assertEquals("OrchestrationV2DispatchCommandError", (fail.error as JsonObject).string("_tag"))
    val die = RpcFrames.parse(Golden.text("framing/exit-die")).single() as ServerFrame.Exit
    assertIs<FailureCause.Die>((die.result as ExitResult.Failure).causes.single())
    val interrupt = RpcFrames.parse(Golden.text("framing/exit-interrupt")).single() as ServerFrame.Exit
    assertIs<FailureCause.Interrupt>((interrupt.result as ExitResult.Failure).causes.single())
    assertIs<ServerFrame.Defect>(RpcFrames.parse(Golden.text("framing/defect")).single())
  }

  @Test
  fun escapedTextAndSurrogatesSurviveDecoding() {
    val chunk = RpcFrames.parse(Golden.text("framing/chunk-escaped-text")).single() as ServerFrame.Chunk
    val first = (chunk.values[0] as JsonObject).string("chunk")!!
    assertTrue(first.contains("\"") && first.contains("\\") && first.contains("😀") && first.contains("漢字"))
    assertEquals(first.length.toLong(), (chunk.values[1] as JsonObject)["offset"].toString().toLong())
  }

  @Test
  fun clientRequestsMatchOurEncoder() {
    val expected = Golden.json("detail/request-bounded")
    val ours = WireJson.parseToJsonElement(RpcFrames.request(expected.string("id")!!, expected.string("tag")!!, expected.obj("payload")!!)) as JsonObject
    assertEquals(expected, ours)
  }

  @Test
  fun discoveryAndTokenDecode() {
    val descriptor = WireJson.decodeFromString(EnvironmentDescriptor.serializer(), Golden.text("auth/descriptor"))
    assertEquals(2, descriptor.orchestrationProtocolVersion)
    assertTrue(descriptor.capability("threadStop"))
    val legacy = WireJson.decodeFromString(EnvironmentDescriptor.serializer(), Golden.text("auth/descriptor-legacy"))
    assertEquals(1, legacy.orchestrationProtocolVersion)
    assertFalse(legacy.capability("threadStop"))
    val bearer = WireJson.decodeFromString(AccessTokenResult.serializer(), Golden.text("auth/token-bearer"))
    assertEquals("Bearer", bearer.tokenType)
    assertEquals(2_592_000, bearer.expiresInSeconds)
  }

  private fun emptyProjection() = ThreadReducer.snapshot(Golden.values("detail/snapshot-full-empty").single())

  @Test
  fun everyDomainEventAndItemVariantApplies() {
    val events = Golden.manifest().map { it.string("name")!! }.filter { it.startsWith("events/") }
    assertEquals(77, events.size)
    for (name in events) {
      val projection = emptyProjection()
      val value = Golden.values(name).single()
      val result = ThreadReducer.apply(projection, value.obj("event")!!)
      assertEquals(Applied.Changed, result, name)
    }
  }

  @Test
  fun everyItemVariantIsVisibleAfterItsEvent() {
    for (name in Golden.manifest().map { it.string("name")!! }.filter { it.startsWith("events/B-") }) {
      val projection = emptyProjection()
      ThreadReducer.apply(projection, Golden.values(name).single().obj("event")!!)
      assertEquals(1, projection.visible.size, name)
      assertEquals(name.removePrefix("events/B-"), projection.visible.single().item.string("type"))
    }
  }

  @Test
  fun futureEventTypesAreSkippedButKnownBrokenOnesFail() {
    val projection = emptyProjection()
    val future = WireJson.parseToJsonElement("""{"id":"e9","threadId":"t1","occurredAt":"2026-12-15T08:00:00.000Z","type":"thread.teleported","payload":{}}""") as JsonObject
    assertEquals(Applied.Skipped, ThreadReducer.apply(projection, future))
    val futureItem = Golden.values("events/B-reasoning").single().obj("event")!!.let { event ->
      JsonObject(event + ("payload" to JsonObject(event.obj("payload")!! + ("type" to JsonPrimitive("hologram")))))
    }
    assertEquals(Applied.Skipped, ThreadReducer.apply(projection, futureItem))
    val broken = Golden.values("events/A-run.created").single().obj("event")!!.let { JsonObject(it - "payload") }
    assertFailsWith<dev.deepu.fast.core.net.MalformedWire> { ThreadReducer.apply(projection, broken) }
  }

  @Test
  fun streamingTraceMatchesTheSpec() {
    val chunks = (Golden.json("detail/trace-stream")["chunks"] as kotlinx.serialization.json.JsonArray).map { (it as JsonObject)["values"] as kotlinx.serialization.json.JsonArray }
    val projection = ThreadReducer.snapshot(chunks[0].single() as JsonObject)
    for (value in chunks[1]) ThreadReducer.apply(projection, (value as JsonObject).obj("event")!!)
    assertEquals("Hi😀", projection.messages["m2"]!!.string("text"))
    assertEquals(4, projection.messages["m2"]!!.string("text")!!.length)
    val deltas = chunks[2].map { it as JsonObject }
    ThreadReducer.applyTextDelta(projection, deltas[0])
    assertEquals("Hi😀!", projection.messages["m2"]!!.string("text"))
    assertEquals("Hi😀!", projection.turnItems["i2"]!!.string("text"))
    ThreadReducer.applyTextDelta(projection, deltas[1])
    assertEquals("false", projection.messages["m2"]!!["streaming"].toString())
    assertEquals("completed", projection.turnItems["i2"]!!.string("status"))
    assertEquals("Hi😀!", projection.visible.single { it.sourceItemId == "i2" }.item.string("text"))
    ThreadReducer.apply(projection, (chunks[3][0] as JsonObject).obj("event")!!)
    assertEquals("completed", projection.runs["r1"]!!.string("status"))
  }

  @Test
  fun deltaWithWrongOffsetChangesNothing() {
    val chunks = (Golden.json("detail/trace-stream")["chunks"] as kotlinx.serialization.json.JsonArray).map { (it as JsonObject)["values"] as kotlinx.serialization.json.JsonArray }
    val projection = ThreadReducer.snapshot(chunks[0].single() as JsonObject)
    for (value in chunks[1]) ThreadReducer.apply(projection, (value as JsonObject).obj("event")!!)
    val good = chunks[2][0] as JsonObject
    val badOffset = JsonObject(good + ("offset" to JsonPrimitive(3)))
    assertFailsWith<DeltaMismatch> { ThreadReducer.applyTextDelta(projection, badOffset) }
    val wrongMirror = JsonObject(good + ("mirrorItemId" to JsonPrimitive("nope")))
    assertFailsWith<DeltaMismatch> { ThreadReducer.applyTextDelta(projection, wrongMirror) }
    assertEquals("Hi😀", projection.messages["m2"]!!.string("text"))
    assertEquals("Hi😀", projection.turnItems["i2"]!!.string("text"))
  }

  @Test
  fun deltaVariantsNeedTheirBaseRecords() {
    val projection = emptyProjection()
    for (value in Golden.values("detail/delta-variants").filter { it.string("kind") == "text-delta" }) {
      assertFailsWith<DeltaMismatch> { ThreadReducer.applyTextDelta(projection, value) }
    }
  }

  @Test
  fun boundedSnapshotKeepsCursorAndSharesLocalItems() {
    val projection = ThreadReducer.snapshot(Golden.values("detail/snapshot-bounded").single())
    assertEquals("eyJ2IjoxLCJzZXEiOjQwLCJzdCI6InQxIiwic2kiOiJpMiIsInAiOjEsIm8iOjJ9", projection.historyCursor)
    assertTrue(projection.hasMoreHistory)
    assertEquals(2L, projection.latestLocalTurnOrdinal)
    assertTrue(projection.visible.single().item === projection.turnItems["i2"])
  }

  @Test
  fun historyPagePrependsOlderRowsAndNeverRollsBack() {
    val projection = ThreadReducer.snapshot(Golden.values("detail/snapshot-bounded").single())
    val page = Golden.json("detail/history-page")
    assertEquals(1, HistoryMerge.apply(projection, page))
    assertEquals(listOf("i1", "i2"), projection.visible.map { it.sourceItemId })
    assertNull(projection.historyCursor)
    assertFalse(projection.hasMoreHistory)
    assertEquals(0, HistoryMerge.apply(projection, page))
    assertEquals(2, projection.visible.size)
    assertEquals(2, projection[Collection.Messages].size)
  }
}
