package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ResidencyTest {
  private val trace = Golden.json("trace/window")
  private val window = decodeSnapshot(trace.getValue("snapshot").toString())
  private val cursor = assertNotNull(window.timeline.olderCursor)

  private fun pageBody(asked: String): JsonObject =
    (trace.getValue("steps") as JsonArray).firstNotNullOf { step ->
      ((step as JsonObject)["history"] as? JsonObject)?.takeIf { (it.getValue("cursor") as JsonPrimitive).content == asked }?.getValue("page") as? JsonObject
    }

  private fun merged(state: ThreadState, reply: HistoryPage): ThreadState =
    Residency.pinUnreplayable(assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(state, reply, cursor)).state, reply, cursor)

  private fun rows(state: ThreadState): List<String> = state.timeline.refs().map { it.item.value }

  private fun entries(body: JsonObject): List<JsonObject> = (body.getValue("items") as JsonArray).map { it as JsonObject }

  private fun JsonObject.with(entries: List<JsonObject>): JsonObject = JsonObject(this + ("items" to JsonArray(entries)))

  @Test
  fun aWindowWithNoFetchedHistoryGivesNothingUp() {
    assertFalse(Residency.holdsHistory(window))
    assertNull(Residency.dropFarPage(window))
  }

  @Test
  fun aFetchedPageIsDroppedWholeBackToItsCursorAndAskingThatCursorAgainRestoresTheSameThread() {
    val reply = decodePage(pageBody(cursor).toString())
    val whole = merged(window, reply)
    assertTrue(Residency.holdsHistory(whole))
    assertEquals(cursor, whole.timeline.pages[0].cursor)
    val dropped = assertNotNull(Residency.dropFarPage(whole))
    assertEquals(cursor, dropped.timeline.olderCursor)
    assertEquals(1, dropped.timeline.pages.size)
    assertEquals(rows(whole).drop(whole.timeline.pages[0].refs.size), rows(dropped))
    assertNull(dropped.items["i-old-user"])
    assertNull(dropped.messages["m-old"])
    assertNull(dropped.deps.inherited["i-parent"])
    assertEquals(whole.cursor, dropped.cursor)
    val again = merged(dropped, decodePage(pageBody(cursor).toString()))
    assertSameThread(whole, again)
    assertEquals(whole.timeline, again.timeline)
    assertEquals(whole.deps.inherited["i-parent"], again.deps.inherited["i-parent"])
  }

  @Test
  fun aPageFiledWithARowItsReplyNeverCarriedGivesUpItsCursorAndIsNeverDropped() {
    val held = window.timeline.refs()
    assertEquals("i-parent", held[0].item.value)
    val plain = pageBody("stale-cursor")
    val carried = entries(plain).drop(1)
    val overlap = WireJsonObject(carried.last().toString().replace("i-old-command", held[1].item.value).replace("\"position\":3", "\"position\":4"))
    val reply = decodePage(plain.with(carried + overlap).toString())
    val unpinned = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, reply, cursor)).state
    assertEquals(listOf("i-parent", "i-old-user", "i-old-agent", "i-old-command"), unpinned.timeline.pages[0].refs.map { it.item.value })
    assertNull(assertNotNull(Residency.dropFarPage(unpinned)).deps.inherited["i-parent"])
    val pinned = Residency.pinUnreplayable(unpinned, reply, cursor)
    assertNull(pinned.timeline.pages[0].cursor)
    assertEquals(unpinned.timeline.pages[0].refs, pinned.timeline.pages[0].refs)
    assertEquals(unpinned.timeline.pages.drop(1), pinned.timeline.pages.drop(1))
    assertSameThread(unpinned, pinned)
    assertNull(Residency.dropFarPage(pinned))
    assertNotNull(pinned.deps.inherited["i-parent"])
  }

  @Test
  fun aPageWhoseReplyCarriedEveryRowKeepsItsCursor() {
    val reply = decodePage(pageBody(cursor).toString())
    val unpinned = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(window, reply, cursor)).state
    assertSame(unpinned, Residency.pinUnreplayable(unpinned, reply, cursor))
    assertSame(window, Residency.pinUnreplayable(window, reply, cursor))
  }

  @Test
  fun aPageThatShowsARequestStillWaitingForTheUserIsKeptUntilTheRequestIsClosed() {
    val lifecycle = (Golden.json("trace/lifecycle").getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    fun lifecycleEvent(sequence: Long) = lifecycle.first { (it.getValue("sequence") as JsonPrimitive).content.toLong() == sequence }
    val card = ((lifecycleEvent(52).getValue("event") as JsonObject).getValue("payload") as JsonObject).replacing("id", value = "i-old-approval").replacing("requestId", value = "rq-old")
    val plain = pageBody("stale-cursor")
    val last = entries(plain).last()
    val asking = JsonObject(last + ("sourceItemId" to JsonPrimitive("i-old-approval")) + ("item" to card))
    val reply = decodePage(plain.with(entries(plain).dropLast(1) + asking).toString())
    fun request(status: String, sequence: Long) =
      JsonObject(lifecycleEvent(113).replacing("event", "payload", "id", value = "rq-old").replacing("event", "payload", "status", value = status) + ("sequence" to JsonPrimitive(sequence)))
    val waiting = merged(window.reduced(decodeThread(request("pending", 91).toString())), reply)
    assertTrue("i-old-approval" in rows(waiting))
    assertNull(Residency.dropFarPage(waiting))
    val closed = waiting.reduced(decodeThread(request("resolved", 92).toString()))
    assertFalse("i-old-approval" in rows(assertNotNull(Residency.dropFarPage(closed))))
  }

  @Test
  fun thePaintTailShowsTheLastRowsWithOnlyTheirRecordsAndClaimsNoOlderHistory() {
    val whole = merged(window, decodePage(pageBody(cursor).toString()))
    val tail = Residency.paintTail(whole, rows = 3)
    assertEquals(rows(whole).takeLast(3), rows(tail))
    assertNull(tail.timeline.olderCursor)
    assertEquals(3, tail.items.size + tail.deps.inherited.size)
    assertNull(tail.messages["m-old"])
    assertEquals(whole.meta, tail.meta)
    assertEquals(whole.cursor, tail.cursor)
    val short = decodeSnapshot(Golden.json("trace/lifecycle").getValue("snapshot").toString())
    assertSame(short, Residency.paintTail(short))
  }

  @Test
  fun thePaintTailDropsHistoricalRunsAttemptsCheckpointsAndPlans() {
    val withHistory =
      window.copy(
        deps =
          window.deps.copy(
            attempts = window.deps.attempts.put("a-old", Attempt("a-old", RunId("r-old"), "n1", AttemptStatus.Completed)),
            checkpoints = window.deps.checkpoints.put("c-old", dev.deepu.fast.core.domain.Checkpoint("c-old", emptyList(), null)),
          )
      )
    val tail = Residency.paintTail(withHistory, rows = 3)
    assertTrue(tail.deps.attempts.isEmpty)
    assertTrue(tail.deps.checkpoints.isEmpty)
    assertTrue(tail.deps.plans.isEmpty)
  }

  @Test
  fun aPageDroppedAndAskedForAgainStillHidesWhatASupersededAttemptOfItsRunSendsLater() {
    val lifecycle = (Golden.json("trace/lifecycle").getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    val farRun = RunId("r-far")
    val superseded = Attempt("attempt-far", farRun, "n1", AttemptStatus.Superseded)
    val known = window.copy(deps = window.deps.copy(attempts = window.deps.attempts.put(superseded.id, superseded)))
    val page = decodePage(pageBody(cursor).toString())
    val far = page.items.getValue("i-old-user")
    val reply = page.copy(items = page.items + ("i-old-user" to far.withHeader(far.header.copy(runId = farRun))))
    val whole = merged(known, reply)
    val reloaded = merged(assertNotNull(Residency.dropFarPage(whole)), reply)
    assertEquals(whole.timeline, reloaded.timeline)
    val late =
      lifecycle.first { (it.getValue("sequence") as JsonPrimitive).content == "55" }
        .replacing("event", "payload", "runId", value = farRun.value)
        .replacing("event", "payload", "id", value = "i-late-result")
        .replacing("sequence", value = 126)
    val expected = whole.reduced(decodeThread(late.toString()))
    val actual = reloaded.reduced(decodeThread(late.toString()))
    assertFalse("i-late-result" in rows(expected))
    assertEquals(rows(expected), rows(actual))
  }

  private fun WireJsonObject(text: String): JsonObject = dev.deepu.fast.core.net.WireJson.parseToJsonElement(text) as JsonObject
}
