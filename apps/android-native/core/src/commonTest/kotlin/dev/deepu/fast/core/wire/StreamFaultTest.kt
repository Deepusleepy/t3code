package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Malformed known values fault without emitting, values before them still arrive, and chunk bounds never change a value. */
class StreamFaultTest {
  private fun event(name: String): JsonObject = Golden.values(name).single()

  private fun JsonObject.eventMember(key: String, value: JsonElement?): JsonObject = replacing("event", key, value = value)

  private fun JsonObject.withEvent(transform: (JsonObject) -> JsonObject): JsonObject = JsonObject(this + ("event" to transform(getValue("event") as JsonObject)))

  private fun reversedMembers(value: JsonObject): JsonObject = JsonObject(value.entries.reversed().associate { it.key to it.value })

  private fun tagLast(payload: Map<String, JsonElement>): JsonObject = JsonObject((payload - "type") + ("type" to payload.getValue("type")))

  private fun tagFirst(payload: Map<String, JsonElement>): JsonObject = JsonObject(mapOf("type" to payload.getValue("type")) + (payload - "type"))

  private fun assertFaults(wire: JsonObject, context: String = wire.toString().take(300)): WireFault =
    assertFailsWith<WireFault>(context) { decodeThread(wire.toString()) }

  @Test
  fun everyRequiredMemberOfEveryKnownItemFaultsWhenMissingWhereverTheTagSits() {
    var checked = 0
    for (variant in ItemTypes.variants) {
      val itemEvent = event("events/B-${variant.type}")
      val payload = (itemEvent.getValue("event") as JsonObject).getValue("payload") as JsonObject
      for (name in variant.requiredNames - "type") {
        if (name !in payload) continue
        for (placed in listOf(tagFirst(payload - name), tagLast(payload - name))) {
          assertFaults(itemEvent.replacing("event", "payload", value = JsonObject(placed)), "${variant.type} without $name")
          checked++
        }
      }
    }
    assertTrue(checked >= 500, "only $checked removals")
  }

  @Test
  fun misshapenVariantMemberFaultsBeforeAndAfterTheTag() {
    for ((name, member, bad) in listOf(Triple("command_execution", "exitCode", JsonPrimitive("x")), Triple("approval_request", "requestKind", JsonPrimitive(5)), Triple("user_message", "text", JsonPrimitive(5)))) {
      val itemEvent = event("events/B-$name")
      val payload = ((itemEvent.getValue("event") as JsonObject).getValue("payload") as JsonObject) + (member to bad)
      for (placed in listOf(tagFirst(JsonObject(payload)), tagLast(JsonObject(payload)))) assertFaults(itemEvent.replacing("event", "payload", value = placed), "$name.$member")
    }
  }

  @Test
  fun knownEventWithoutAPayloadOrWithANonObjectItemFaults() {
    assertFaults(event("events/A-run.created").eventMember("payload", null))
    assertFaults(event("events/B-notification").eventMember("payload", null))
    for (bad in listOf(JsonPrimitive(5), JsonPrimitive("x"), JsonArray(emptyList()), JsonNull)) assertFaults(event("events/B-notification").eventMember("payload", bad))
  }

  @Test
  fun numericEventThreadFaultsAsCompactIdsWithOrWithoutATableInEitherOrder() {
    for (name in listOf("events/A-run.created", "events/B-notification")) {
      val numeric = event(name).eventMember("threadId", JsonPrimitive(0))
      val tabled = numeric + ("ids" to JsonArray(listOf(JsonPrimitive("t1"))))
      for (value in listOf(numeric, JsonObject(tabled))) {
        assertEquals(OptIn.ThreadCompactIds, assertFaults(value).form, name)
        assertEquals(OptIn.ThreadCompactIds, assertFaults(value.withEvent(::reversedMembers)).form, "$name reversed")
      }
    }
  }

  @Test
  fun missingOrMisshapenEventMetadataFaultsForKnownEvents() {
    for (name in listOf("events/A-run.created", "events/B-notification")) {
      val base = event(name)
      val broken =
        listOf(
          "threadId" to null, "occurredAt" to null, "threadId" to JsonNull, "threadId" to JsonPrimitive(""), "threadId" to JsonObject(emptyMap()),
          "occurredAt" to JsonPrimitive(5), "occurredAt" to JsonObject(emptyMap()), "cleanup" to JsonPrimitive("yes"), "cleanup" to JsonPrimitive(1),
        )
      for ((member, value) in broken) {
        assertFaults(base.eventMember(member, value), "$name $member=$value")
        assertFaults(base.eventMember(member, value).withEvent(::reversedMembers), "$name $member=$value reversed")
      }
      val odd = assertIs<ThreadStreamValue.Event>(decodeThread(base.eventMember("occurredAt", JsonPrimitive("yesterday")).toString()))
      assertTrue(odd.event.meta.occurredAt.isMalformed, name)
    }
  }

