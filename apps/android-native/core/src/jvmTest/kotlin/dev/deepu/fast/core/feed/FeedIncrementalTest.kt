package dev.deepu.fast.core.feed

import dev.deepu.fast.core.model.AssistantMessageRow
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
}
