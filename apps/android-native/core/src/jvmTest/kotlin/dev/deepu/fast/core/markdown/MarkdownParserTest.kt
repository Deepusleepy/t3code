package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.model.CodeToken
import dev.deepu.fast.core.model.InlineSpan
import dev.deepu.fast.core.model.InlineStyle
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable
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

    for (sample in listOf(multiline, mixed)) {
      var doc = MarkdownParser.parse(sample.substring(0, 1), null)
      for (end in 2..sample.length) {
        val prefix = sample.substring(0, end)
        doc = MarkdownParser.parse(prefix, doc)
        assertEquals(MarkdownParser.parse(prefix), doc.blocks, "prefix=$prefix")
      }
    }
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
  fun codeHighlighterHandlesConcurrentCallsSafely() {
    val sample = "fun run(x: Int): String = if (x > 0) \"ok\" else \"no\""
    val expected = CodeHighlighter.highlight("kotlin", sample)
    val languages = listOf("kotlin", "java", "ts", "python", "go", "rust", "sql", "bash", "json", "css")
    val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val threads =
      List(8) { threadIdx ->
        Thread {
          runCatching {
            repeat(50) { i ->
              val lang = languages[(threadIdx + i) % languages.size]
              val spans = CodeHighlighter.highlight(lang, sample)
              if (lang == "kotlin") assertEquals(expected, spans)
            }
          }.onFailure(errors::add)
        }
      }
    threads.forEach(Thread::start)
    threads.forEach(Thread::join)
    assertTrue(errors.isEmpty(), "Unexpected concurrent highlight errors: $errors")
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
  fun incrementalParseMatchesAFullParseAtEveryPrefix() {
    val text =
      "# Plan\n\nIntro with **bold\ncontinued** text.\n\n- a\n- b\n  more b\n\n```py\ndef f():\n    return 1\n```\n\n" +
        "| h | i |\n| - | - |\n| 1 | 2 |\n\n> quote\n> more\n\nSetext\n---\n\nIntro\n#tag line\n\n> quoted\n#lazy\n\n- item\n#joined\n\n" +
        "![img](https://x.dev/a.png)\n#after\n\n```\ncode\n```\n#heading\n\nTail paragraph"
    var document = MarkdownParser.parse(text.substring(0, 1), null)
    for (end in 2..text.length) {
      val prefix = text.substring(0, end)
      document = MarkdownParser.parse(prefix, document)
      assertEquals(MarkdownParser.parse(prefix), document.blocks, "prefix of length $end:\n$prefix")
    }
  }

  @Test
  fun anAmbiguousMarkerRejoinsThePreviousParagraphWhenItTurnsIntoText() {
    val heading = MarkdownParser.parse("Intro\n#", null)
    assertEquals(2, heading.blocks.size)
    val joined = MarkdownParser.parse("Intro\n#tag", heading)
    assertEquals(listOf(MdParagraph(MdInline("Intro\n#tag", emptyList()))), joined.blocks)
  }

  @Test
  fun settledBlocksKeepTheirInstancesWhileTheTailGrows() {
    val first = MarkdownParser.parse("# Title\n\nPara one\n\nPara", null)
    val second = MarkdownParser.parse("# Title\n\nPara one\n\nPara two", first)
    val third = MarkdownParser.parse("# Title\n\nPara one\n\nPara two\n- item", second)
    kotlin.test.assertSame(first.blocks[0], third.blocks[0])
    kotlin.test.assertSame(first.blocks[1], third.blocks[1])
    kotlin.test.assertNotSame(first.blocks[2], second.blocks[2])
  }
}
