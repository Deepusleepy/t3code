package dev.deepu.fast.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarkdownParserTest {
  private fun inline(text: String) = InlineParser.parse(text)

  private fun styled(source: String, style: InlineStyle): List<String> {
    val parsed = inline(source)
    return parsed.spans.filter { it.style == style }.map { parsed.text.substring(it.start, it.end) }
  }

  @Test
  fun headingsParagraphsRulesAndQuotes() {
    val blocks = MarkdownParser.parse("# Title #\n\nFirst line\nsecond line\n\n---\n\n> quoted\nlazy\n\nSetext\n===")
    assertEquals(MdHeading(1, MdInline("Title", emptyList())), blocks[0])
    assertEquals("First line\nsecond line", assertIs<MdParagraph>(blocks[1]).text.text)
    assertEquals(MdRule, blocks[2])
    val quote = assertIs<MdQuote>(blocks[3])
    assertEquals("quoted\nlazy", assertIs<MdParagraph>(quote.blocks.single()).text.text)
    assertEquals(1, assertIs<MdHeading>(blocks[4]).level)
    assertEquals(5, blocks.size)
  }

  @Test
  fun nestedListsTasksAndOrderedStart() {
    val blocks = MarkdownParser.parse("- one\n  - nested\n- [x] done\n- [ ] todo\n\n3. three\n4. four")
    val bullets = assertIs<MdList>(blocks[0])
    assertEquals(false, bullets.ordered)
    assertEquals(3, bullets.items.size)
    val nested = assertIs<MdList>(bullets.items[0].blocks[1])
    assertEquals("nested", assertIs<MdParagraph>(nested.items.single().blocks.single()).text.text)
    assertEquals(true, bullets.items[1].checked)
    assertEquals(false, bullets.items[2].checked)
    assertNull(bullets.items[0].checked)
    val ordered = assertIs<MdList>(blocks[1])
    assertEquals(true, ordered.ordered)
    assertEquals(3, ordered.start)
    assertEquals(2, ordered.items.size)
  }

  @Test
  fun fencedCodeKeepsTextAndHighlights() {
    val code = assertIs<MdCode>(MarkdownParser.parse("```kotlin title\nval x = \"hi\" // note\nfun go(n: Int) = 42\n```").single())
    assertEquals("kotlin", code.language)
    assertEquals("val x = \"hi\" // note\nfun go(n: Int) = 42", code.code)
    fun tokens(token: CodeToken) = code.highlights.filter { it.token == token }.map { code.code.substring(it.start, it.end) }
    assertEquals(listOf("val", "fun"), tokens(CodeToken.Keyword))
    assertEquals(listOf("\"hi\""), tokens(CodeToken.String))
    assertEquals(listOf("// note"), tokens(CodeToken.Comment))
    assertEquals(listOf("42"), tokens(CodeToken.Number))
    assertEquals(listOf("go"), tokens(CodeToken.Function))
    assertEquals(listOf("Int"), tokens(CodeToken.Type))
  }

  @Test
  fun unclosedFenceRunsToTheEndAndUnknownLanguagesAreNotHighlighted() {
    val code = assertIs<MdCode>(MarkdownParser.parse("~~~mystery\nline one\nline two").single())
    assertEquals("line one\nline two", code.code)
    assertTrue(code.highlights.isEmpty())
    val indented = assertIs<MdCode>(MarkdownParser.parse("    indented code").single())
    assertNull(indented.language)
    assertEquals("indented code", indented.code)
  }

  @Test
  fun tablesWithAlignmentEscapesAndCodePipes() {
    val table = assertIs<MdTable>(MarkdownParser.parse("| Name | Value |\n| :--- | ---: |\n| `a|b` | 1 \\| 2 |\n| **c** |").single())
    assertEquals(listOf("Name", "Value"), table.header.map { it.text })
    assertEquals(listOf("a|b", "1 | 2"), table.rows[0].map { it.text })
    assertEquals(listOf("c", ""), table.rows[1].map { it.text })
    assertEquals(InlineStyle.Bold, table.rows[1][0].spans.single().style)
  }

  @Test
  fun standaloneImagesBecomeImageBlocks() {
    assertEquals(MdImage("https://x.dev/a.png", "diagram"), MarkdownParser.parse("![diagram](https://x.dev/a.png)").single())
  }

  @Test
  fun inlineEmphasisCodeAndStrike() {
    val parsed = inline("**bold** and *it* and `co*de*` and ~~gone~~ and ***both***")
    assertEquals("bold and it and co*de* and gone and both", parsed.text)
    assertEquals(listOf("bold", "both"), styled("**bold** and *it* and `co*de*` and ~~gone~~ and ***both***", InlineStyle.Bold))
    assertEquals(listOf("it", "both"), styled("**bold** and *it* and `co*de*` and ~~gone~~ and ***both***", InlineStyle.Italic))
    assertEquals(listOf("co*de*"), styled("**bold** and *it* and `co*de*` and ~~gone~~ and ***both***", InlineStyle.Code))
    assertEquals(listOf("gone"), styled("**bold** and *it* and `co*de*` and ~~gone~~ and ***both***", InlineStyle.Strike))
  }

  @Test
  fun intrawordUnderscoresAndLoneStarsStayLiteral() {
    assertEquals(MdInline("snake_case_name and 2 * 3 * 4", emptyList()), inline("snake_case_name and 2 * 3 * 4"))
    assertEquals(listOf("word"), styled("_word_ here", InlineStyle.Italic))
  }

  @Test
  fun linksAutolinksAndBareUrls() {
    val parsed = inline("See [docs](https://t3.codes/docs \"Docs\"), <https://a.dev>, and https://b.dev/path).")
    assertEquals("See docs, https://a.dev, and https://b.dev/path).", parsed.text)
    val links = parsed.spans.filter { it.style == InlineStyle.Link }
    assertEquals(listOf("https://t3.codes/docs", "https://a.dev", "https://b.dev/path"), links.map { it.url })
    assertEquals(listOf("docs", "https://a.dev", "https://b.dev/path"), links.map { parsed.text.substring(it.start, it.end) })
    assertEquals(listOf("www.x.dev"), styled("visit www.x.dev.", InlineStyle.Link))
    assertEquals("http://www.x.dev", inline("visit www.x.dev.").spans.single().url)
  }

  @Test
  fun escapesAndEntities() {
    assertEquals(MdInline("*not em* & <tag> ©", emptyList()), inline("\\*not em\\* &amp; &lt;tag&gt; &copy;"))
  }

  @Test
  fun escapesAndEntitiesKeepInterveningTextAcrossFlushesAndStreaming() {
    val multiline = "A &amp; B\nC &amp; D"
    val parsedMultiline = inline(multiline)
    assertEquals(MdInline("A & B\nC & D", emptyList()), parsedMultiline)

    val mixed = "Use \\* for **bold** and \\_ for emphasis."
    val parsedMixed = inline(mixed)
    assertEquals("Use * for bold and _ for emphasis.", parsedMixed.text)
    assertEquals(listOf(InlineSpan(10, 14, InlineStyle.Bold)), parsedMixed.spans)
  }

  @Test
  fun wideEscapedPipeTableParsesAllCells() {
    val cols = 200
    val header = "|a\\|b".repeat(cols) + "|"
    val delim = "|---".repeat(cols) + "|"
    val table = assertIs<MdTable>(MarkdownParser.parse("$header\n$delim").single())
    assertEquals(cols, table.header.size)
    assertTrue(table.header.all { it.text == "a|b" })
  }

  @Test
  fun spansNestInsideLinks() {
    val parsed = inline("[**bold link**](https://x.dev)")
    assertEquals("bold link", parsed.text)
    assertEquals(
      listOf(InlineSpan(0, 9, InlineStyle.Link, "https://x.dev"), InlineSpan(0, 9, InlineStyle.Bold)).toSet(),
      parsed.spans.toSet(),
    )
  }

  @Test
  fun aHashWithTextAfterItStaysInTheParagraph() {
    assertEquals(listOf(MdParagraph(MdInline("Intro\n#tag", emptyList()))), MarkdownParser.parse("Intro\n#tag"))
  }

  @Test
  fun balancedLabelsAndUnmatchedBracketsLeaveRealLinksIntact() {
    for (n in listOf(500, 2_000, 8_000)) {
      val brackets = "[".repeat(n)
      assertEquals(MdInline("[x] y " + brackets, listOf(InlineSpan(4, 5, InlineStyle.Link, "u"))), inline("[x] [y](u) " + brackets))
      assertEquals(MdInline(brackets + "y", listOf(InlineSpan(n, n + 1, InlineStyle.Link, "u"))), inline(brackets + "[y](u)"))
      val labels = "[x]".repeat(n / 3)
      assertEquals(MdInline(labels, emptyList()), inline(labels))
    }
  }
}
