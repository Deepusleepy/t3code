package dev.deepu.fast.core.files

import dev.deepu.fast.core.markdown.CodeHighlighter
import dev.deepu.fast.core.markdown.CodeSpan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SourceTest {
  private fun SourceText.all(): List<String> = (0 until lineCount).map { text.substring(start(it), end(it)) }

  private fun SourceRows.all(): List<String> = (0 until count).map { source.text.substring(start(it), end(it)) }

  @Test
  fun linesAreCountedAsAnEditorShowsThem() {
    assertEquals(listOf(""), SourceText("").all())
    assertEquals(listOf(""), SourceText("\n").all())
    assertEquals(listOf("a", "", "b"), SourceText("a\r\n\r\nb").all())
    assertEquals(listOf("a", ""), SourceText("a\n\n").all())
    assertEquals(listOf("no newline", "at the end"), SourceText("no newline\nat the end").all())
    val text = SourceText("one\ntwo\nthree\n")
    assertEquals(listOf(0, 0, 1, 2, 2), listOf(0, 3, 4, 8, 13).map(text::lineAt))
  }

  @Test
  fun wrappedRowsFitLoseNothingAndLeadBackToTheirLine() {
    val source = SourceText("const total = items.reduce((sum, item) => sum + item.price, 0);\n\n\tif (完了した項目の数) return \"😀😀😀😀😀😀😀😀\";\n" + "x".repeat(95) + "\nend")
    for (columns in 8..40) {
      val rows = SourceRows.wrapped(source, columns)
      assertEquals(source.all(), (0 until source.lineCount).map { line -> (0 until rows.count).filter { rows.line(it) == line }.joinToString("") { source.text.substring(rows.start(it), rows.end(it)) } })
      for (row in 0 until rows.count) {
        assertTrue(Cells.cellOf(source.text, rows.start(row), rows.end(row)) <= columns, "row $row at $columns")
        assertTrue(rows.end(row) == rows.start(row) || !source.text[rows.start(row)].isLowSurrogate())
      }
      for (line in 0 until source.lineCount) assertEquals(source.start(line), rows.start(rows.row(line)))
    }
    assertEquals(listOf("let answer = ", "compute();"), SourceRows.wrapped(SourceText("let answer = compute();"), 16).all())
  }

  @Test
  fun aTouchFindsTheCharacterDrawnUnderItWhateverStandsBeforeIt() {
    val row = "\tif 完了 😀x"
    for ((offset, char) in row.withIndex()) {
      if (char.isLowSurrogate()) continue
      val cell = Cells.cellOf(row, 0, offset)
      assertEquals(offset, Cells.offsetAt(row, 0, row.length, cell))
    }
    assertEquals(row.length, Cells.offsetAt(row, 0, row.length, 500))
    assertEquals(listOf(2, 2, 1, 1), listOf("✅", "⭐", "→", "☃").map { Cells.cellOf(it, 0, 1) })
  }

  @Test
  fun aWholeFilesColorsAreWhatTheHighlighterFindsAndTheFirstScreenDoesNotWaitForThem() = runTest {
    val text = buildString { repeat(3_000) { append("val line$it = call(\"text $it\", $it) // note\n") } }
    val seen = ArrayList<SourceColors>()
    SourceColors.scan("src/Main.kt", text) { seen += it }
    val whole = seen.last()
    assertEquals(text.length, whole.coveredTo)
    val spans = (0 until whole.count).map { CodeSpan(whole.start(it), whole.end(it), whole.token(it)) }
    val head = text.take(CodeHighlighter.MAX_HIGHLIGHT_CHARS)
    assertEquals(CodeHighlighter.highlight("kt", head).dropLast(1), spans.take(CodeHighlighter.highlight("kt", head).size - 1))
    assertTrue(seen.first().coveredTo < 10_000, "first colors after ${seen.first().coveredTo} characters")
    for (early in seen) for (index in listOf(0, early.count / 2, early.count - 1)) assertEquals(spans[index].start, early.start(index))
    val at = spans[spans.size / 2]
    assertEquals(spans.size / 2, whole.firstAfter(at.start))
  }

  @Test
  fun aQuoteNamesItsLinesAndSurvivesFencesInsideIt() {
    val source = SourceText("# Title\n```ts\nlet a\n```\nend\n")
    assertEquals("`docs/a.md:2-4`\n````\n```ts\nlet a\n```\n````", quoteOf("docs/a.md", source, 1, 3))
    assertEquals("`src/a.ts:1`\n```ts\nlet a\n```", quoteOf("src/a.ts", SourceText("let a"), 0, 0))
    assertNull(quoteOf("src/a.ts", SourceText("x".repeat(MAX_QUOTE_CHARS + 1)), 0, 0))
  }

  @Test
  fun findingIgnoresCaseAndStopsAtItsLimit() = runTest {
    val found = findIn("Feed feed FEEDfeed", "fEEd")
    assertEquals(listOf(0, 5, 10, 14), (0 until found.count).map(found::start))
    assertEquals(2, found.firstFrom(6))
    val many = findIn("a".repeat(Matches.LIMIT + 5), "a")
    assertEquals(Matches.LIMIT to true, many.count to many.more)
  }
}
