package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.testing.threadValues
import dev.deepu.fast.core.wire.ThreadStreamCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class ThreadReducerRulesTest {
  private val window: ThreadState = decodeSnapshot(Golden.wire("dialect/thread-plain"))

  private fun event(name: String, sequence: Long = 91): JsonObject = Golden.values(name).single().replacing("sequence", value = sequence)

  private fun rejection(state: ThreadState?, wire: String, thread: ThreadId = T1): Rejection =
    assertIs<ThreadReduction.Rejected>(ThreadReducer.reduce(state, decodeThread(wire), thread)).reason

  @Test
  fun snapshotOfAnotherThreadIsRejected() {
    val other = ThreadId("t2")
    assertEquals(Rejection.WrongThread(other, T1), rejection(null, Golden.wire("dialect/thread-plain"), other))
  }

  @Test
  fun eventOfAnotherThreadIsConsumedAndChangesNothingElse() {
    val foreign = event("events/A-run.created").replacing("event", "threadId", value = "t9").replacing("event", "payload", "threadId", value = "t9")
    val next = window.reduced(decodeThread(foreign.toString()))
    assertEquals(Seq(91), next.cursor)
    assertSameThread(window.copy(cursor = Seq(91)), next)
    assertSame(window.runs, next.runs)
    val stale = foreign.replacing("sequence", value = 90L)
    assertEquals(ThreadReduction.Unchanged, ThreadReducer.reduce(window, decodeThread(stale.toString()), T1))
    val deletion = event("events/A-thread.deleted").replacing("event", "threadId", value = "t9").replacing("event", "payload", "id", value = "t9")
    assertSameThread(window.copy(cursor = Seq(91)), window.reduced(decodeThread(deletion.toString())))
  }

  @Test
  fun deletedThreadConsumesLaterEventsWithoutApplyingThem() {
    val deleted = window.reduced(decodeThread(event("events/A-thread.deleted").toString()))
    assertTrue(deleted.isDeleted)
    val renamed = event("events/A-thread.metadata-updated", sequence = 92).replacing("event", "payload", "title", value = "Renamed")
    val next = deleted.reduced(decodeThread(renamed.toString()))
    assertEquals(Seq(92), next.cursor)
    assertSameThread(deleted.copy(cursor = Seq(92)), next)
  }

  @Test
  fun afterTheLastPageAnItemBelowTheOldWatermarkLands() {
    val merged = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, decodePage(Golden.wire("dialect/history-plain")), "cursor-1")).state
    assertFalse(merged.timeline.isPartial)
    val late = event("events/B-command_execution").replacing("event", "payload", "id", value = "i-late").replacing("event", "payload", "runId", value = "r0").replacing("event", "payload", "ordinal", value = 2L)
    val next = merged.reduced(decodeThread(late.toString()))
    assertTrue(next.items["i-late"] != null)
    assertTrue(next.timeline.refs().any { it.item.value == "i-late" })
  }

  @Test
  fun valuesThatNeedABaseAreRejectedBeforeTheFirstSnapshot() {
    assertEquals(Rejection.NoBase, rejection(null, event("events/A-run.created").toString()))
    assertEquals(Rejection.NoBase, rejection(null, Golden.values("detail/delta-variants").first().toString()))
    assertEquals(ThreadReduction.Unchanged, ThreadReducer.reduce(null, ThreadStreamValue.Synchronized, T1))
  }

  @Test
  fun valueAtOrBelowTheAppliedSequenceChangesNothing() {
    assertEquals(ThreadReduction.Unchanged, ThreadReducer.reduce(window, decodeThread(event("events/A-run.created", sequence = 90).toString()), T1))
    val delta = Golden.values("detail/delta-variants").first().replacing("sequence", value = 12L)
    assertEquals(ThreadReduction.Unchanged, ThreadReducer.reduce(window, decodeThread(delta.toString()), T1))
  }

  @Test
  fun unknownEventConsumesItsSequenceAndNothingElse() {
    val future = event("events/A-run.created", sequence = 97).replacing("event", "type", value = "future.thing")
    val next = window.reduced(decodeThread(future.toString()))
    assertEquals(Seq(97), next.cursor)
    assertSameThread(window.copy(cursor = Seq(97)), next)
    assertSame(window.items, next.items)
    assertSame(window.timeline, next.timeline)
  }

  @Test
  fun futureEventInAnyKeyOrderConsumesItsSequenceAndNothingElse() {
    for (wire in listOf("""{"kind":"event","sequence":91,"event":{"type":"future","threadId":7}}""", """{"kind":"event","sequence":91,"event":{"threadId":7,"type":"future"}}""")) {
      val next = window.reduced(decodeThread(wire))
      assertEquals(Seq(91), next.cursor)
      assertSame(window.items, next.items)
      assertSame(window.timeline, next.timeline)
    }
  }

  @Test
  fun streamingItemHeldOutsideTheRowsShowsOnItsFirstDelta() {
    val snapshot = Golden.json("dialect/thread-plain")
    val records = (snapshot.getValue("projection") as JsonObject).getValue("turnItems") as JsonArray
    val reasoning = records.map { it as JsonObject }.first { it.string("id") == "i-reasoning" }
    val live =
      reasoning
        .replacing("id", value = "i-live")
        .replacing("ordinal", value = 30L)
        .replacing("runId", value = "r2")
        .replacing("status", value = "running")
        .replacing("streaming", value = true)
        .replacing("text", value = "")
    val held = decodeSnapshot(snapshot.replacing("projection", "turnItems", value = JsonArray(records + live)).replacing("latestLocalTurnOrdinal", value = 30L).toString())
    val rows = held.timeline.refs().size
    val delta = """{"kind":"text-delta","sequence":91,"target":"turn-item","id":"i-live","offset":0,"chunk":"new","occurredAt":"2026-12-15T08:00:00.000Z"}"""
    val next = held.reduced(decodeThread(delta))
    assertEquals("new", assertIs<TurnItem.Reasoning>(next.items["i-live"]).text.toString())
    assertEquals(rows + 1, next.timeline.refs().size)
    assertEquals(ItemId("i-live"), next.timeline.refs().last().item)
    val again = """{"kind":"text-delta","sequence":92,"target":"turn-item","id":"i-live","offset":3,"chunk":"er","occurredAt":"2026-12-15T08:00:00.000Z"}"""
    assertSame(next.timeline, next.reduced(decodeThread(again)).timeline)
  }

  @Test
  fun deltaLookupHandlesMultiPageTimelinesAndOrdinalTies() {
    val snapshot = Golden.json("dialect/thread-plain")
    val records = (snapshot.getValue("projection") as JsonObject).getValue("turnItems") as JsonArray
    val reasoning = records.map { it as JsonObject }.first { it.string("id") == "i-reasoning" }
    val tieUnlisted =
      reasoning
        .replacing("id", value = "i-tie-unlisted")
        .replacing("ordinal", value = 11L)
        .replacing("runId", value = "r2")
        .replacing("status", value = "running")
        .replacing("streaming", value = true)
        .replacing("text", value = "")
    val base =
      decodeSnapshot(
        snapshot.replacing("projection", "turnItems", value = JsonArray(records + tieUnlisted)).toString(),
      )
    val merged = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(base, decodePage(Golden.wire("dialect/history-plain")), "cursor-1")).state
    assertTrue(merged.timeline.pages.size >= 2)
    val rowsBefore = merged.timeline.refs().size
    val firstDelta = """{"kind":"text-delta","sequence":91,"target":"turn-item","id":"i-tie-unlisted","offset":0,"chunk":"a","occurredAt":"2026-12-15T08:00:00.000Z"}"""
    val listed = merged.reduced(decodeThread(firstDelta))
    assertEquals(rowsBefore + 1, listed.timeline.refs().size)
    assertTrue(listed.timeline.refs().any { it.item == ItemId("i-tie-unlisted") })
    val secondDelta = """{"kind":"text-delta","sequence":92,"target":"turn-item","id":"i-tie-unlisted","offset":1,"chunk":"b","occurredAt":"2026-12-15T08:00:00.000Z"}"""
    assertSame(listed.timeline, listed.reduced(decodeThread(secondDelta)).timeline)
  }

  @Test
  fun unknownItemTypeIsHeldAndShownAsUnknown() {
    val future =
      event("events/B-notification")
        .replacing("event", "payload", "type", value = "future_item")
        .replacing("event", "payload", "id", value = "i-future")
        .replacing("event", "payload", "runId", value = "r2")
        .replacing("event", "payload", "ordinal", value = 40L)
    val next = window.reduced(decodeThread(future.toString()))
    assertIs<TurnItem.Unknown>(next.items["i-future"])
    assertEquals(ItemId("i-future"), next.timeline.refs().last().item)
    assertEquals(40, next.watermark)
  }

  @Test
  fun deltaThatDoesNotMatchHeldTextIsRejectedWholeAndNamesTextDeltas() {
    for (value in Golden.values("detail/delta-variants").dropLast(1)) {
      val reason = rejection(window, value.replacing("sequence", value = 95L).toString())
      assertIs<Rejection.DeltaMismatch>(reason)
      assertEquals(OptIn.TextDeltas, reason.form)
    }
    val stream = (Golden.json("detail/trace-stream").getValue("chunks") as JsonArray).map { it.toString() }
    val codec = ThreadStreamCodec(T1)
    var state: ThreadState? = null
    for (value in codec.chunkValues(stream[0]) + codec.chunkValues(stream[1])) state = state.reduced(value)
    val delta = (Golden.json("detail/trace-stream").getValue("chunks") as JsonArray)[2].let { (it as JsonObject).getValue("values") as JsonArray }[0] as JsonObject
    val held = state!!
    assertIs<Rejection.DeltaMismatch>(rejection(held, delta.replacing("offset", value = 2L).toString()))
    assertIs<Rejection.DeltaMismatch>(rejection(held, delta.replacing("mirrorItemId", value = "i-other").toString()))
    val applied = held.reduced(decodeThread(delta.toString()))
    assertEquals("Hi\uD83D\uDE00!", applied.messages["m2"]!!.text.toString())
    assertSame(applied.messages["m2"]!!.text, assertIs<TurnItem.AssistantMessage>(applied.items["i2"]).text)
    assertFalse(applied.messages["m2"]!!.complete)
  }

  @Test
  fun streamedTextStaysInChunksUntilTheMessageCompletes() {
    var state: ThreadState? = null
    for (value in threadValues("detail/snapshot-full-empty")) state = state.reduced(value)
    val stream = (Golden.json("detail/trace-stream").getValue("chunks") as JsonArray).map { it.toString() }
    val codec = ThreadStreamCodec(T1)
    for (value in codec.chunkValues(stream[1])) state = state.reduced(value)
    val chunk = "x".repeat(700)
    var offset = state!!.messages["m2"]!!.text.length
    for (index in 0 until 4) {
      val delta = """{"kind":"text-delta","sequence":${60 + index},"target":"message","id":"m2","mirrorItemId":"i2","offset":$offset,"chunk":"$chunk","occurredAt":"2026-12-15T08:00:00.000Z"}"""
      state = state.reduced(decodeThread(delta))
      offset += chunk.length
    }
    val streaming = state!!.messages["m2"]!!
    assertTrue(streaming.text.chunks.isNotEmpty())
    assertEquals(offset, streaming.text.length)
    val done = """{"kind":"text-delta","sequence":70,"target":"message","id":"m2","mirrorItemId":"i2","offset":$offset,"chunk":"","occurredAt":"2026-12-15T08:00:00.000Z","done":true}"""
    val complete = state.reduced(decodeThread(done))
    assertTrue(complete.messages["m2"]!!.complete)
    assertTrue(complete.messages["m2"]!!.text.chunks.isEmpty())
    assertFalse(assertIs<TurnItem.AssistantMessage>(complete.items["i2"]).streaming)
  }

  @Test
  fun itemWhoseOmittedBodyIsNotHeldIsRejectedAndNamesDedupedBodies() {
    val orphan =
      event("events/B-assistant_message")
        .replacing("event", "payload", "id", value = "i-orphan")
        .replacing("event", "payload", "messageId", value = "m-missing")
        .replacing("event", "payload", "text", value = "")
        .replacing("event", "payload", "textOmitted", value = true)
    val reason = rejection(window, orphan.toString())
    assertEquals(Rejection.MissingBody(ItemId("i-orphan")), reason)
    assertEquals(OptIn.DedupedBodies, reason.form)
  }

  @Test
  fun snapshotWithAHistoryGapIsRefusedUntilThatFormIsSupported() {
    val gapped = Golden.json("dialect/thread-plain").replacing("historyGapCursor", value = "gap-1")
    assertEquals(Rejection.UnsupportedForm(OptIn.HistoryGap), rejection(null, gapped.toString()))
  }

  @Test
  fun pageForACursorThatIsNoLongerOutstandingIsRejected() {
    val page = decodePage(Golden.wire("dialect/history-plain"))
    assertEquals(ThreadReduction.Rejected(Rejection.StaleFill("cursor-0")), ThreadReducer.mergeHistory(window, page, "cursor-0"))
    val merged = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, page, "cursor-1")).state
    assertEquals(window.cursor, merged.cursor)
    assertEquals(listOf("cursor-1", null), merged.timeline.pages.map { it.cursor })
    assertFalse(merged.timeline.isPartial)
    assertEquals(ThreadReduction.Rejected(Rejection.StaleFill("cursor-1")), ThreadReducer.mergeHistory(merged, page, "cursor-1"))
  }

  @Test
  fun rowsNameItemsThatLiveOnceInTheMaps() {
    for (ref in window.timeline.refs()) assertEquals(ref.item, window.item(ref)!!.header.id)
    val update = event("events/B-command_execution").replacing("event", "payload", "id", value = "i-command_execution").replacing("event", "payload", "ordinal", value = 11L)
    val next = window.reduced(decodeThread(update.toString()))
    assertSame(window.timeline, next.timeline)
    assertFalse(window.items["i-command_execution"] === next.items["i-command_execution"])
  }
}
