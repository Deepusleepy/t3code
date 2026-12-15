package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.UserMessageRow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import dev.deepu.fast.core.model.MdParagraph
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FeedIncrementalTest {
  @Test
  fun rederivingTheSameInputReturnsTheSameRowInstances() {
    val deriver = DefaultFeedDeriver()
    val input = SyntheticThread(turns = 20, liveTail = false).input()
    val first = deriver.derive(input, null)
    val second = deriver.derive(input, first)
    assertEquals(first.rows.size, second.rows.size)
    first.rows.zip(second.rows).forEach { (a, b) -> assertSame(a, b, a.key) }
    assertSame(first.pending, second.pending)
  }

  @Test
  fun aTailDeltaChangesOnlyTheStreamingRowAndItsLastBlock() {
    val thread = SyntheticThread(turns = 30, liveTail = true)
    val deriver = DefaultFeedDeriver()
    val before = deriver.derive(thread.appendToTail("\nA streaming paragraph"), null)
    val after = deriver.derive(thread.appendToTail(" grows by more words"), before)

    assertEquals(before.rows.map { it.key }, after.rows.map { it.key })
    val changed = before.rows.indices.filter { before.rows[it] !== after.rows[it] }
    val tail = after.rows.indexOfLast { it is AssistantMessageRow }
    assertEquals(listOf(tail), changed)

    val old = assertIs<AssistantMessageRow>(before.rows[tail])
    val new = assertIs<AssistantMessageRow>(after.rows[tail])
    assertNotEquals(old.revision, new.revision)
    assertEquals(old.blocks.size, new.blocks.size)
    for (index in 0 until old.blocks.size - 1) assertSame(old.blocks[index], new.blocks[index])
    assertNotSame(old.blocks.last(), new.blocks.last())
  }

  @Test
  fun aDeltaThatStartsANewBlockKeepsTheFinishedBlockInstance() {
    val thread = SyntheticThread(turns = 2, liveTail = true)
    val deriver = DefaultFeedDeriver()
    val before = deriver.derive(thread.input(), null)
    val after = deriver.derive(thread.appendToTail("\nNext paragraph"), before)
    val old = assertIs<AssistantMessageRow>(before.rows.last { it is AssistantMessageRow })
    val new = assertIs<AssistantMessageRow>(after.rows.last { it is AssistantMessageRow })
    assertEquals(old.blocks.size + 1, new.blocks.size)
    old.blocks.forEachIndexed { index, block -> assertSame(block, new.blocks[index]) }
    assertEquals("Next paragraph", assertIs<MdParagraph>(new.blocks.last()).text.text)
  }

  @Test
  fun revisionsAreStableAcrossDeriversAndPreviousRowsAreAdopted() {
    val input = SyntheticThread(turns = 5, liveTail = false).input()
    val first = DefaultFeedDeriver().derive(input, null)
    val fresh = DefaultFeedDeriver().derive(input, null)
    assertEquals(first.rows, fresh.rows)
    assertEquals(first.rows.map { it.revision }, fresh.rows.map { it.revision })

    val adopted = DefaultFeedDeriver().derive(input, first)
    first.rows.zip(adopted.rows).forEach { (a, b) -> assertSame(a, b, a.key) }
  }

  @Test
  fun foldedRowsPointAtTheirFoldRowKey() {
    val rows = DefaultFeedDeriver().derive(SyntheticThread(turns = 10, liveTail = false).input(), null).rows
    val foldKeys = rows.filterIsInstance<dev.deepu.fast.core.model.RunFoldRow>().map { it.key }.toSet()
    assertEquals(10, foldKeys.size)
    assertTrue(rows.all { it.foldKey == null || it.foldKey in foldKeys })
    assertEquals(10 * 3, rows.visibleRows().size, rows.visibleRows().describe())
  }

  private fun List<FeedRow>.content() = map { it.toString().replace(Regex("revision=-?\\d+"), "revision=_") }

  private fun FeedInput.plus(index: Int, vararg fields: Pair<String, Any>): FeedInput {
    val json =
      FeedFixtures.item(
        buildJsonObject {
          for ((key, value) in fields) put(key, if (value is Boolean) JsonPrimitive(value) else JsonPrimitive(value.toString()))
        },
        index,
      )
    val id = (json["id"] as JsonPrimitive).content
    val replaced = visible.indexOfFirst { it.sourceItemId.value == id }
    val item = VisibleItem(FeedFixtures.THREAD, ItemId(id), "visible", json)
    return copy(visible = if (replaced >= 0) visible.toMutableList().also { it[replaced] = item } else visible + item)
  }

  @Test
  fun incrementalOutputMatchesAFreshDeriveThroughALiveTurn() {
    val deriver = DefaultFeedDeriver()
    var input = FeedFixtures.load("live-turn.json")
    var output = deriver.derive(input, null)
    val steps =
      listOf<(FeedInput) -> FeedInput>(
        { it.plus(3, "id" to "i4", "runId" to "r1", "type" to "assistant_message", "messageId" to "m2", "text" to "", "streaming" to true, "status" to "running") },
        { it.plus(3, "id" to "i4", "runId" to "r1", "type" to "assistant_message", "messageId" to "m2", "text" to "Checks", "streaming" to true, "status" to "running") },
        { it.plus(3, "id" to "i4", "runId" to "r1", "type" to "assistant_message", "messageId" to "m2", "text" to "Checks pass\n#", "streaming" to true, "status" to "running") },
        { it.plus(3, "id" to "i4", "runId" to "r1", "type" to "assistant_message", "messageId" to "m2", "text" to "Checks pass\n#tag", "streaming" to true, "status" to "running") },
        { it.plus(3, "id" to "i4", "runId" to "r1", "type" to "assistant_message", "messageId" to "m2", "text" to "Checks pass\n#tag", "phase" to "final_answer") },
        {
          val run = it.runs.getValue(RunId("r1"))
          it.copy(runs = mapOf(run.id to run.copy(status = "completed", completedAtEpochMs = FeedFixtures.BASE_MS + 60_000)))
        },
      )
    for (step in steps) {
      input = step(input)
      output = deriver.derive(input, output)
      assertEquals(DefaultFeedDeriver().derive(input, null).rows.content(), output.rows.content())
    }
    val reply = assertIs<AssistantMessageRow>(output.rows.last { it is AssistantMessageRow })
    assertEquals(1, reply.blocks.size)
  }

  @Test
  fun rowsReloadedFromACacheAreAdoptedEvenWithForeignRevisions() {
    val input = SyntheticThread(turns = 5, liveTail = false).input()
    val original = DefaultFeedDeriver().derive(input, null)
    val cached = FeedOutput(original.rows.map { reloaded(it, it.revision + 7_919) }, original.pending)
    val adopted = DefaultFeedDeriver().derive(input, cached)
    cached.rows.zip(adopted.rows).forEach { (a, b) -> assertSame(a, b, a.key) }
  }

  private fun reloaded(row: FeedRow, revision: Long): FeedRow =
    when (row) {
      is AssistantMessageRow -> row.copy(revision = revision)
      is UserMessageRow -> row.copy(revision = revision)
      is dev.deepu.fast.core.model.RunFoldRow -> row.copy(revision = revision)
      is dev.deepu.fast.core.model.WorkGroupRow -> row.copy(revision = revision)
      is dev.deepu.fast.core.model.ReasoningRow -> row.copy(revision = revision)
      else -> row
    }

  @Test
  fun threadsWithTheSameIdInDifferentEnvironmentsKeepSeparateState() {
    val deriver = DefaultFeedDeriver()
    val first = SyntheticThread(turns = 3, liveTail = true)
    val second = SyntheticThread(turns = 6, liveTail = false)
    var a = deriver.derive(first.input(), null)
    var b = deriver.derive(second.input().copy(threadId = ThreadId("t1")), null)
    val nextA = deriver.derive(first.appendToTail(" more"), a)
    val nextB = deriver.derive(second.input(), b)
    assertEquals(a.rows.size, nextA.rows.size)
    assertEquals(a.rows.dropLast(1), nextA.rows.dropLast(1))
    a.rows.dropLast(1).zip(nextA.rows.dropLast(1)).forEach { (x, y) -> assertSame(x, y, x.key) }
    b.rows.zip(nextB.rows).forEach { (x, y) -> assertSame(x, y, x.key) }
    a = nextA
    b = nextB
    assertTrue(a.rows.size < b.rows.size)
  }

  @Test
  fun streamingFastPathMatchesFreshDeriveAcrossRandomTokenSequences() {
    val rng = kotlin.random.Random(42)
    val chunks =
      arrayOf(
        " word",
        " **bold**",
        " \\*esc\\*",
        " &amp; ent",
        "\n",
        "\n\nNew paragraph ",
        "\n- item",
        "\n```kt\nval x = 1\n```\n",
        " `code`",
      )
    val thread = SyntheticThread(turns = 12, liveTail = true)
    val deriver = DefaultFeedDeriver()
    var output = deriver.derive(thread.input(), null)
    repeat(60) { step ->
      val chunk = chunks[rng.nextInt(chunks.size)]
      val nextInput = thread.appendToTail(chunk)
      output = deriver.derive(nextInput, output)
      val fresh = DefaultFeedDeriver().derive(nextInput, null)
      assertEquals(fresh.rows, output.rows, "step=$step chunk=$chunk")
      assertEquals(fresh.pending, output.pending, "step=$step pending")
    }
  }
}
