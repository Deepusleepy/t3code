package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.testing.HeavyThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineTokenTest {
  private val thread = ThreadId(HeavyThread.THREAD)

  private class Streaming(val rig: EngineRig, val host: HostThread, val lease: ThreadLease, val models: List<ThreadModel>, var sequence: Long, var text: String) {
    fun token(chunk: String, done: Boolean = false) {
      host.happen(delta(++sequence, text.length, chunk, done))
      text += chunk
    }

    fun row(model: ThreadModel = lease.model.value): AssistantMessageRow = model.rows.filterIsInstance<AssistantMessageRow>().single { it.messageId.value == "m2" }

    fun drawn() {
      lease.presented(lease.model.value)
      rig.pass(100)
    }
  }

  private suspend fun TestScope.streaming(rows: Int = 20): Streaming {
    val rig = EngineRig(this)
    val (snapshot, events) = longThread(rows, thread)
    val host = HostThread(thread, snapshot).also { it.happened += events }
    rig.threads[thread.value] = host
    rig.start()
    val lease = rig.engine.lease(thread)
    val models = ArrayList<ThreadModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { lease.model.collect { models += it } }
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    val state = lease.view.value.live()
    val shown = lease.model.value.rows
    val at = shown.indexOfFirst { it.key == "assistant:m2" }
    lease.viewport(shown[maxOf(0, at - 1)].key, shown[minOf(shown.size - 1, at + 1)].key)
    rig.pass(100)
    return Streaming(rig, host, lease, models, state.cursor.value, state.messages["m2"]!!.text.toString()).also { it.drawn() }
  }

  @Test
  fun aBurstBehindABusyOwnerWithNoDrawPublishesNoPatchAndEndsWithOneDeriveHoldingAllTheText() = runTest {
    val s = streaming()
    s.token("one ")
    s.rig.pass(100)
    s.token("two ")
    s.rig.pass(100)
    val (derives, patches) = s.lease.presenterWork
    val published = s.models.size
    s.rig.owners.holding = true
    s.lease.viewport("not-a-row", "not-a-row")
    repeat(40) { s.token("w$it ") }
    s.rig.pass(100)
    s.rig.owners.release()
    s.rig.pass(100)
    assertEquals(published, s.models.size, "no frame was drawn, so the burst publishes nothing")
    assertEquals(derives to patches, s.lease.presenterWork, "text alone never derives")
    assertEquals(s.text, s.lease.view.value.live().messages["m2"]!!.text.toString())
    s.token("end", done = true)
    s.rig.pass(100)
    assertEquals(derives + 1, s.lease.presenterWork.first)
    assertEquals(s.text, s.row().text.toString())
    assertFalse(s.row().streaming)
    s.rig.assertQuiet()
  }

  @Test
  fun tokensOnTheSocketReaderWithNoDrawPublishOnlyTheirCreditAndTheDrawPublishesTheRest() = runTest {
    val s = streaming()
    val published = s.models.size
    repeat(6) {
      s.token("t$it ")
      s.rig.pass(100)
    }
    assertEquals(published + 2, s.models.size, "credit 2: later tokens wait for a drawn frame")
    s.drawn()
    assertEquals(published + 3, s.models.size, "the drawn frame publishes the waiting text once")
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  @Test
  fun aCompletingDeltaEndsTheRowsStreamingState() = runTest {
    val s = streaming()
    s.token("almost ")
    s.rig.pass(100)
    assertTrue(s.row().streaming)
    s.drawn()
    s.token("done.", done = true)
    s.rig.pass(100)
    val row = s.row()
    assertFalse(row.streaming)
    assertEquals(s.text, row.text.toString())
    assertNotNull(row.blocks)
    s.rig.assertQuiet()
  }

  @Test
  fun aLongOpenFenceIsPatchedOneRowPerTokenOffTheSocketReader() = runTest {
    val s = streaming()
    s.token("\n\n```kotlin\n")
    s.rig.pass(100)
    s.drawn()
    while (s.text.length < 4_600) {
      s.token("val line = listOf(1, 2, 3).map { it * 2 }\n")
      s.rig.pass(100)
      s.drawn()
    }
    val derives = s.lease.presenterWork.first
    repeat(5) { index ->
      val before = s.lease.model.value
      s.rig.owners.holding = true
      s.token("val more$index = 1\n")
      s.rig.pass(100)
      assertTrue(before === s.lease.model.value, "token $index: a long open block is not patched on the socket reader")
      s.rig.owners.release()
      s.rig.pass(100)
      val after = s.lease.model.value
      assertEquals(1, changedRows(before.rows, after.rows), "token $index")
      assertEquals(s.text, s.row(after).text.toString())
      assertIs<MdCode>(assertNotNull(s.row(after).blocks).last())
      s.drawn()
    }
    assertEquals(derives, s.lease.presenterWork.first, "a long block stays a patch")
    s.rig.assertQuiet()
  }

  @Test
  fun aStreamingRowScrolledBackIntoViewIsParsedOffTheSocketReader() = runTest {
    val s = streaming(rows = 60)
    while (s.text.length < 4_600) {
      s.token("A sentence that keeps the reply going on one line. ")
      s.rig.pass(100)
      s.drawn()
    }
    val rows = s.lease.model.value.rows
    s.lease.viewport(rows[rows.size - 6].key, rows.last().key)
    s.rig.pass(100)
    s.token("Out of view. ")
    s.rig.pass(100)
    assertNull(s.row().blocks, "a row out of the window renders plain")
    s.drawn()
    s.rig.owners.holding = true
    s.lease.viewport(rows[0].key, rows[4].key)
    s.rig.pass(100)
    s.rig.owners.release()
    s.rig.pass(100)
    val back = s.row()
    assertEquals(s.text, back.text.toString())
    assertNotNull(back.blocks, "scrolled back, the row is parsed in the owner's turn")
    s.drawn()
    s.token("Next. ")
    s.rig.pass(100)
    assertNotNull(s.row().blocks)
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  @Test
  fun aMirroredDeltaPatchesItsRowOnce() = runTest {
    val s = streaming()
    val (derives, patches) = s.lease.presenterWork
    val published = s.models.size
    s.rig.owners.holding = true
    s.lease.viewport("not-a-row", "not-a-row")
    repeat(5) { s.token("m$it ") }
    s.rig.pass(100)
    s.rig.owners.release()
    s.rig.pass(100)
    assertEquals(derives to patches + 1, s.lease.presenterWork)
    assertEquals(published + 1, s.models.size)
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  @Test
  fun aReportWithNothingWaitingPublishesNothing() = runTest {
    val s = streaming()
    s.token("x ")
    s.rig.pass(100)
    s.drawn()
    val published = s.models.size
    val work = s.lease.presenterWork
    s.drawn()
    s.lease.presented(s.lease.model.value)
    s.rig.pass(100)
    assertEquals(published, s.models.size)
    assertEquals(work, s.lease.presenterWork)
    s.rig.assertQuiet()
  }

  @Test
  fun aViewportKeyThatIsNotARowKeepsTheWindow() = runTest {
    val s = streaming()
    s.token("**bold** words ")
    s.rig.pass(100)
    s.drawn()
    assertNotNull(s.row().blocks)
    s.lease.viewport("assistant:m2#3", "assistant:m2#9")
    s.rig.pass(100)
    s.token("more ")
    s.rig.pass(100)
    assertNotNull(s.row().blocks, "a key that is not a row never unpins the streaming row")
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  private fun changedRows(before: List<FeedRow>, after: List<FeedRow>): Int {
    assertEquals(before.size, after.size)
    return before.indices.count { before[it] !== after[it] }
  }

  private companion object {
    fun delta(sequence: Long, offset: Int, chunk: String, done: Boolean): JsonObject =
      JsonObject(
        mapOf(
          "kind" to JsonPrimitive("text-delta"),
          "sequence" to JsonPrimitive(sequence),
          "target" to JsonPrimitive("message"),
          "id" to JsonPrimitive("m2"),
          "mirrorItemId" to JsonPrimitive("i2"),
          "offset" to JsonPrimitive(offset),
          "chunk" to JsonPrimitive(chunk),
          "done" to JsonPrimitive(done),
          "occurredAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
        )
      )
  }
}
