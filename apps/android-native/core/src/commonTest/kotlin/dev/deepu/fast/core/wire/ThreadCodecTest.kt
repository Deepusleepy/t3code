package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.OptIn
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

class ThreadCodecTest {
  private fun fixtures(prefix: String) = Golden.manifest().mapNotNull { it.string("name") }.filter { it.startsWith(prefix) }

  private fun event(name: String) = Golden.values(name).single()

  @Test
  fun everyEventTypeDecodesToAnEventTheReducerKnows() {
    val names = fixtures("events/A-")
    assertEquals(EventTypes.read.size, names.size)
    for (name in names) {
      val value = assertIs<ThreadStreamValue.Event>(threadValues(name).single(), name)
      assertFalse(value.event is ThreadEvent.Unknown, name)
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
    val value = assertIs<ThreadStreamValue.Event>(decodeThread(future.toString()))
    assertEquals(Seq(28), value.sequence)
    assertEquals("future.thing", assertIs<ThreadEvent.Unknown>(value.event).type)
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
  fun knownItemWithUnexpectedFieldShapesStillDecodes() {
    val odd = event("events/B-command_execution").replacing("event", "payload", "exitCode", value = "not a number")
    val item = assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(odd.toString())).event).item
    assertNull(assertIs<TurnItem.CommandExecution>(item).exitCode)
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
}
