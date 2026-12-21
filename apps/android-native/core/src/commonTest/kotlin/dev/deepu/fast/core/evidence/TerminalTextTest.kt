package dev.deepu.fast.core.evidence

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TerminalTextTest {
  @Test
  fun plainOutputIsReturnedAsIs() {
    val raw = "ok\n\tindented\n"
    assertSame(raw, TerminalText.readable(raw))
  }

  @Test
  fun colorsTitlesAndCursorCodesAreDropped() {
    assertEquals("FAIL a.ts\ndone", TerminalText.readable("\u001b[1;31mFAIL\u001b[0m a.ts\n\u001b]0;title\u0007done\u001b[?25h"))
  }

  @Test
  fun aProgressLineShowsOnlyItsLastState() {
    assertEquals("100%\nnext\n", TerminalText.readable(" 10%\r 50%\r100%\r\nnext\n"))
  }

  @Test
  fun backspaceAndEraseRewriteTheLine() {
    assertEquals("abX\nhi", TerminalText.readable("abc\bX\nhello\r\u001b[Khi"))
  }

  @Test
  fun chunksSplitInsideAnEscapeStillReadWhole() {
    val text = TerminalText(1_000)
    text.append("a\u001b[3")
    text.append("1mb\r")
    text.append("\nc")
    assertEquals("ab\nc", text.text())
  }

  @Test
  fun aBoundedViewKeepsTheNewestWholeLinesAndSaysItDroppedSome() {
    val text = TerminalText(20)
    text.append((1..10).joinToString("") { "line $it\n" })
    assertTrue(text.dropped)
    assertTrue(text.length <= 25)
    assertTrue(text.text().endsWith("line 10\n"))
    assertTrue(text.text().startsWith("line "))
    text.clear()
    assertFalse(text.dropped)
  }
}
