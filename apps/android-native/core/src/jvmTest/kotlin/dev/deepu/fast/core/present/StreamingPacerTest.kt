package dev.deepu.fast.core.present

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamingPacerTest {
  @Test
  fun emaSmoothingSpreadsWordsAcross50ms400msAnd800msBursts() {
    for (gapSec in listOf(0.05, 0.4, 0.8)) {
      val pacer = StreamingPacer()
      var now = 1.0
      val chunk1 = "First chunk with several words to establish cadence "
      pacer.update(chunk1, streaming = true, smooth = true, nowSec = now)
      now += gapSec
      val chunk2 = chunk1 + "second chunk arrives after the gap with ten more smooth words "
      pacer.update(chunk2, streaming = true, smooth = true, nowSec = now)
      val atArrival = pacer.revealedLength(now)
      assertTrue(atArrival < chunk2.length, "gap=$gapSec should not snap immediately to full chunk2")
      assertTrue(pacer.isWaiting(now), "gap=$gapSec should still be pacing")

      val mid = pacer.revealedLength(now + gapSec * 0.5)
      assertTrue(mid > atArrival && mid < chunk2.length, "gap=$gapSec mid=$mid should be between $atArrival and ${chunk2.length}")

      val end = pacer.revealedLength(now + StreamingPacer.MAX_LAG_SEC + 0.01)
      assertEquals(chunk2.length, end, "gap=$gapSec must finish within MAX_LAG_SEC")
      assertFalse(pacer.isWaiting(now + StreamingPacer.MAX_LAG_SEC + 0.01), "gap=$gapSec must stop waiting once drained")
    }
  }

  @Test
  fun markdownSyntaxOpenersAndIncompleteTableRowsWaitForNextWordOrTailHold() {
    val cases = listOf(
      "Intro\n\n## ",
      "Intro\n\n- ",
      "Intro\n\n1. ",
      "Intro\n\n> ",
      "Intro\n\n```kotlin",
      "Intro\n\n| col1 | col2",
      "Intro **",
    )
    for (sample in cases) {
      val pacer = StreamingPacer()
      pacer.update(sample, streaming = true, smooth = true, nowSec = 0.0)
      val beforeHold = pacer.revealedSlice(0.2)
      assertTrue(beforeHold.length < sample.length, "syntax token should be held for '$sample', got '$beforeHold'")
      assertTrue(pacer.isWaiting(0.2), "should remain waiting while holding '$sample'")

      val afterHold = pacer.revealedSlice(StreamingPacer.TAIL_HOLD_SEC + StreamingPacer.FIRST_SPREAD_SEC + 0.05)
      assertEquals(sample, afterHold, "held tail must release after TAIL_HOLD_SEC for '$sample'")
    }
  }

  @Test
  fun streamingEndDrainsWithin200msAndStopsWaiting() {
    val pacer = StreamingPacer()
    val first = "Starting reply "
    pacer.update(first, streaming = true, smooth = true, nowSec = 0.0)
    val full = first + "with many trailing words that should drain rapidly once streaming ends."
    pacer.update(full, streaming = true, smooth = true, nowSec = 0.8)
    assertTrue(pacer.revealedLength(0.8) < full.length)

    pacer.update(full, streaming = false, smooth = true, nowSec = 0.85)
    assertTrue(pacer.isWaiting(0.90))
    assertFalse(pacer.isDrained(0.90))

    val drainedAt = 0.85 + StreamingPacer.DRAIN_SEC + 0.01
    assertEquals(full.length, pacer.revealedLength(drainedAt))
    assertFalse(pacer.isWaiting(drainedAt))
    assertTrue(pacer.isDrained(drainedAt))
  }

  @Test
  fun smoothFalseRevealsInstantaneouslyWithZeroWaiting() {
    val pacer = StreamingPacer()
    val text = "Instant reveal when reduced motion is enabled."
    assertTrue(pacer.update(text, streaming = true, smooth = false, nowSec = 0.0))
    assertEquals(text.length, pacer.revealedLength(0.0))
    assertFalse(pacer.isWaiting(0.0))
  }

  @Test
  fun resetSeedsAlreadySeenPrefixAndOnlyPacesNewArrivals() {
    val pacer = StreamingPacer()
    val initial = "Already visible text before open "
    pacer.reset(initial.length)
    pacer.update(initial, streaming = true, smooth = true, nowSec = 1.0)
    assertEquals(initial.length, pacer.revealedLength(1.0))
    assertFalse(pacer.isWaiting(1.0))

    val grown = initial + "newly arrived streaming words "
    pacer.update(grown, streaming = true, smooth = true, nowSec = 1.5)
    assertEquals(initial.length, pacer.revealedLength(1.5))
    assertTrue(pacer.isWaiting(1.5))
    assertEquals(grown.length, pacer.revealedLength(2.6))
    assertFalse(pacer.isWaiting(2.6))
  }

  @Test
  fun stallDetectionTriggersAfterSilenceAndClearsOnArrivalOrEnd() {
    val pacer = StreamingPacer()
    val text = "Partial reply "
    pacer.update(text, streaming = true, smooth = true, nowSec = 1.0)
    assertEquals(text.length, pacer.revealedLength(1.1))
    assertFalse(pacer.isStalled(1.4))
    assertTrue(pacer.isStalled(1.7))

    pacer.update(text + "continues ", streaming = true, smooth = true, nowSec = 1.75)
    assertFalse(pacer.isStalled(1.75))

    pacer.update(text + "continues ", streaming = false, smooth = true, nowSec = 2.0)
    assertFalse(pacer.isStalled(3.0))
  }

  @Test
  fun continuousNonWhitespaceTextStreamsWithoutStalling() {
    val pacer = StreamingPacer()
    var text = ""
    for (i in 1..40) {
      text += "漢"
      pacer.update(text, streaming = true, smooth = true, nowSec = i * 0.1)
    }
    assertTrue(pacer.revealedLength(4.1) > 0)
    assertEquals(text.length, pacer.revealedLength(5.0))
  }

  @Test
  fun truncationRecoversAndRevealsRetainedPrefix() {
    val pacer = StreamingPacer()
    pacer.update("hello world ", streaming = true, smooth = true, nowSec = 0.0)
    assertEquals(0, pacer.revealedLength(0.0))
    pacer.update("hel", streaming = false, smooth = true, nowSec = 0.01)
    assertTrue(pacer.isWaiting(0.01) || pacer.revealedLength(0.01) == 3)
    assertEquals(3, pacer.revealedLength(0.5))
    assertFalse(pacer.isWaiting(0.5))
  }
}
