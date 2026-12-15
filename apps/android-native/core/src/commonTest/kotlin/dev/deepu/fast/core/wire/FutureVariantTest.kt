package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Future events and items, each in the exact member order the fixture holds, checked against what the
 * upstream schema decoded the same value to when the fixture was generated.
 */
class FutureVariantTest {
  private val window: ThreadState = decodeSnapshot(Golden.wire("dialect/thread-plain"))

  private class Case(val fixture: String, val json: JsonObject) {
    val label = "$fixture ${json.string("name")}"
    val value = (json.getValue("values") as JsonArray).first() as JsonObject
    val upstream = (json.getValue("upstream") as JsonArray).map { it as JsonObject }
  }

  private val cases = listOf(MATRIX, EDGES).flatMap { fixture -> (Golden.json(fixture).getValue("cases") as JsonArray).map { Case(fixture, it as JsonObject) } }

  /** A future item this client shows as an unsupported row: usable id, ordinal, event thread and time. Upstream never shows one. */
  private fun rendersARow(case: Case): Boolean =
    if (case.fixture == MATRIX) case.json.string("identity") == "present" && case.json.string("metadata") == "t1"
    else case.json.string("name") in setOf("item/usable", "item/zero-ordinal", "item/bad-optional-header")

  private fun decodeChunk(vararg values: String): Pair<List<ThreadStreamValue>, Throwable?> {
    val emitted = ArrayList<ThreadStreamValue>()
    val text = values.joinToString(",", "[", "]")
    val fault = runCatching { ThreadStreamCodec(T1).decodeValues(text, 0, text.length) { emitted.add(it) } }.exceptionOrNull()
    return emitted to fault
  }

  private fun sequenceOf(value: ThreadStreamValue): Long? =
    when (value) {
      is ThreadStreamValue.Event -> value.sequence.value
      is ThreadStreamValue.UnknownEvent -> value.sequence.value
      else -> null
    }

  @Test
  fun everyFutureValueConsumesWhatUpstreamConsumesAndTheMarkerStillArrives() {
    assertEquals(48, cases.count { it.fixture == MATRIX })
    assertEachCase { case -> checkAgainstUpstream(case) }
  }

  private fun assertEachCase(check: (Case) -> Unit) {
    val failures = cases.mapNotNull { case -> runCatching { check(case) }.exceptionOrNull()?.let { "${case.label}: ${it.message}" } }
    if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} cases failed:\n" + failures.joinToString("\n"))
  }

  private fun checkAgainstUpstream(case: Case) {
    val (emitted, fault) = decodeChunk(case.value.toString(), MARKER)
    if (case.upstream.first().string("kind") == "fault") {
      assertIs<WireFault>(fault, "upstream faults, emitted $emitted")
      assertEquals(emptyList(), emitted)
      return
    }
    assertEquals(case.upstream.mapNotNull { (it["sequence"] as? JsonPrimitive)?.longOrNull }, emitted.mapNotNull(::sequenceOf), "emitted sequences, fault ${fault?.message}")
    assertNull(fault, fault?.message)
    assertEquals(2, emitted.size)
    assertEquals(ThreadStreamValue.Synchronized, emitted.last())
    val value = emitted.first()
    val next = window.reduced(value)
    assertEquals(Seq(91), next.cursor)
    if (rendersARow(case)) {
      val item = assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(value).event).item
      assertEquals("next", assertIs<TurnItem.Unknown>(item).type)
      val belowLoadedWindow = item.header.ordinal == 0L
      if (!belowLoadedWindow) assertIs<TurnItem.Unknown>(next.items["i91"])
    } else {
      assertEquals(ThreadStreamValue.UnknownEvent(Seq(91), case.upstream.first().string("eventType")!!), value)
      assertSameThread(window.copy(cursor = Seq(91)), next)
      assertSame(window.items, next.items)
      assertSame(window.timeline, next.timeline)
    }
  }

  @Test
  fun theKnownValueAfterAFutureOneApplies() {
    val following = Golden.values("events/A-run.created").single().replacing("sequence", value = 92L).replacing("event", "payload", "id", value = "r92")
    assertEachCase { case ->
      if (case.upstream.first().string("kind") == "fault") return@assertEachCase
      val (emitted, fault) = decodeChunk(case.value.toString(), following.toString(), MARKER)
      assertNull(fault, fault?.message)
      assertEquals(3, emitted.size)
      val state = emitted.fold(window) { state, value -> state.reduced(value) }
      assertEquals(Seq(92), state.cursor)
      assertTrue(state.runs["r92"] != null)
    }
  }

  @Test
  fun compactSnapshotAndPageKeepUsableFutureRowsAndDropHeadlessOnes() {
    val snapshot = Golden.json("dialect/thread-ids")
    val projection = snapshot.getValue("projection") as JsonObject
    val rows = projection.getValue("visibleTurnItems") as JsonArray
    val futureRows = withFutureRows(rows)
    val futureItems = futureRows.take(2).map { (it as JsonObject).getValue("item") as JsonObject }
    val listed = JsonArray((projection.getValue("turnItems") as JsonArray).map { listed -> futureItems.firstOrNull { it["id"] == (listed as JsonObject)["id"] } ?: listed })
    val canonical = decodeSnapshot(snapshot.toString())
    val future = decodeSnapshot(snapshot.replacing("projection", "visibleTurnItems", value = futureRows).replacing("projection", "turnItems", value = listed).toString())
    assertFutureRows(canonical.timeline.refs().map { it.item.value }, future.timeline.refs(), future::item)

    val page = Golden.json("dialect/history-ids")
    val canonicalPage = decodePage(page.toString())
    val futurePage = decodePage(page.replacing("items", value = withFutureRows(page.getValue("items") as JsonArray)).toString())
    val held = futurePage.items + futurePage.inherited
    assertFutureRows(canonicalPage.rows.map { it.item.value }, futurePage.rows) { held[it.item.value] }
  }

  private fun withFutureRows(rows: JsonArray): JsonArray {
    fun item(index: Int) = (rows[index] as JsonObject).getValue("item") as JsonObject
    val usable = (rows[0] as JsonObject).replacing("item", value = item(0).replacing("type", value = "next").replacing("status", value = 5L).replacing("title", value = 7L))
    val headless = (rows[1] as JsonObject).replacing("item", value = item(1).replacing("type", value = "next").replacing("ordinal", value = null))
    return JsonArray(listOf(usable, headless) + rows.drop(2))
  }

  private fun assertFutureRows(canonical: List<String>, refs: List<ItemRef>, itemOf: (ItemRef) -> TurnItem?) {
    assertEquals(canonical.take(1) + canonical.drop(2), refs.map { it.item.value })
    assertIs<TurnItem.Unknown>(itemOf(refs[0]) ?: fail("usable future row lost its item"))
    for (ref in refs.drop(1)) if (itemOf(ref) !is TurnItem || itemOf(ref) is TurnItem.Unknown) fail("known row ${ref.item.value} decoded as ${itemOf(ref)}")
  }

  private companion object {
    const val MATRIX = "future/item-matrix"
    const val EDGES = "future/edges"
    const val MARKER = """{"kind":"synchronized"}"""
  }
}
