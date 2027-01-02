package dev.deepu.fast.core.present

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.markdown.MdBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MarkdownWindowTest {
  private fun row(key: String, text: TextChunks, blocks: List<MdBlock>? = null, streaming: Boolean = false): FeedRow =
    AssistantMessageRow(key, null, MessageId(key), text, blocks, streaming)

  private fun prose(word: String, length: Int): String =
    buildString(length + 16) {
      var line = 0
      while (this.length < length) {
        append(word)
        line += word.length + 1
        if (line > 70) {
          append("\n\n")
          line = 0
        } else {
          append(' ')
        }
      }
    }.substring(0, length).trimEnd().padEnd(length, 'z')

  private fun indexOf(rows: List<FeedRow>): Map<String, Int> = rows.withIndex().associate { it.value.key to it.index }

  private fun blocksOf(rows: List<FeedRow>, key: String): List<MdBlock>? = (rows.first { it.key == key } as AssistantMessageRow).blocks

  private fun assertShowsItsText(rows: List<FeedRow>, context: String) {
    for (row in rows) {
      row as AssistantMessageRow
      val blocks = row.blocks ?: continue
      assertEquals(MarkdownParser.parse(row.text.toString()), blocks, "$context: ${row.key} shows blocks of another text")
    }
  }

  private class Lane {
    val asked = ArrayList<LaneParse>()
    val take: (LaneParse) -> Unit = { asked += it }
  }

  @Test
  fun aRowWhoseParseCannotFitIsAskedOfTheLaneOnceAndStaysPlain() {
    val text = TextChunks.of("x\n\n".repeat(4096))
    assertTrue(StreamingParser.parse(text)!!.cost > WindowCaps.Foreground.bytes)
    val window = MarkdownWindow()
    var rows = ChunkedList.of(listOf(row("a", text)))
    val index = indexOf(rows)
    val lane = Lane()
    rows = window.apply(rows, index, lane.take)
    var answered = 0
    while (answered < lane.asked.size && answered < 3) {
      val ask = lane.asked[answered++]
      rows = window.parsed(ask.key, ask.source, StreamingParser.parse(ask.source), rows, index)
      if (!window.lanePending()) rows = window.apply(rows, index, lane.take)
    }
    assertEquals(1, lane.asked.size, "the lane was asked again for a parse it already proved too big")
    assertNull(blocksOf(rows, "a"))
    assertTrue(window.bytes <= WindowCaps.Foreground.bytes)
  }

  @Test
  fun anInlineParseThatDoesNotFitStaysPlain() {
    val text = TextChunks.of("x\n\n".repeat(1100))
    assertTrue(text.length <= MarkdownWindow.INLINE_ROW_CHARS)
    assertTrue(StreamingParser.parse(text)!!.cost > WindowCaps.Retained.bytes)
    val window = MarkdownWindow()
    window.caps = WindowCaps.Retained
    var rows = ChunkedList.of(listOf(row("a", text)))
    val index = indexOf(rows)
    rows = window.apply(rows, index) {}
    assertNull(blocksOf(rows, "a"))
    assertTrue(window.bytes <= WindowCaps.Retained.bytes, "the window holds ${window.bytes} B over a ${WindowCaps.Retained.bytes} B cap")
  }

  @Test
  fun aStreamingRowWhoseParseCannotFitStaysPlainAsItGrows() {
    var text = TextChunks.of("x\n\n".repeat(4096))
    val window = MarkdownWindow()
    assertNull(window.patched("a", text, wanted = true))
    assertTrue(window.bytes <= WindowCaps.Foreground.bytes)
    text = text.append("y")
    window.grew("a", 1)
    assertNull(window.patched("a", text, wanted = true))
    assertTrue(window.bytes <= WindowCaps.Foreground.bytes)
  }

  @Test
  fun anOldLaneParseNeverLandsOnAReplacementReply() {
    val a = TextChunks.of(prose("alpha", 9_000))
    val b = TextChunks.of(prose("beta", 8_999))
    val window = MarkdownWindow()
    val lane = Lane()
    var rows = ChunkedList.of(listOf(row("r", a)))
    val index = indexOf(rows)
    rows = window.apply(rows, index, lane.take)
    assertEquals(a, lane.asked.single().source)
    window.rebuilt()
    rows = window.apply(ChunkedList.of(listOf(row("r", b, streaming = true))), index, lane.take)
    assertShowsItsText(rows, "after the replacement")
    val grown = b.append("x")
    window.grew("r", 1)
    rows = rows.set(0, row("r", grown, window.patched("r", grown, window.isWanted("r")), streaming = true))
    assertShowsItsText(rows, "after one token")
    rows = window.parsed("r", a, StreamingParser.parse(a), rows, index)
    assertShowsItsText(rows, "after the old parse came back")
  }

  @Test
  fun aShortRowThatClosesALongFenceIsNotPatchedOnTheSocketReader() {
    val fence = "```\n" + "val x = 1\n".repeat(120)
    val window = MarkdownWindow()
    assertNotNull(window.patched("r", TextChunks.of(fence), wanted = true))
    window.grew("r", 3)
    val closed = TextChunks.of(fence).append("```")
    assertTrue(closed.length <= INLINE_OPEN)
    assertFalse(window.patchesInline("r", closed, INLINE_OPEN, LONG_FENCE), "a 1.2 KB fence closes on the socket reader")
    assertFalse(MarkdownWindow().patchesInline("r", closed, INLINE_OPEN, LONG_FENCE), "a row with a closed 1.2 KB fence is parsed whole on the socket reader")
  }

  @Test
  fun aClosingFenceSplitAcrossTokensIsNotPatchedOnTheSocketReader() {
    val start = prose("intro", 3_000) + "\n\n```\n" + "val x = 1\n".repeat(120)
    var text = TextChunks.of(start)
    assertTrue(text.length > INLINE_OPEN)
    val window = MarkdownWindow()
    assertNotNull(window.patched("r", text, wanted = true))
    text = text.append("`")
    window.grew("r", 1)
    assertTrue(window.patchesInline("r", text, INLINE_OPEN, LONG_FENCE))
    window.patched("r", text, wanted = true)
    text = text.append("``")
    window.grew("r", 2)
    assertFalse(window.patchesInline("r", text, INLINE_OPEN, LONG_FENCE), "the split closing fence highlights on the socket reader")
  }

  private class Scrolled(val window: MarkdownWindow, var rows: ChunkedList<FeedRow>, val index: Map<String, Int>, val lane: Lane, var text: TextChunks)

  private fun scrolledBack(): Scrolled {
    val head = (0 until 40).map { row("r$it", TextChunks.of("short $it")) }
    var text = TextChunks.of(prose("stream", 9_000))
    val window = MarkdownWindow()
    val lane = Lane()
    var rows = ChunkedList.of(head + row("s", text, streaming = true))
    val index = indexOf(rows)
    rows = window.apply(rows, index, lane.take)
    val first = lane.asked.single()
    rows = window.parsed(first.key, first.source, StreamingParser.parse(first.source), rows, index)
    text = text.append(" first")
    window.grew("s", 6)
    rows = rows.set(40, row("s", text, window.patched("s", text, window.isWanted("s")), streaming = true))
    assertNotNull(blocksOf(rows, "s"))
    window.viewport("r0", "r5", index)
    rows = window.apply(rows, index, lane.take)
    assertNull(blocksOf(rows, "s"))
    text = text.append(" more words")
    window.grew("s", 11)
    rows = rows.set(40, row("s", text, window.patched("s", text, window.isWanted("s")), streaming = true))
    window.viewport("r30", "s", index)
    rows = window.apply(rows, index, lane.take)
    assertSame(text, lane.asked.last().source)
    assertEquals(2, lane.asked.size)
    return Scrolled(window, rows, index, lane, text)
  }

  @Test
  fun aLongStreamingRowScrolledBackResumesFromItsLaneParse() {
    val scrolled = scrolledBack()
    val window = scrolled.window
    val ask = scrolled.lane.asked.last()
    var text = scrolled.text.append(" and a token")
    window.grew("s", 12)
    scrolled.rows = scrolled.rows.set(40, row("s", text, window.patched("s", text, window.isWanted("s")), streaming = true))
    assertShowsItsText(scrolled.rows, "while the lane parses")
    val doc = StreamingParser.parse(ask.source)!!
    scrolled.rows = window.parsed("s", ask.source, doc, scrolled.rows, scrolled.index)
    val shown = assertNotNull(blocksOf(scrolled.rows, "s"))
    assertShowsItsText(scrolled.rows, "after the lane parse")
    assertSame(doc.blocks[0], shown[0], "the lane parse was thrown away for a parse on the owner's turn")
    text = text.append(" next")
    window.grew("s", 5)
    val next = assertNotNull(window.patched("s", text, true))
    assertSame(doc.blocks[0], next[0])
  }

  @Test
  fun aLongStreamingRowScrolledBackWithNoCreditResumesFromItsLaneParse() {
    val scrolled = scrolledBack()
    val window = scrolled.window
    val ask = scrolled.lane.asked.last()
    val text = scrolled.text.append(" and a token").append(" and another")
    window.grew("s", 12)
    window.grew("s", 12)
    val doc = StreamingParser.parse(ask.source)!!
    scrolled.rows = window.parsed("s", ask.source, doc, scrolled.rows, scrolled.index)
    assertSame(doc.blocks[0], blocksOf(scrolled.rows, "s")?.first())
    val next = assertNotNull(window.patched("s", text, true))
    assertSame(doc.blocks[0], next[0], "the next patch parsed the whole row again instead of resuming from the lane parse")
    assertEquals(MarkdownParser.parse(text.toString()), next)
  }

  @Test
  fun aStreamingPatchThatCrossesAggregateCapRefitsOtherParsedRows() {
    val body = TextChunks.of("p\n\n".repeat(450))
    val staticRows = (0 until 8).map { row("r$it", body) }
    var streamText = TextChunks.of("s\n\n".repeat(40))
    var rows = ChunkedList.of(staticRows + row("s", streamText, streaming = true))
    val index = indexOf(rows)
    val window = MarkdownWindow()
    rows = window.apply(rows, index) {}
    assertEquals(9, window.parsedRows)
    assertTrue(window.bytes <= WindowCaps.Foreground.bytes)
    repeat(30) { step ->
      val chunk = "w$step\n\n".repeat(25)
      streamText = streamText.append(chunk)
      window.grew("s", chunk.length)
      val blocks = window.patched("s", streamText, window.isWanted("s"))
      rows = rows.set(8, row("s", streamText, blocks, streaming = true))
      if (window.exceedsCap()) rows = window.refit(rows, index)
      assertTrue(window.bytes <= WindowCaps.Foreground.bytes, "step $step: window bytes ${window.bytes} exceeded cap")
    }
    assertNotNull(blocksOf(rows, "s"), "pinned streaming row stays parsed")
    val olderParsed = (0 until 8).count { blocksOf(rows, "r$it") != null }
    assertTrue(olderParsed < 8, "older rows must be evicted when aggregate cap is crossed, still had $olderParsed")
  }

  @Test
  fun rebuiltPreservesStreamingLineageAndDoesNotFlashRawMarkdownPastInlineLimit() {
    var text = TextChunks.of(prose("stream", 9_000))
    val window = MarkdownWindow()
    val lane = Lane()
    var rows = ChunkedList.of(listOf(row("s", text, streaming = true)))
    val index = indexOf(rows)
    rows = window.apply(rows, index, lane.take)
    val ask = lane.asked.single()
    val doc = StreamingParser.parse(ask.source)!!
    rows = window.parsed("s", ask.source, doc, rows, index)
    val firstBlock = assertNotNull(blocksOf(rows, "s")).first()

    window.rebuilt()
    rows = window.apply(rows, index, lane.take)
    assertSame(firstBlock, assertNotNull(blocksOf(rows, "s")).first(), "rebuilt with identical text must keep streaming blocks and lineage")
    assertEquals(1, lane.asked.size, "rebuilt must not re-ask lane for unchanged streaming row")

    text = text.append(" more words")
    window.grew("s", 11)
    val patched = assertNotNull(window.patched("s", text, window.isWanted("s")))
    assertSame(firstBlock, patched.first(), "next patch after rebuilt must append incrementally without re-parsing")

    val extended = text.append("\n\nNext paragraph.")
    rows = ChunkedList.of(listOf(row("s", extended, streaming = true)))
    window.rebuilt()
    rows = window.apply(rows, index, lane.take)
    val afterExtend = assertNotNull(blocksOf(rows, "s"), "extended streaming row past INLINE_ROW_CHARS must not flash blocks=null")
    assertSame(firstBlock, afterExtend.first(), "extended streaming row in apply must append incrementally")
    assertShowsItsText(rows, "after extended rebuild")
    assertEquals(1, lane.asked.size)
  }

  private companion object {
    const val INLINE_OPEN = 4_096
    const val LONG_FENCE = 1_024
  }
}
