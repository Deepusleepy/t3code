package dev.deepu.fast.core.present

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.TextCuts
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.markdown.MdTable
import dev.deepu.fast.core.testing.PresentFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplyPiecesTest {
  private fun reply(text: String, blocks: List<MdBlock>?, streaming: Boolean = false) = AssistantMessageRow("r", null, MessageId("r"), TextChunks.of(text), blocks, streaming)

  private fun parsed(text: String) = reply(text, MarkdownParser.parse(text))

  private fun AssistantMessageRow.drawn(): List<MdBlock> = assertNotNull(pieces).map { it.slice(blocks!!) }

  @Test
  fun anUnparsedReplyLosesNothingAndNoPieceIsLargerThanAFewScreens() {
    val text = "word ".repeat(2_000) + "x".repeat(9_000) + "\n\n" + "a line\n".repeat(5_000) + "\uD83D\uDE00".repeat(4_000)
    val row = reply(text, null)
    val shown = assertNotNull(row.pieces).map { row.text.slice(it.from, it.to) }
    assertEquals(text, shown.joinToString(""))
    assertTrue(shown.all { it.length <= TextCuts.MAX_CHARS && it.count { c -> c == '\n' } <= TextCuts.MAX_LINES })
    assertTrue(shown.none { it.last().isHighSurrogate() })
  }

  @Test
  fun aLongCodeBlockIsDrawnInRunsOfItsLinesWithTheirOwnHighlights() {
    val code = List(1_000) { "val name$it = \"text $it\"" }.joinToString("\n")
    val row = parsed("Before\n\n```kotlin\n$code\n```\n\nAfter")
    val whole = row.blocks!!.filterIsInstance<MdCode>().single()
    val runs = row.drawn().filterIsInstance<MdCode>()
    assertTrue(runs.size > 10)
    assertEquals(whole.code, runs.joinToString("\n") { it.code })
    fun words(block: MdCode) = block.highlights.map { it.token to block.code.substring(it.start, it.end) }
    assertEquals(words(whole), runs.flatMap(::words))
  }

  @Test
  fun longListsTablesAndParagraphsAreCutWithoutLosingItemsNumbersOrStyles() {
    val list = List(100) { "${it + 5}. item $it" }.joinToString("\n")
    val table = "| a | b |\n| - | - |\n" + List(100) { "| $it | x |" }.joinToString("\n")
    val paragraph = "plain words here **bold words** and more ".repeat(200).trim()
    val row = parsed("$list\n\n$table\n\n$paragraph")
    val lists = row.drawn().filterIsInstance<MdList>()
    assertEquals(100, lists.sumOf { it.items.size })
    assertEquals(lists.runningFold(5) { at, part -> at + part.items.size }.dropLast(1), lists.map { it.start })
    assertEquals(row.blocks!!.filterIsInstance<MdTable>().single().rows, row.drawn().filterIsInstance<MdTable>().flatMap { it.rows })
    val whole = row.blocks!!.filterIsInstance<MdParagraph>().single().text
    val parts = row.drawn().filterIsInstance<MdParagraph>().map { it.text }
    assertTrue(parts.size > 1)
    assertEquals(whole.text, parts.joinToString("") { it.text })
    assertEquals(whole.spans.sumOf { it.end - it.start }, parts.sumOf { part -> part.spans.sumOf { it.end - it.start } })
  }

  @Test
  fun aLongParagraphIsCutBetweenSentences() {
    val text = (1..200).joinToString(" ") { "Sentence $it says a little about version 1.$it of the thing." }
    val parts = parsed(text).drawn().map { (it as MdParagraph).text.text }
    assertTrue(parts.size > 2)
    assertTrue(parts.all { it.startsWith("Sentence ") && it.trimEnd().endsWith("thing.") })
  }

  @Test
  fun aCodeLineIsNeverSplitAndOneTooLongToDrawSaysHowMuchIsHidden() {
    val long = "x y ".repeat(5_000)
    val row = parsed("```\nshort\n$long\nlast\n```")
    val pieces = row.pieces!!
    assertEquals(listOf("short", long.take(ReplyPieces.CODE_CHARS), "last"), row.drawn().map { (it as MdCode).code })
    assertEquals(listOf(0, long.length + 1 - ReplyPieces.CODE_CHARS, 0), pieces.map { it.hidden })
    assertEquals(1, pieces.map { it.widest }.distinct().size)
    assertEquals(5_000, parsed("```\n${"z".repeat(9_000)}\n```").pieces!!.single().hidden)
  }

  @Test
  fun aCutTableKnowsTheWidestCellOfEachColumnAcrossItsPieces() {
    val rows = List(80) { "| ${if (it == 70) "the widest name of all" else "n$it"} | $it |" }
    val pieces = parsed("| name | count |\n| - | - |\n" + rows.joinToString("\n") + "\n\n" + "word ".repeat(700)).pieces!!.filter { it.kind == PieceKind.Table }
    assertTrue(pieces.size > 1)
    assertTrue(pieces.all { it.widest == listOf("the widest name of all", "count") })
  }

  @Test
  fun shortRepliesAndStreamingOnesStayOneItem() {
    assertNull(parsed("Done.\n\n- a\n- b").pieces)
    assertNull(reply("x".repeat(50_000), null, streaming = true).pieces)
  }

  @Test
  fun aReaderMidwayStaysMidwayWhenTheReplyIsParsedUnderThem() {
    val text = PresentFixtures.richReply
    val before = reply(text, null)
    val after = parsed(text)
    val pieces = before.pieces!!
    for (at in pieces.indices) {
      val spot = ReplyPieces.sameSpot(before, at, after)
      assertEquals(pieces[at].from / text.length.toDouble(), spot / after.pieces!!.size.toDouble(), 0.12)
    }
  }
}
