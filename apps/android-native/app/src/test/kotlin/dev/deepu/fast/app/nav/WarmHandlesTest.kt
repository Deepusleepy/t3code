package dev.deepu.fast.app.nav

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.unused
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WarmHandlesTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val core = CountingCore()
  private val first = ref("thread-1")
  private val second = ref("thread-2")

  @Test
  fun aPressOpensOneHandleThatTheScreenTakesOnce() {
    val warm = WarmHandles(core)
    warm.press(first)
    val taken = warm.take(first)
    assertSame(core.opened.single(), taken)
    assertNull(warm.take(first))
    warm.clear()
    assertEquals(1, core.live)
  }

  @Test
  fun aPressOnAnotherRowClosesTheFirstHandle() {
    val warm = WarmHandles(core)
    warm.press(first)
    warm.press(second)
    assertEquals(listOf(true, false), core.opened.map { it.closed })
    assertNull(warm.take(first))
  }

  @Test
  fun aLateCancelOfTheFirstPressDoesNotCloseTheSecondPressOnTheSameRow() {
    val warm = WarmHandles(core)
    val press = warm.press(first)
    warm.press(first)
    warm.cancel(press)
    assertEquals(1, core.live)
    assertSame(core.opened.single(), warm.take(first))
  }

  @Test
  fun aLateCancelOfAPressOnAnotherRowDoesNotCloseTheHeldPress() {
    val warm = WarmHandles(core)
    val press = warm.press(first)
    warm.press(second)
    warm.cancel(press)
    assertEquals(1, core.live)
    assertSame(core.opened.last(), warm.take(second))
  }

  @Test
  fun aPressHeldAcrossAnActivityRecreationLeavesNoLease() {
    var warm: WarmHandles? = null
    compose.setContent {
      val remembered = remember { WarmHandles(core) }
      SideEffect { warm = remembered }
    }
    compose.runOnIdle { checkNotNull(warm).press(first) }
    assertEquals(1, core.live)
    compose.activityRule.scenario.recreate()
    compose.waitForIdle()
    assertEquals(0, core.live)
  }

  @Test
  fun aPressHeldThroughAnUnrelatedRedrawKeepsItsHandleUntilTheRouteChanges() {
    val warm = WarmHandles(core)
    val redraws = mutableIntStateOf(0)
    val top = mutableStateOf("home")
    compose.setContent {
      redraws.intValue
      ReleaseWarmOnRouteChange(warm, top.value)
    }
    compose.runOnIdle { warm.press(first) }
    compose.runOnIdle { redraws.intValue++ }
    compose.waitForIdle()
    assertSame(core.opened.single(), warm.held(first))
    compose.runOnIdle { top.value = "list" }
    compose.waitForIdle()
    assertEquals(0, core.live)
  }

  private fun ref(id: String) = ThreadRef(EnvironmentId("env"), ThreadId(id))

  private class CountingHandle(override val ref: ThreadRef) : ThreadHandle by unused() {
    var closed = false

    override fun close() {
      closed = true
    }
  }

  private class CountingCore : T3Core by unused() {
    val opened = ArrayList<CountingHandle>()
    val live: Int
      get() = opened.count { !it.closed }

    override fun thread(ref: ThreadRef): ThreadHandle = CountingHandle(ref).also { opened += it }
  }
}
