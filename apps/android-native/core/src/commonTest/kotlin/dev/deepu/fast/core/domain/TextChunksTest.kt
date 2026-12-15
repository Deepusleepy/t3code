package dev.deepu.fast.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TextChunksTest {
  @Test
  fun appendingKeepsEarlierTextSharedAndOnlyTheTailGrows() {
    var text = TextChunks.Empty
    val piece = "0123456789".repeat(30)
    val snapshots = ArrayList<TextChunks>()
    repeat(20) {
      text = text.append(piece)
      snapshots.add(text)
    }
    assertEquals(piece.repeat(20), text.toString())
    assertEquals(piece.length * 20, text.length)
    assertTrue(text.chunks.isNotEmpty())
    assertTrue(text.tail.length <= 1024 + piece.length)
    snapshots.forEachIndexed { index, held -> assertEquals(piece.repeat(index + 1), held.toString()) }
    val earlier = snapshots[snapshots.size - 2]
    assertTrue(earlier.chunks.indices.all { earlier.chunks[it] === text.chunks[it] })
  }

  @Test
  fun equalityIsByTextNotByHowItWasSplit() {
    val split = TextChunks.of("a".repeat(1500)).append("b".repeat(1500)).append("c")
    val whole = TextChunks.of("a".repeat(1500) + "b".repeat(1500) + "c")
    assertEquals(whole, split)
    assertEquals(whole.hashCode(), split.hashCode())
    assertTrue(split.sameText(whole))
    assertNotEquals(whole, split.append("d"))
    assertTrue(split.joined().chunks.isEmpty())
    assertEquals(whole.toString(), split.joined().toString())
  }

  @Test
  fun emptyTextIsOneSharedValue() {
    assertSame(TextChunks.Empty, TextChunks.of(""))
    assertEquals(0, TextChunks.Empty.length)
    assertSame(TextChunks.Empty.joined(), TextChunks.Empty)
    assertEquals("x", TextChunks.Empty.append("x").toString())
  }
}
