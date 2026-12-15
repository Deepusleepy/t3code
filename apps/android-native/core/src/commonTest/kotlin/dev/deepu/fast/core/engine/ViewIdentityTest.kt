package dev.deepu.fast.core.engine

import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.shellValues
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * A state flow compares every new value with the one it holds before it emits. Comparing two threads
 * by content walks every record, so a published view is equal only to itself.
 */
class ViewIdentityTest {
  @Test
  fun twoThreadViewsOfTheSameStateAreDifferentValuesAndAFlowTakesBoth() {
    val state = decodeSnapshot(Golden.json("trace/lifecycle").getValue("snapshot").toString())
    val first = ThreadView(7, state, ViewSource.Live, Freshness.Current, emptyMap())
    val second = ThreadView(7, state, ViewSource.Live, Freshness.Current, emptyMap())
    assertEquals(first, first)
    assertNotEquals(first, second)
    val flow = MutableStateFlow(first)
    flow.value = second
    assertSame(second, flow.value)
  }

  @Test
  fun twoShellViewsOfTheSameStateAreDifferentValuesAndAFlowTakesBoth() {
    val state = assertIs<ShellReduction.Applied>(ShellReducer.reduce(null, shellValues("shell/snapshot").first())).state
    val first = ShellView(7, state, ViewSource.Live, Freshness.Current)
    val second = ShellView(7, state, ViewSource.Live, Freshness.Current)
    assertNotEquals(first, second)
    val flow = MutableStateFlow(first)
    flow.value = second
    assertSame(second, flow.value)
  }
}
