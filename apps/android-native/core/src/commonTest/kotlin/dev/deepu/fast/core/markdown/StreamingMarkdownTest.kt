package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdTable
import dev.deepu.fast.core.testing.PresentFixtures
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StreamingMarkdownTest {
  @Test
  fun theRichReplyStreamedInTokensEqualsAFullParseAtEveryPrefix() {
    val random = Random(11)
    streamEverywhere(PresentFixtures.richReply) { 1 + random.nextInt(11) }
  }

  @Test
  fun theStreamingInlineParserReadsEveryPrefixAsTheFrozenOneDoes() {
    val cases =
      listOf(
        "plain words with **bold**, _italic_, ~~gone~~ and `code` then ***both*** and **unclosed",
        "a line that ends in two spaces  \nthen a hard break, a soft one\nand  \n  spaces around",
        "links [label](https://example.com/a_b) and ![image](x.png) and <https://auto.link> and www.example.com/path_x",
        "escapes \\*not em\\* and \\`not code\\` and **nested _inner_ text** and *a **b** c*",
        "snake_case_words and 2*3*4 and __dunder__ and *** and ``double `tick` code``",
      ) + PresentFixtures.richReply.split("\n\n")
    val random = Random(7)
    val alphabet = "ab  *_~`[]()!<>\\\n&:/w."
    val fuzz = List(3_000) { CharArray(1 + random.nextInt(24)) { alphabet[random.nextInt(alphabet.length)] }.concatToString() }
    for (case in cases + fuzz) for (end in 0..case.length) {
      val prefix = case.substring(0, end)
      assertEquals(InlineParser.parse(prefix), StreamingInline.parse(prefix), prefix)
    }
  }

  @Test
  fun codeListAndTableRepliesStreamedACharacterAtATimeEqualAFullParseAtEveryPrefix() {
    for (fixture in listOf(CODE, LIST, TABLE, MIXED, TAILS)) streamEverywhere(fixture) { 1 }
  }

  @Test
  fun repliesDenseWithBlockMarkersStreamedInRandomTokensEqualAFullParseAtEveryPrefix() {
    val random = Random(23)
    val alphabet = "ab9 1*-_#`~>+.)=|:![]()\n"
    repeat(600) {
      val reply = CharArray(20 + random.nextInt(180)) { alphabet[random.nextInt(alphabet.length)] }.concatToString()
      var text = TextChunks.Empty
      var md: StreamingMarkdown? = null
      var at = 0
      while (at < reply.length) {
        val end = minOf(reply.length, at + 1 + random.nextInt(6))
        text = text.append(reply.substring(at, end))
        at = end
        val previous = md
        md = assertNotNull(if (previous == null) StreamingParser.parse(text) else StreamingParser.append(previous, text))
        val parsed = assertNotNull(StreamingParser.parse(text))
        assertEquals(parsed.blocks, md.blocks, "streamed ${reply.substring(0, at)}")
        assertEquals(MarkdownCost.measure(text, md.blocks), md.cost, "cost of ${reply.substring(0, at)}")
      }
    }
  }

  @Test
  fun anAmbiguousMarkerRejoinsThePreviousParagraphWhenItTurnsIntoTextWhileStreaming() {
    val heading = StreamingParser.parse(TextChunks.of("Intro\n#"))!!
    assertEquals(2, heading.blocks.size)
    val joined = StreamingParser.append(heading, TextChunks.of("Intro\n#").append("tag"))!!
    assertEquals(listOf<MdBlock>(MdParagraph(MdInline("Intro\n#tag", emptyList()))), joined.blocks)
    val list = StreamingParser.append(StreamingParser.parse(TextChunks.of("Intro\n-"))!!, TextChunks.of("Intro\n-").append("--"))!!
    assertEquals(MarkdownParser.parse("Intro\n---"), list.blocks)
  }

  @Test
  fun settledBlocksKeepTheirInstancesWhileTheOpenBlockGrows() {
    var text = TextChunks.of("# Title\n\nPara one\n\nPara")
    val first = StreamingParser.parse(text)!!
    text = text.append(" two")
    val second = StreamingParser.append(first, text)!!
    text = text.append("\n- item")
    val third = StreamingParser.append(second, text)!!
    assertSame(first.blocks[0], third.blocks[0])
    assertSame(first.blocks[1], third.blocks[1])
    assertEquals(MarkdownParser.parse(text.toString()), third.blocks)
  }

  @Test
  fun anOpenFenceIsOneUnhighlightedCodeBlockUntilItClosesAndThenItIsHighlighted() {
    var text = TextChunks.of("Before\n\n```kotlin\nval x = 1\n")
    var md = StreamingParser.parse(text)!!
    repeat(40) {
      text = text.append("fun f$it() = \"$it\"\n")
      md = StreamingParser.append(md, text)!!
      val open = assertIs<MdCode>(md.blocks.last())
      assertEquals("kotlin", open.language)
      assertTrue(open.highlights.isEmpty())
    }
    text = text.append("``")
    md = StreamingParser.append(md, text)!!
    assertTrue(assertIs<MdCode>(md.blocks.last()).code.endsWith("``"))
    text = text.append("`\n\nAfter")
    md = StreamingParser.append(md, text)!!
    assertEquals(MarkdownParser.parse(text.toString()), md.blocks)
    assertTrue(assertIs<MdCode>(md.blocks[1]).highlights.isNotEmpty())
  }

  @Test
  fun textOverTheSizeOrLineGuardStaysPlain() {
    assertNull(StreamingParser.parse(TextChunks.of("word ".repeat(13_108))))
    assertNull(StreamingParser.parse(TextChunks.of("short\n" + "x".repeat(8_193) + "\nshort")))
    assertNotNull(StreamingParser.parse(TextChunks.of("x".repeat(8_192))))

    var text = TextChunks.of("para\n\n")
    var md: StreamingMarkdown? = StreamingParser.parse(text)
    repeat(9) {
      text = text.append("y".repeat(1_000))
      md = md?.let { StreamingParser.append(it, text) }
    }
    assertNull(md)

    var long = TextChunks.of("line\n")
    var grown: StreamingMarkdown? = StreamingParser.parse(long)
    while (long.length < 65_536) {
      long = long.append("z".repeat(80) + "\n")
      grown = grown?.let { StreamingParser.append(it, long) }
    }
    assertNull(grown)
  }

  @Test
  fun nestingDeeperThanSixteenContainersIsTextInsideTheSixteenth() {
    val md = assertNotNull(StreamingParser.parse(TextChunks.of("> ".repeat(40) + "deep")))
    var blocks: List<MdBlock> = md.blocks
    var depth = 0
    while (blocks.single() is MdQuote) {
      blocks = (blocks.single() as MdQuote).blocks
      depth++
    }
    assertEquals(16, depth)
    val text = assertIs<MdParagraph>(blocks.single()).text.text
    assertTrue(text.endsWith("deep") && text.count { it == '>' } == 24, text)

    val list = assertNotNull(StreamingParser.parse(TextChunks.of((0 until 30).joinToString("\n") { "  ".repeat(it) + "- item $it" })))
    assertEquals(16, containerDepth(list.blocks))
  }

  private fun containerDepth(blocks: List<MdBlock>): Int =
    blocks.maxOfOrNull { block ->
      when (block) {
        is MdQuote -> 1 + containerDepth(block.blocks)
        is MdList -> 1 + (block.items.maxOfOrNull { containerDepth(it.blocks) } ?: 0)
        else -> 0
      }
    } ?: 0

  @Test
  fun aTableOverSixtyFourColumnsIsAParagraph() {
    fun table(columns: Int) = (1..columns).joinToString("|", "|", "|") { "h$it" } + "\n" + "|---".repeat(columns) + "|\n" + (1..columns).joinToString("|", "|", "|") { "c$it" }
    assertIs<MdTable>(StreamingParser.parse(TextChunks.of(table(64)))!!.blocks.single())
    assertIs<MdParagraph>(StreamingParser.parse(TextChunks.of(table(65)))!!.blocks.single())
  }

  @Test
  fun aClosedFenceOverTheHighlightLimitIsNotHighlighted() {
    val body = (0 until 700).joinToString("\n") { "val value$it = compute($it) + \"padding text $it\"" }
    assertTrue(body.length > 32_768)
    val big = assertIs<MdCode>(StreamingParser.parse(TextChunks.of("```kotlin\n$body\n```"))!!.blocks.single())
    assertEquals(body, big.code)
    assertTrue(big.highlights.isEmpty())
    val small = assertIs<MdCode>(StreamingParser.parse(TextChunks.of("```kotlin\nval x = 1\n```"))!!.blocks.single())
    assertTrue(small.highlights.isNotEmpty())
  }

  @Test
  fun aParseOfWhitespaceHasNoBlocksAndGrowsIntoTheFirstBlock() {
    var text = TextChunks.of("\n\n  ")
    var md = StreamingParser.parse(text)!!
    assertTrue(md.blocks.isEmpty())
    text = text.append("# Hi")
    md = StreamingParser.append(md, text)!!
    assertIs<MdHeading>(md.blocks.single())
  }

  private fun streamEverywhere(fixture: String, step: (Int) -> Int) {
    var text = TextChunks.Empty
    var md: StreamingMarkdown? = null
    var at = 0
    while (at < fixture.length) {
      val end = minOf(fixture.length, at + step(at))
      text = text.append(fixture.substring(at, end))
      at = end
      val previous = md
      md = if (previous == null) StreamingParser.parse(text) else StreamingParser.append(previous, text)
      val streamed = assertNotNull(md).blocks
      val prefix = fixture.substring(0, at)
      assertEquals(assertNotNull(StreamingParser.parse(text)).blocks, streamed, "guarded parse at $at")
      assertEquals(MarkdownCost.measure(text, streamed), md.cost, "cost at $at")
      assertEquals(withoutOpenHighlights(MarkdownParser.parse(prefix)), withoutOpenHighlights(streamed), "legacy parse at $at")
      val last = streamed.lastOrNull()
      if (last is MdCode && last.highlights.isNotEmpty()) assertEquals(MarkdownParser.parse(prefix).last(), last)
    }
    assertEquals(MarkdownParser.parse(fixture), md!!.blocks)
  }

  private fun withoutOpenHighlights(blocks: List<MdBlock>): List<MdBlock> {
    val last = blocks.lastOrNull() as? MdCode ?: return blocks.toList()
    return blocks.dropLast(1) + last.copy(highlights = emptyList())
  }

  private companion object {
    val CODE =
      "Here is the change:\n\n```kotlin\nclass Worker(private val count: Int) {\n  fun process(items: List<String>): Int {\n" +
        "    var total = 0\n    for (item in items) total += item.length\n    return total\n  }\n}\n```\n\nAnd a shell step:\n\n" +
        "~~~sh\n./gradlew :core:jvmTest\n``\n~~~\n\nIndented:\n\n    code line one\n    code line two\n\nDone."
    val LIST =
      "Steps:\n\n1. First thing\n2. Second thing\n   - nested a\n   - nested b\n     continued text\n3. Third\n\n" +
        "- [ ] todo item\n- [x] done item\n\n* star one\n* star two\n\n> quoted line\n> - quoted list\n\nAfter the lists."
    val TABLE =
      "| Name | Size | Note |\n| --- | ---: | :--- |\n| alpha | 1 | `code` here |\n| beta | 22 | **bold** |\n| gamma | 333 | a \\| pipe |\n\n" +
        "Text after the table.\n\na | b\n--|--\n1 | 2\n"
    val TAILS =
      "| a | b |\n|---|---|\n| 1 | 2 |\nafter text | more\nplain after\n\n- item one\nlazy text | x\nmore lazy\n\n> quote\nlazy quote | y\n\nh | i\nnext | j\n---|---\nz"
    val MIXED =
      "Intro\n#tag continues\nIntro two\n---\n\n## Heading\nPara under\n===\n\n***\n\n![img](https://example.invalid/a.png)\n\n" +
        "Line with trailing\r\nwindows ending\n\n\tTabbed code\n\nEnd *em* and **strong** and [link](https://example.invalid)."
  }
}
