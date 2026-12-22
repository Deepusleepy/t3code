package dev.deepu.fast.core.evidence

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalTextTest {
  private fun screen(vararg chunks: String): TerminalText = TerminalText(64 * 1024).also { chunks.forEach(it::append) }

  private fun shows(expected: String, vararg chunks: String) = assertEquals(expected, screen(*chunks).text())

  @Test
  fun colorsTitlesAndPrivateModesAreDropped() = shows("FAIL a.ts\ndone", "\u001b[1;31mFAIL\u001b[0m a.ts\n\u001b]0;title\u0007done\u001b[?25h")

  @Test
  fun aRedrawnLineShowsOnlyItsLastState() {
    shows("[3/3] done\nnext", "[1/3]", "\r[2/3]", "\r[3/3] done\nnext")
    shows("abX\nhi", "abc\bX\nhello\r\u001b[Khi")
    shows("one\ntwo\nthree\n", "one\r", "\ntwo\r\nthree\r\n")
    shows("task: ✓ ready", "task: ready\r\u001b[6C\u001b[2@✓ ")
    shows("lint:   PASS", "lint:   FAIL\r\tPASS")
    shows("进度\n完x ", "进度\r\n完成", "\u001b[2Dx")
  }

  @Test
  fun aProgressDisplayOfThreeLinesShowsItsThreeRealLines() {
    val frames = (1..30).map { step -> (if (step == 1) "" else "\u001b[3A") + "\u001b[2Kapi: $step\n\u001b[2Kweb: $step\n\u001b[2Kall: $step\n" }
    shows("api: 30\nweb: 30\nall: 30\n", *frames.toTypedArray())
  }

  @Test
  fun aClearedStatusIsGone() {
    shows("built\n", "built\nworking 1\nworking 2\u001b[1A\r\u001b[J")
    shows("fresh\n", "old\nmore\u001b[31m\u001bcfresh\n")
    shows("log\n\ndone", "log\nspinner\u001b[2K\n", "done")
    shows("a\nc\n", "a\nb\nc\u001b[A\u001b[M\n")
    shows("x\na\nb", "a\nb\u001b[A\r\u001b[Lx\n")
  }

  @Test
  fun theCursorComesBackToWhereItWasSaved() {
    shows("OK!       | done", "22 errors | done\rOK\u001b[7", "X!")
    shows("first\nab!d\nXY", "first\nabcd\nXY\u001b[2d\u001b[3G!")
    shows("web: FAIL\napi: PASS", "web: FAIL\u001b[2;1H", "api: PASS")
  }

  @Test
  fun aStrayControlStringHidesNothingAfterItsLine() {
    shows("ok\nafter", "ok\u001b]", "x".repeat(200), "\nafter")
    shows("ok\nafter", "ok\u001bPbinary\nafter")
    shows("ab", "a\u001b]0;ttt\u0007b")
    shows("ab", "a\u001b(Bb")
  }

  @Test
  fun aFrameThatRebuildsTheHostsScreenContinuesWhereItWas() {
    val resumed = "a: 1%\nb: 1%\n\u001b[2A\u001b[1G\u001b[2K\u001b[33ma: 5\u001b[1A\u001b[6G\u001b[0;33m".substringBefore("\u001b[1A")
    shows("a: 50%\nb: 50%\n", "$resumed", "0%\u001b[0", "m\n\u001b[2Kb: 50%\n")
  }

  @Test
  fun aBoundedViewKeepsTheNewestWholeLinesAndSaysItDroppedSome() {
    val text = TerminalText(40)
    text.append((1..30).joinToString("") { "line $it\n" })
    assertTrue(text.dropped)
    assertTrue(text.text().length <= 50)
    assertTrue(text.text().startsWith("line "))
    assertTrue(text.text().endsWith("line 29\nline 30\n"))
    text.clear()
    assertFalse(text.dropped)
  }

  @Test
  fun theTailIsTheLastLinesAndTheCountOfAllOfThem() {
    val text = screen((1..100).joinToString("") { "line $it\n" })
    assertEquals(TerminalTail("line 99\nline 100", 100, shortened = false), text.tail(2, 20))
    text.append("\u001b[2J" + "x".repeat(30))
    assertEquals(TerminalTail("line 37\n" + "x".repeat(20) + "…", 38, shortened = true), text.tail(2, 20))
  }
}
