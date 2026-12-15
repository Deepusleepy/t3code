package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.testing.threadValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ThreadCodecTest {
  private fun fixtures(prefix: String) = Golden.manifest().mapNotNull { it.string("name") }.filter { it.startsWith(prefix) }

  private fun event(name: String) = Golden.values(name).single()

  @Test
  fun everyEventTypeDecodesToAnEventTheReducerKnows() {
    val names = fixtures("events/A-")
    assertEquals(EventTypes.read.size, names.size)
    for (name in names) {
      val value = assertIs<ThreadStreamValue.Event>(threadValues(name).single(), name)
      assertTrue(value.sequence.isKnown, name)
    }
  }

  @Test
  fun everyItemTypeDecodesToItsOwnVariant() {
    val names = fixtures("events/B-")
    assertEquals(ItemTypes.read.size, names.size)
    val variants = HashSet<String>()
    for (name in names) {
      val value = assertIs<ThreadStreamValue.Event>(threadValues(name).single(), name)
      val item = assertIs<ThreadEvent.ItemUpdated>(value.event, name).item
      assertFalse(item is TurnItem.Unknown, name)
      assertEquals("i1", item.header.id.value, name)
      variants.add(item::class.simpleName!!)
    }
    assertEquals(names.size, variants.size)
  }

  @Test
  fun everyDetailFixtureDecodes() {
    assertIs<ThreadStreamValue.Snapshot>(threadValues("detail/snapshot-bounded").single())
    assertIs<ThreadStreamValue.Snapshot>(threadValues("detail/snapshot-full-empty").single())
    assertEquals(4, threadValues("detail/delta-variants").size)
    assertEquals(ThreadStreamValue.Synchronized, threadValues("detail/delta-variants").last())
    val stream = Golden.json("detail/trace-stream").getValue("chunks") as JsonArray
    assertEquals(listOf(1, 3, 2, 2), stream.map { chunk -> ThreadStreamCodec(dev.deepu.fast.core.testing.T1).chunkValues(chunk.toString()).size })
    val escaped = threadValues("framing/chunk-escaped-text").map { assertIs<ThreadStreamValue.TextDelta>(it) }
    assertEquals("quote \" backslash \\ tab \t newline \n emoji \uD83D\uDE00 cjk \u6F22\u5B57 nul-ish \u0001", escaped[0].chunk)
    assertEquals(escaped[0].chunk.length, escaped[1].offset)
  }

  @Test
  fun unknownEventTypeKeepsItsSequenceAndSkipsItsPayload() {
    val future = event("events/A-run.created").replacing("event", "type", value = "future.thing")
    assertEquals(ThreadStreamValue.UnknownEvent(Seq(28), "future.thing"), decodeThread(future.toString()))
  }

  @Test
  fun unknownItemTypeDecodesToAnUnknownItemWithItsHeader() {
    val future = event("events/B-notification").replacing("event", "payload", "type", value = "future_item")
    val item = assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(future.toString())).event).item
    assertEquals("future_item", assertIs<TurnItem.Unknown>(item).type)
    assertEquals("i1", item.header.id.value)
    assertEquals(1, item.header.ordinal)
  }


  @Test
  fun knownRecordMissingARequiredFieldFaults() {
    val noId = event("events/B-notification").replacing("event", "payload", "id", value = null)
    assertFailsWith<WireFault> { decodeThread(noId.toString()) }
    val noThread = event("events/A-run.created").replacing("event", "threadId", value = null)
    assertFailsWith<WireFault> { decodeThread(noThread.toString()) }
  }

  @Test
  fun numericIdWithoutATableFaultsAndNamesTheForm() {
    val numeric = event("events/B-notification").replacing("event", "payload", "id", value = 3L)
    assertEquals(OptIn.ThreadCompactIds, assertFailsWith<WireFault> { decodeThread(numeric.toString()) }.form)
  }

  @Test
  fun idBeyondTheTableFaultsAndNamesTheForm() {
    val snapshot = Golden.json("dialect/thread-ids").replacing("ids", value = JsonArray(emptyList()))
    assertEquals(OptIn.ThreadCompactIds, assertFailsWith<WireFault> { decodeThread(snapshot.toString()) }.form)
  }

  @Test
  fun omittedTextWithNoMessageToRestoreFromFaultsAndNamesTheForm() {
    val snapshot = Golden.json("dialect/thread-deduped")
    val projection = snapshot.getValue("projection") as kotlinx.serialization.json.JsonObject
    val broken = snapshot.replacing("projection", "messages", value = JsonArray((projection.getValue("messages") as JsonArray).drop(1)))
    assertEquals(OptIn.DedupedBodies, assertFailsWith<WireFault> { decodeThread(broken.toString()) }.form)
  }

  @Test
  fun truncatedOrForeignTextFaults() {
    val wire = Golden.wire("dialect/thread-all")
    assertFailsWith<WireFault> { decodeThread(wire.substring(0, wire.length / 2)) }
    assertFailsWith<WireFault> { decodeThread("{\"kind\":\"future-kind\"}") }
    assertFailsWith<WireFault> { decodeThread("[]") }
  }

  @Test
  fun malformedTimestampIsCarriedNotFatal() {
    val odd = event("events/A-run.created").replacing("event", "occurredAt", value = "yesterday")
    val value = assertIs<ThreadStreamValue.Event>(decodeThread(odd.toString()))
    assertTrue(value.event.meta.occurredAt.isMalformed)
  }
  @Test
  fun liveRequestCapabilityKeepsWhetherTheProviderTakesFeedback() {
    for (feedback in listOf(true, false)) {
      val wire = event("events/A-runtime-request.updated").replacing("event", "payload", "responseCapability", "supportsFeedback", value = feedback)
      val request = assertIs<ThreadEvent.RequestUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(wire.toString())).event).request
      assertEquals(ResponseCapability.Live(feedback), request.capability)
    }
  }

  @Test
  fun approvalOrQuestionWithABlankRequestIdFaults() {
    for (name in listOf("events/B-approval_request", "events/B-user_input_request")) {
      for (blank in listOf("", "  ")) {
        val broken = event(name).replacing("event", "payload", "requestId", value = blank)
        assertFailsWith<WireFault>("$name with requestId '$blank'") { decodeThread(broken.toString()) }
      }
    }
  }

  @Test
  fun runtimeModeThisBuildCannotNameReadsAsUnknownNeverFullAccess() {
    val plain = Golden.json("dialect/thread-plain")
    val future = plain.replacing("projection", "thread", "runtimeMode", value = "future-mode")
    assertEquals(RuntimeMode.Unknown, assertIs<ThreadStreamValue.Snapshot>(decodeThread(future.toString())).state.meta.runtimeMode)
    val event = event("events/A-thread.runtime-mode-updated").replacing("event", "payload", "runtimeMode", value = "future-mode")
    assertEquals(RuntimeMode.Unknown, assertIs<ThreadEvent.ThreadReplaced>(assertIs<ThreadStreamValue.Event>(decodeThread(event.toString())).event).thread.runtimeMode)
  }

  @Test
  fun knownItemWithoutABodyItsVariantRequiresFaults() {
    for ((name, field) in listOf("events/B-system_notice" to "message", "events/B-approval_request" to "requestId", "events/B-approval_request" to "requestKind", "events/B-user_input_request" to "requestId", "events/B-run_interrupt_result" to "message")) {
      val broken = event(name).replacing("event", "payload", field, value = null)
      assertFailsWith<WireFault>("$name without $field") { decodeThread(broken.toString()) }
    }
  }

  @Test
  fun snapshotWithoutTheCollectionsItsContractRequiresFaults() {
    val plain = Golden.json("dialect/thread-plain")
    val thread = (plain.getValue("projection") as JsonObject).getValue("thread") as JsonObject
    val bare = JsonObject(mapOf("id" to thread.getValue("id"), "projectId" to thread.getValue("projectId"), "title" to thread.getValue("title")))
    assertFailsWith<WireFault> { decodeThread(plain.replacing("projection", value = JsonObject(mapOf("thread" to bare))).toString()) }
    assertFailsWith<WireFault> { decodeThread(plain.replacing("projection", value = JsonObject(mapOf("thread" to thread))).toString()) }
    assertFailsWith<WireFault> { decodeThread(plain.replacing("projection", "runs", value = null).toString()) }
  }

  @Test
  fun threadRecordWithoutItsRequiredModesOrRunWithoutItsOrdinalFaults() {
    assertFailsWith<WireFault> { decodeThread(event("events/A-thread.metadata-updated").replacing("event", "payload", "runtimeMode", value = null).toString()) }
    assertFailsWith<WireFault> { decodeThread(event("events/A-thread.metadata-updated").replacing("event", "payload", "interactionMode", value = null).toString()) }
    assertFailsWith<WireFault> { decodeThread(event("events/A-run.created").replacing("event", "payload", "ordinal", value = null).toString()) }
  }

  @Test
  fun textDeltaOffsetOutsideTheIntRangeOrFractionalFaults() {
    val delta = Golden.values("detail/delta-variants").first()
    assertFailsWith<WireFault> { decodeThread(delta.replacing("offset", value = 4_294_967_296L).toString()) }
    assertFailsWith<WireFault> { decodeThread(delta.replacing("offset", value = JsonPrimitive(1.5)).toString()) }
    assertFailsWith<WireFault> { decodeThread(delta.replacing("offset", value = -1L).toString()) }
  }

  @Test
  fun threadPayloadThatNamesAnotherThreadThanItsEventFaults() {
    val switched = event("events/A-thread.metadata-updated").replacing("event", "payload", "id", value = "t2")
    assertFailsWith<WireFault> { decodeThread(switched.toString()) }
  }

  @Test
  fun futureEventWithOnlyItsTypeConsumesItsSequence() {
    val value = decodeThread("""{"kind":"event","sequence":41,"event":{"type":"future"}}""")
    assertEquals(ThreadStreamValue.UnknownEvent(Seq(41), "future"), value)
  }

  @Test
  fun futureEventConsumesItsSequenceWhateverItsKeyOrder() {
    val forms =
      listOf(
        """{"kind":"event","sequence":41,"event":{"type":"future","threadId":7}}""",
        """{"kind":"event","sequence":41,"event":{"threadId":7,"type":"future"}}""",
        """{"event":{"payload":{"x":[1]},"occurredAt":5,"threadId":7,"type":"future"},"sequence":41,"kind":"event"}""",
      )
    for (wire in forms) assertEquals(ThreadStreamValue.UnknownEvent(Seq(41), "future"), decodeThread(wire), wire)
  }

  @Test
  fun futureItemWithoutItsEventHeaderConsumesOnlyItsSequence() {
    val value = decodeThread("""{"kind":"event","sequence":41,"event":{"type":"turn-item.updated","payload":{"type":"next"}}}""")
    assertEquals(ThreadStreamValue.UnknownEvent(Seq(41), "turn-item.updated"), value)
    val known = """{"kind":"event","sequence":41,"event":{"type":"turn-item.updated","payload":{"type":"notification"}}}"""
    assertFailsWith<WireFault> { decodeThread(known) }
  }

  @Test
  fun eventWithInternedIdsFaultsAndNamesCompactIds() {
    val interned = event("events/A-run.created").replacing("ids", value = JsonArray(listOf(JsonPrimitive("t1")))).replacing("event", "threadId", value = 0L)
    assertEquals(OptIn.ThreadCompactIds, assertFailsWith<WireFault> { decodeThread(interned.toString()) }.form)
    val typeLast = JsonObject((interned.getValue("event") as JsonObject).let { (it - "type") + ("type" to it.getValue("type")) })
    assertEquals(OptIn.ThreadCompactIds, assertFailsWith<WireFault> { decodeThread(interned.replacing("event", value = typeLast).toString()) }.form)
  }

  @Test
  fun futureItemReadsOnlyItsStableHeader() {
    val future = event("events/B-system_notice").replacing("event", "payload", "type", value = "future_item").replacing("event", "payload", "messageId", value = 7L)
    val item = assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(future.toString())).event).item
    assertEquals("future_item", assertIs<TurnItem.Unknown>(item).type)
    val payload = (event("events/B-system_notice").getValue("event") as JsonObject).getValue("payload") as JsonObject
    val reordered = JsonObject(mapOf("type" to JsonPrimitive("future_item"), "messageId" to JsonPrimitive(7)) + (payload - "type" - "message"))
    val typeFirst = event("events/B-system_notice").replacing("event", "payload", value = reordered)
    assertIs<TurnItem.Unknown>(assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(typeFirst.toString())).event).item)
  }

  @Test
  fun futureItemWithoutAUsableHeaderConsumesOnlyItsSequence() {
    val headless = event("events/B-system_notice").replacing("event", "payload", "type", value = "future_item").replacing("event", "payload", "ordinal", value = null)
    assertEquals(ThreadStreamValue.UnknownEvent(Seq(66), "turn-item.updated"), decodeThread(headless.toString()))
  }

  @Test
  fun knownItemWhoseReadFieldHasTheWrongShapeFaults() {
    val odd = event("events/B-command_execution").replacing("event", "payload", "exitCode", value = "not a number")
    assertFailsWith<WireFault> { decodeThread(odd.toString()) }
  }

  @Test
  fun snapshotCursorWithoutTheMoreFlagStillMarksThePartialWindow() {
    val snapshot = Golden.json("dialect/thread-plain").replacing("hasMoreHistory", value = false)
    val state = assertIs<ThreadStreamValue.Snapshot>(decodeThread(snapshot.toString())).state
    assertEquals("cursor-1", state.timeline.olderCursor)
    assertTrue(state.timeline.isPartial)
  }

  @Test
  fun reorderedEnvelopeEventAndItemKeysDecodeIdentically() {
    val delta = Golden.values("detail/delta-variants").first()
    val reorderedDelta = JsonObject(delta.entries.reversed().associate { it.key to it.value })
    assertEquals(decodeThread(delta.toString()), decodeThread(reorderedDelta.toString()))

    val itemEvent = event("events/B-command_execution")
    val innerEvent = itemEvent.getValue("event") as JsonObject
    val innerPayload = innerEvent.getValue("payload") as JsonObject
    val payloadVariantFirst = JsonObject(innerPayload.entries.reversed().associate { it.key to it.value })
    val eventPayloadFirst =
      JsonObject(
        mapOf("payload" to payloadVariantFirst) +
          (innerEvent - "payload"),
      )
    val envelopeKindLast = JsonObject(mapOf("event" to eventPayloadFirst, "sequence" to itemEvent.getValue("sequence"), "kind" to itemEvent.getValue("kind")))
    assertEquals(decodeThread(itemEvent.toString()), decodeThread(envelopeKindLast.toString()))
  }
}
