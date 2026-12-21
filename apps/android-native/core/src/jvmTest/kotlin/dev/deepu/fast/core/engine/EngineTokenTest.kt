package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.present.WorkKind
import dev.deepu.fast.core.present.derive.ActivityFactory
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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
    val at = shown.indexOfFirst { it.key == "m2" }
    lease.viewport(shown[maxOf(0, at - 1)].key, shown[minOf(shown.size - 1, at + 1)].key)
    rig.pass(100)
    return Streaming(rig, host, lease, models, state.cursor.value, state.messages["m2"]!!.text.toString()).also { it.drawn() }
  }

  @Test
  fun aBurstBehindABusyOwnerWithNoDrawPublishesNoPatchAndEndsWithOneDeriveHoldingAllTheText() = runTest {
    val s = streaming()
    s.token("one ")
    s.rig.pass(10)
    s.token("two ")
    s.rig.pass(10)
    val (derives, patches) = s.lease.presenterWork
    val published = s.models.size
    s.rig.owners.holding = true
    s.lease.viewport("not-a-row", "not-a-row")
    repeat(40) { s.token("w$it ") }
    s.rig.pass(20)
    s.rig.owners.release()
    s.rig.pass(20)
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
      s.rig.pass(10)
    }
    assertEquals(published + 2, s.models.size, "credit 2: later tokens wait for a drawn frame")
    s.drawn()
    assertEquals(published + 3, s.models.size, "the drawn frame publishes the waiting text once")
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  @Test
  fun streamingNeverFreezesIfPresentedReportsStopArriving() = runTest {
    val s = streaming()
    val published = s.models.size
    repeat(6) {
      s.token("t$it ")
      s.rig.pass(10)
    }
    assertEquals(published + 2, s.models.size, "within refill window, credit 2 holds back burst")
    s.rig.pass(s.rig.bounds.creditRefillMs + 50)
    assertEquals(published + 3, s.models.size, "fail-safe refill publishes waiting tokens even without a drawn report")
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
    s.lease.viewport("m2#3", "m2#9")
    s.rig.pass(100)
    s.token("more ")
    s.rig.pass(100)
    assertNotNull(s.row().blocks, "a key that is not a row never unpins the streaming row")
    assertEquals(s.text, s.row().text.toString())
    s.rig.assertQuiet()
  }

  @Test
  fun streamingReasoningDeltasTakeTheTextOnlyPatchPathUnderCreditAndNeverDeriveBeforeDone() = runTest {
    val rig = EngineRig(this)
    val (snapshot, reasoningId, sequenceStart) = reasoningThread(withTool = false, folded = false)
    val host = HostThread(thread, snapshot)
    rig.threads[thread.value] = host
    rig.start()
    val lease = rig.engine.lease(thread)
    val models = ArrayList<ThreadModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { lease.model.collect { models += it } }
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    lease.presented(lease.model.value)
    rig.pass(100)
    val derivesBefore = lease.presenterWork.first
    val publishedBefore = models.size
    var seq = sequenceStart
    var text = "**Inspecting**\n\n"
    repeat(6) { index ->
      val chunk = "step $index "
      host.happen(itemDelta(++seq, reasoningId, text.length, chunk, done = false))
      text += chunk
      rig.pass(10)
    }
    assertEquals(publishedBefore + 2, models.size, "credit 2: reasoning tokens past credit wait for a drawn frame")
    assertEquals(derivesBefore, lease.presenterWork.first, "reasoning text deltas must patch without structural derives")
    lease.presented(lease.model.value)
    rig.pass(100)
    assertEquals(publishedBefore + 3, models.size, "the drawn frame publishes the waiting reasoning text once")
    assertEquals(derivesBefore, lease.presenterWork.first)
    val row = lease.model.value.rows.filterIsInstance<ReasoningRow>().single { it.itemId.value == reasoningId }
    assertEquals(text, row.text.toString())
    assertEquals(FeedLabel.Said("Inspecting"), row.summary)
    assertEquals(text, row.preview)
    while (text.length < 700) {
      val chunk = "more reasoning words to cross the six hundred char preview cap. "
      host.happen(itemDelta(++seq, reasoningId, text.length, chunk, done = false))
      text += chunk
      rig.pass(100)
      lease.presented(lease.model.value)
      rig.pass(100)
    }
    val rowAt700 = lease.model.value.rows.filterIsInstance<ReasoningRow>().single { it.itemId.value == reasoningId }
    assertTrue(rowAt700.preview.length <= ReasoningRow.PREVIEW_CHARS)
    val chunk = "trailing words after preview cap."
    host.happen(itemDelta(++seq, reasoningId, text.length, chunk, done = false))
    text += chunk
    rig.pass(100)
    val rowAfter = lease.model.value.rows.filterIsInstance<ReasoningRow>().single { it.itemId.value == reasoningId }
    assertSame(rowAt700.preview, rowAfter.preview, "past 600 chars the reasoning patch reuses the same preview string")
    assertEquals(derivesBefore, lease.presenterWork.first, "still zero structural derives before done")
    host.happen(itemDelta(++seq, reasoningId, text.length, "", done = true))
    rig.pass(100)
    assertEquals(derivesBefore + 1, lease.presenterWork.first, "final reasoning delta derives once")
    val doneRow = lease.model.value.rows.filterIsInstance<ReasoningRow>().single { it.itemId.value == reasoningId }
    assertFalse(doneRow.streaming)
    assertEquals(text, doneRow.text.toString())
    rig.assertQuiet()
  }

  @Test
  fun streamingReasoningInsideAWorkGroupAndFoldedRunRespectsPatchCreditAndUpdatesGroupedText() = runTest {
    val rig = EngineRig(this)
    val (snapshot, reasoningId, sequenceStart) = reasoningThread(withTool = true, folded = false)
    val host = HostThread(thread, snapshot)
    rig.threads[thread.value] = host
    rig.start()
    val lease = rig.engine.lease(thread)
    val models = ArrayList<ThreadModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { lease.model.collect { models += it } }
    rig.pass(2_000)
    lease.presented(lease.model.value)
    rig.pass(100)
    val derivesBefore = lease.presenterWork.first
    val publishedBefore = models.size
    var seq = sequenceStart
    var text = "Checking "
    repeat(6) { index ->
      val chunk = "file$index "
      host.happen(itemDelta(++seq, reasoningId, text.length, chunk, done = false))
      text += chunk
      rig.pass(10)
    }
    assertEquals(publishedBefore + 2, models.size, "credit 2 applies to work-group reasoning entries")
    assertEquals(derivesBefore, lease.presenterWork.first, "work-group reasoning deltas must not derive")
    lease.presented(lease.model.value)
    rig.pass(100)
    val group = lease.model.value.rows.filterIsInstance<WorkGroupRow>().single { row -> row.entries.any { it.itemId.value == reasoningId } }
    val entry = group.entries.single { it.itemId.value == reasoningId }
    assertEquals(WorkKind.Reasoning, entry.kind)
    assertEquals(FeedLabel.Said(text.trim()), entry.label)
    assertEquals(text, entry.detail)
    assertEquals(derivesBefore, lease.presenterWork.first)

    val rigFolded = EngineRig(this)
    val (foldedSnap, foldedId, foldedSeq) = reasoningThread(withTool = false, folded = true)
    val foldedHost = HostThread(thread, foldedSnap)
    rigFolded.threads[thread.value] = foldedHost
    rigFolded.start()
    val foldedLease = rigFolded.engine.lease(thread)
    val foldedModels = ArrayList<ThreadModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { foldedLease.model.collect { foldedModels += it } }
    rigFolded.pass(2_000)
    foldedLease.presented(foldedLease.model.value)
    rigFolded.pass(100)
    assertTrue(foldedLease.model.value.rows.none { it is ReasoningRow && it.itemId.value == foldedId }, "folded reasoning row starts hidden inside its collapsed run fold")
    val foldedDerives = foldedLease.presenterWork.first
    val foldedPublished = foldedModels.size
    foldedHost.happen(itemDelta(foldedSeq + 1, foldedId, "**Inspecting**\n\n".length, "hidden ", done = false))
    rigFolded.pass(100)
    assertEquals(foldedDerives, foldedLease.presenterWork.first, "a folded reasoning delta must not derive")
    assertEquals(foldedPublished, foldedModels.size, "a folded reasoning delta publishes nothing")
    rig.assertQuiet()
    rigFolded.assertQuiet()
  }

  @Test
  fun activityFactoryDoesNotEagerlyJoinLongMultiChunkReasoningOrPlanText() {
    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    mx.isThreadAllocatedMemoryEnabled = true
    var chunks = TextChunks.of("**Plan**\n\n")
    val piece = "reasoning token word ".repeat(20)
    repeat(200) { chunks = chunks.append(piece) }
    assertTrue(chunks.length > 80_000 && chunks.chunks.isNotEmpty())
    val header = ItemHeader(ItemId("i-long"), null, null, null, null, 1, ItemStatus.Running, null, Timestamp(1), Timestamp(1), Timestamp.None, false, null)
    val reasoning = TurnItem.Reasoning(header, chunks, streaming = true, Detail.Full)
    val plan = TurnItem.ProposedPlan(header, "p1", chunks, streaming = true)
    ActivityFactory.create("k", ItemId("i-long"), reasoning)
    ActivityFactory.create("k", ItemId("i-long"), plan)
    val id = Thread.currentThread().id
    val beforeReasoning = mx.getThreadAllocatedBytes(id)
    val a1 = ActivityFactory.create("k", ItemId("i-long"), reasoning)
    val reasoningBytes = mx.getThreadAllocatedBytes(id) - beforeReasoning
    val beforePlan = mx.getThreadAllocatedBytes(id)
    val a2 = ActivityFactory.create("k", ItemId("i-long"), plan)
    val planBytes = mx.getThreadAllocatedBytes(id) - beforePlan
    assertTrue(reasoningBytes < 16_384, "ActivityFactory.create(Reasoning) eagerly joined ${chunks.length} chars ($reasoningBytes B allocated) for ${a1.summary}")
    assertTrue(planBytes < 16_384, "ActivityFactory.create(ProposedPlan) eagerly joined ${chunks.length} chars ($planBytes B allocated) for ${a2.summary}")
  }

  private fun reasoningThread(withTool: Boolean, folded: Boolean): Triple<JsonObject, String, Long> {
    val base = HeavyThread.conversation(3)
    val projection = base.getValue("projection") as JsonObject
    val runs = (projection.getValue("runs") as JsonArray).map { it as JsonObject }
    val targetRunId = (if (folded) runs[1]["id"] else runs.last()["id"]) as JsonPrimitive
    val items = ArrayList((projection.getValue("turnItems") as JsonArray).map { it as JsonObject }.let { if (folded) it else it.dropLast(1) })
    val visible = ArrayList((projection.getValue("visibleTurnItems") as JsonArray).map { it as JsonObject }.let { if (folded) it else it.dropLast(1) })
    val baseOrd = items.size
    if (withTool) {
      val cmd =
        Golden.values("events/B-command_execution").single()["event"]?.let { (it as JsonObject)["payload"] as JsonObject }!!
          .let {
            JsonObject(
              it +
                ("id" to JsonPrimitive("i-cmd-live")) +
                ("threadId" to JsonPrimitive(thread.value)) +
                ("runId" to targetRunId) +
                ("ordinal" to JsonPrimitive(baseOrd + 1)) +
                ("status" to JsonPrimitive("completed")) +
                ("input" to JsonPrimitive("ls -la"))
            )
          }
      items += cmd
      visible += JsonObject(visible.last() + ("position" to JsonPrimitive(visible.size)) + ("sourceItemId" to JsonPrimitive("i-cmd-live")) + ("item" to cmd))
    }
    val reasoningId = "i-reason-live"
    val initialText = if (withTool) "Checking " else "**Inspecting**\n\n"
    val reasoning =
      JsonObject(
        mapOf(
          "id" to JsonPrimitive(reasoningId),
          "threadId" to JsonPrimitive(thread.value),
          "runId" to targetRunId,
          "nodeId" to JsonNull,
          "providerThreadId" to JsonNull,
          "providerTurnId" to JsonNull,
          "nativeItemRef" to JsonNull,
          "parentItemId" to JsonNull,
          "ordinal" to JsonPrimitive(if (folded) 3 else items.size + 1),
          "status" to JsonPrimitive("running"),
          "title" to JsonNull,
          "startedAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
          "updatedAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
          "completedAt" to JsonNull,
          "type" to JsonPrimitive("reasoning"),
          "text" to JsonPrimitive(initialText),
          "streaming" to JsonPrimitive(true),
        )
      )
    if (folded) {
      val insertAt = visible.indexOfFirst { ((it["item"] as JsonObject)["runId"] as? JsonPrimitive)?.content == targetRunId.content } + 1
      items.add(insertAt, reasoning)
      visible.add(insertAt, JsonObject(visible[insertAt] + ("position" to JsonPrimitive(insertAt)) + ("sourceItemId" to JsonPrimitive(reasoningId)) + ("item" to reasoning)))
    } else {
      items += reasoning
      visible += JsonObject(visible.last() + ("position" to JsonPrimitive(visible.size)) + ("sourceItemId" to JsonPrimitive(reasoningId)) + ("item" to reasoning))
    }
    val grown = JsonObject(projection + ("turnItems" to JsonArray(items)) + ("visibleTurnItems" to JsonArray(visible)))
    val snapshot = JsonObject(base + ("projection" to grown) + ("latestLocalTurnOrdinal" to JsonPrimitive(items.size + 1)))
    val sequence = (snapshot["snapshotSequence"] as JsonPrimitive).content.toLong()
    return Triple(snapshot, reasoningId, sequence)
  }

  private fun changedRows(before: List<FeedRow>, after: List<FeedRow>): Int {
    assertEquals(before.size, after.size)
    return before.indices.count { before[it] !== after[it] }
  }

  private companion object {
    fun itemDelta(sequence: Long, itemId: String, offset: Int, chunk: String, done: Boolean): JsonObject =
      JsonObject(
        mapOf(
          "kind" to JsonPrimitive("text-delta"),
          "sequence" to JsonPrimitive(sequence),
          "target" to JsonPrimitive("turn-item"),
          "id" to JsonPrimitive(itemId),
          "offset" to JsonPrimitive(offset),
          "chunk" to JsonPrimitive(chunk),
          "done" to JsonPrimitive(done),
          "occurredAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
        )
      )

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
