package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HeavyThreadTest {
  @Test
  fun compactFormOfTheHeavyThreadDecodesToThePlainOne() {
    val thread = ThreadId(HeavyThread.THREAD)
    val plain = HeavyThread.plain()
    val compact = HeavyThread.compact(plain)
    val expected = decodeSnapshot(plain.toString(), thread)
    assertSameThread(expected, decodeSnapshot(compact.toString(), thread))
    assertEquals(208, expected.items.size)
    assertEquals(208, expected.timeline.refs().size)
    assertEquals(26, expected.items.toMap().values.count { it is TurnItem.Reasoning })
    assertTrue(compact.toString().length < plain.toString().length / 2)
  }
}
