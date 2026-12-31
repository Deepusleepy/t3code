package dev.deepu.fast.core.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AnsiParserTest {
  private val esc = "\u001b"
  private val csi = "$esc["

  @Test
  fun fragmentedUtf8WideCharactersAndTitlesStayInTheirCells() {
    val text = "e\u0301界😃$esc]2;secret$esc\\X$esc]0;title\u0007Y${esc}Pignored$esc\\Z"
    for (bytes in listOf(true, false)) {
      val parser = AnsiParser(TerminalGrid(12, 2))
      if (bytes) for (b in text.encodeToByteArray()) parser.feed(byteArrayOf(b))
      else for (char in text) parser.feed(char.toString())
      val frame = parser.grid.snapshot()
      assertEquals("e\u0301界😃XYZ", frame[0].text().trimEnd())
      assertEquals(8, frame.cursorCol)
      assertEquals(0, frame[0].codePoint(2))
      assertEquals(0x1f603, frame[0].codePoint(3))
      parser.feed("\r${csi}2CX")
      assertEquals("e\u0301 X😃XYZ", parser.grid.snapshot()[0].text().trimEnd())
    }
  }

  @Test
  fun colorsAndAttributesSurviveEveryEscapeSplitAndResetIndependently() {
    val parser = AnsiParser()
    val input = "${csi}1;2;3;4;7;91;44mA${csi}22;23;24;27;38;5;210;48;2;1;2;3mB${csi}38;2;255;0;255;49mC${csi}mD"
    for (c in input) parser.feed(c.toString())
    val row = parser.grid.snapshot()[0]
    assertEquals(31, row.flags(0))
    assertEquals(TerminalStyle.INDEXED + 9, row.foreground(0))
    assertEquals(TerminalStyle.INDEXED + 4, row.background(0))
    assertEquals(0, row.flags(1))
    assertEquals(TerminalStyle.INDEXED + 210, row.foreground(1))
    assertEquals(0x010203, row.background(1))
    assertEquals(0xff00ff, row.foreground(2))
    assertEquals(TerminalStyle.DEFAULT, row.background(2))
    assertEquals(TerminalStyle.DEFAULT, row.foreground(3))
  }

  @Test
  fun overwriteEraseAndCursorControlsDoNotWrapAtTheRightMargin() {
    val parser = AnsiParser(TerminalGrid(10, 3))
    parser.feed("Loading...\rDone!${csi}K\r\nx\t5\b6${csi}A${csi}3DZ${csi}B${csi}2C!")
    val before = parser.grid.snapshot()
    assertSame(before[2], parser.grid.snapshot()[2])
    assertEquals("Done! Z   ", before[0].text())
    assertEquals("x       6!", before[1].text())
    parser.feed("${csi}1;5H${csi}1K${csi}2;4H${csi}J")
    val after = parser.grid.snapshot()
    assertEquals("      Z   ", after[0].text())
    assertEquals("x         ", after[1].text())
    assertEquals("Done! Z   ", before[0].text())
    parser.feed("${csi}2J${csi}H1234567890B")
    val wrapped = parser.grid.snapshot()
    assertEquals("1234567890", wrapped[0].text())
    assertEquals("B", wrapped[1].text().trimEnd())
  }

  @Test
  fun alternateScreenHasNoHistoryAndPreservesMainStateOnResize() {
    val parser = AnsiParser(TerminalGrid(6, 2))
    parser.feed("${csi}31mone\r\ntwo${csi}?1049h${csi}?25l1\r\n2\r\n3")
    val alt = parser.grid.snapshot()
    assertTrue(alt.alternate)
    assertFalse(alt.cursorVisible)
    assertEquals(0, alt.scrollback)
    assertEquals("2", alt[0].text().trimEnd())
    parser.grid.resize(8, 3)
    parser.feed("${csi}?1049l${csi}?25h!")
    val frame = parser.grid.snapshot()
    assertFalse(frame.alternate)
    assertTrue(frame.cursorVisible)
    assertEquals("one", frame[0].text().trimEnd())
    assertEquals("two!", frame[1].text().trimEnd())
    assertEquals(TerminalStyle.INDEXED + 1, frame[1].foreground(3))
  }

  @Test
  fun ringEvictsOnlyOldestRowsAndSnapshotsOutliveReuse() {
    val parser = AnsiParser(TerminalGrid(4, 2, 3))
    parser.feed("0000\r\n1111")
    val first = parser.grid.snapshot()
    for (i in 2..9) parser.feed("\r\n$i$i$i$i")
    val oldest = parser.grid.snapshot(Int.MAX_VALUE)
    assertEquals(3, oldest.scrollback)
    assertEquals("5555", oldest[0].text())
    assertEquals("6666", oldest[1].text())
    assertEquals("8888", parser.grid.snapshot()[0].text())
    assertEquals("0000", first[0].text())
    parser.feed("${csi}3J")
    assertEquals(0, parser.grid.snapshot().scrollback)
    assertEquals("9999", parser.grid.snapshot()[1].text())
  }

  @Test
  fun resizeAndHostileParametersStayBounded() {
    val parser = AnsiParser(TerminalGrid(5, 3))
    parser.feed("abc\r\ndef\r\nghi${csi}${"9".repeat(100)}C${csi}${"1;".repeat(100)}m")
    parser.grid.resize(-2, 0)
    val small = parser.grid.snapshot()
    assertEquals(TerminalSize(1, 1), small.size)
    assertEquals("g", small[0].text())
    assertEquals(0, small.cursorCol)
    assertEquals(0, small.cursorRow)
    parser.grid.resize(Int.MAX_VALUE, Int.MAX_VALUE)
    assertEquals(TerminalSize(1000, 500), parser.grid.size)
    parser.feed("界\r\n${csi}2J")
    assertEquals("g", small[0].text())
  }

  @Test
  fun resizingAfterTheLastGlyphPreservesTheNextInsertionPoint() {
    val parser = AnsiParser(TerminalGrid(4, 2))
    parser.feed("ABCD")
    parser.grid.resize(4, 3)
    parser.feed("E")
    assertEquals("ABCD", parser.grid.snapshot()[0].text())
    assertEquals("E   ", parser.grid.snapshot()[1].text())
    parser.feed("F界${csi}?1049h")
    parser.grid.resize(6, 3)
    parser.feed("${csi}?1049l!")
    assertEquals("EF界! ", parser.grid.snapshot()[1].text())
    parser.feed("Z")
    parser.grid.resize(4, 3)
    parser.feed("G")
    assertEquals("EF界", parser.grid.snapshot()[1].text())
    assertEquals("G   ", parser.grid.snapshot()[2].text())
  }

  @Test
  fun widthRoundTripKeepsTheLastGlyph() {
    val parser = AnsiParser(TerminalGrid(4, 2))
    parser.feed("ABCD")
    parser.grid.resize(6, 2)
    parser.grid.resize(4, 2)
    parser.feed("E")
    val screen = parser.grid.snapshot()
    assertEquals("ABCD", screen[0].text())
    assertEquals("E   ", screen[1].text())
  }

  @Test
  fun widthRoundTripKeepsTheWideGlyphOnTheSavedPrimary() {
    val parser = AnsiParser(TerminalGrid(4, 2))
    parser.feed("AB界${csi}?1049h")
    parser.grid.resize(6, 2)
    parser.grid.resize(4, 2)
    parser.feed("${csi}?1049lE")
    val screen = parser.grid.snapshot()
    assertEquals("AB界", screen[0].text())
    assertEquals("E   ", screen[1].text())
  }

  @Test
  fun narrowHistoryReadsDoNotClipTheRetainedLine() {
    val parser = AnsiParser(TerminalGrid(4, 1))
    parser.feed("ABCD\r\nEFGH\r\n")
    parser.grid.resize(2, 1)
    assertEquals("AB", parser.grid.snapshot(2)[0].text())
    parser.grid.resize(4, 1)
    assertEquals("ABCD", parser.grid.snapshot(2)[0].text())
    assertEquals("EFGH", parser.grid.snapshot(1)[0].text())
  }

  @Test
  fun blankRowsShareStorageAndErasureLeavesPublishedRowsAlone() {
    val parser = AnsiParser(TerminalGrid(4, 3, 0))
    val blank = parser.grid.snapshot()[0]
    assertSame(blank, parser.grid.snapshot()[1])
    parser.feed("a\u0301bc")
    val before = parser.grid.snapshot()[0]
    parser.feed("\rX")
    assertEquals("", parser.grid.snapshot()[0].combining(0))
    parser.feed("${csi}2K")
    assertSame(blank, parser.grid.snapshot()[0])
    parser.feed("Z")
    val saved = parser.grid.snapshot()[0]
    parser.feed("\n\n\n")
    assertSame(blank, parser.grid.snapshot()[2])
    assertEquals("a\u0301bc ", before.text())
    assertEquals(" Z  ", saved.text())
  }

  @Test
  fun omittedPrefixesRecognizeContinuationBytesAndNewEscapes() {
    val parser = AnsiParser()
    parser.skipContinuation(4)
    parser.feed("\u0100READY")
    parser.skipContinuation((0xd83d shl 3) or 4)
    parser.feed("\ude00!")
    parser.skipContinuation(3)
    parser.feed("\r\n31mX")
    parser.skipContinuation(6)
    parser.feed("z".repeat(70000) + esc)
    parser.feed("[32mY")
    val screen = parser.grid.snapshot()
    assertEquals("READY!", screen[0].text().trimEnd())
    assertEquals("XY", screen[1].text().trimEnd())
    assertEquals(TerminalStyle.DEFAULT, screen[1].foreground(0))
    assertEquals(TerminalStyle.INDEXED + 2, screen[1].foreground(1))
  }
}