  @Test
  fun brokenContainersAndUnknownFormsFault() {
    val wires =
      listOf(
        """{"kind":"event","sequence":91,"event":{"type":"future.thing"]}""",
        """{"kind":"event","sequence":91,"event":{"type":"future.thing","payload":[1}}""",
        """{"kind":"event","sequence":91,"event":{"type":"future.thing","payload":{"a":1}""",
        """{"kind":"future-kind","sequence":91}""",
        """{"sequence":91,"kind":7}""",
      )
    for (wire in wires) assertFailsWith<WireFault>(wire) { decodeThread(wire) }
    val delta = Golden.values("detail/delta-variants").first()
    assertEquals(OptIn.TextDeltas, assertFailsWith<WireFault> { decodeThread(delta.replacing("target", value = "future").toString()) }.form)
    assertFailsWith<WireFault> { ShellStreamCodec().decode("""{"sequence":3,"kind":"future-kind"}""") }
  }

  @Test
  fun onlyTheValuesBeforeAFaultEmitAndTheCodecDecodesTheNextChunk() {
    val window = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    val good = event("events/A-run.created").replacing("sequence", value = 91L).replacing("event", "payload", "id", value = "r91")
    val bads =
      listOf(
        event("events/A-run.created").replacing("sequence", value = 92L).eventMember("payload", null) to null,
        event("events/B-notification").replacing("sequence", value = 92L).eventMember("threadId", JsonPrimitive(3)) to OptIn.ThreadCompactIds,
      )
    for ((bad, form) in bads) {
      val codec = ThreadStreamCodec(T1)
      val emitted = ArrayList<ThreadStreamValue>()
      val text = "[$good,$bad,$MARKER]"
      val fault = assertFailsWith<WireFault> { codec.decodeValues(text, 0, text.length) { emitted.add(it) } }
      assertEquals(form, fault.form)
      assertEquals(1, emitted.size)
      val afterGood = window.reduced(emitted.single())
      assertEquals(Seq(91), afterGood.cursor)
      val fresh = event("events/A-run.created").replacing("sequence", value = 92L).replacing("event", "payload", "id", value = "r92")
      val next = codec.chunkValues("""{"_tag":"Chunk","requestId":"20","values":[$fresh,$MARKER]}""")
      assertEquals(listOf(92L), next.filterIsInstance<ThreadStreamValue.Event>().map { it.sequence.value })
      assertEquals(ThreadStreamValue.Synchronized, next.last())
      val after = next.fold(afterGood) { state, value -> state.reduced(value) }
      assertEquals(Seq(92), after.cursor)
      assertTrue(after.runs["r91"] != null && after.runs["r92"] != null)
    }
  }

  @Test
  fun aRoutedChunkDecodesToTheSameValuesAsEachValueAlone() {
    val trace = Golden.json("trace/window-live")
    val values = listOf(trace.getValue("snapshot") as JsonObject) + (trace.getValue("steps") as JsonArray).mapNotNull { (it as JsonObject)["value"] as? JsonObject }
    val codec = ThreadStreamCodec(T1)
    val routed = codec.chunkValues("""{"_tag":"Chunk","requestId":"20","values":${JsonArray(values)}}""")
    assertEquals(values.map { decodeThread(it.toString()) }, routed)
    var standalone: dev.deepu.fast.core.domain.ThreadState? = null
    var viaChunk: dev.deepu.fast.core.domain.ThreadState? = null
    for ((index, value) in values.withIndex()) {
      standalone = standalone.reduced(decodeThread(value.toString()))
      viaChunk = viaChunk.reduced(routed[index])
      assertEquals(standalone.cursor, viaChunk.cursor, "after value $index")
    }
    val split = ThreadStreamCodec(T1)
    val first = split.chunkValues("""{"_tag":"Chunk","requestId":"20","values":[${values[1]}]}""")
    val second = split.chunkValues("""{"_tag":"Chunk","requestId":"20","values":[$MARKER]}""")
    assertEquals(listOf(decodeThread(values[1].toString()), ThreadStreamValue.Synchronized), first + second)
  }

  @Test
  fun oneCodecAlternatingCompactAndPlainFormsDecodesEachAsAFreshOne() {
    val threadForms = listOf("dialect/thread-ids", "dialect/thread-plain", "dialect/thread-all", "dialect/thread-plain", "dialect/thread-deduped")
    val thread = ThreadStreamCodec(T1)
    for (name in threadForms) assertEquals(decodeThread(Golden.wire(name)), thread.decode(Golden.wire(name)), name)
    val shellForms = listOf("dialect/shell-ids", "dialect/shell-plain", "dialect/shell-compact", "dialect/shell-thread-updated-compact", "dialect/shell-thread-updated-plain", "dialect/shell-all")
    val shell = ShellStreamCodec()
    for (name in shellForms) assertEquals(ShellStreamCodec().decode(Golden.wire(name)), shell.decode(Golden.wire(name)), name)
    assertIs<ShellStreamValue.ThreadUpdated>(shell.decode(Golden.wire("dialect/shell-thread-updated-compact")))
  }

  @Test
  fun aHistoryPageIsABoundedReply() {
    for (name in listOf("dialect/history-plain", "dialect/history-all")) {
      val page = Golden.wire(name)
      val text = "[1,$page,2]"
      assertEquals(decodePage(page), ThreadStreamCodec(T1).decodeHistoryPage(text, 3, 3 + page.length), name)
      assertFailsWith<WireFault>(name) { ThreadStreamCodec(T1).decodeHistoryPage(text, 3, 3 + page.length + 2) }
    }
  }

  private companion object {
    const val MARKER = """{"kind":"synchronized"}"""
  }
}
