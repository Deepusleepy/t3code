package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.ThreadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QuietCatchUpTest {
  @get:Rule val compose = createComposeRule()

  private fun notes(count: Int) = List(count) { NoticeRow("notice:$it", null, ItemId("$it"), NoticeLevel.Info, "Note $it") }

  @Test
  fun syncingIsNotMentionedOverAConversationUntilItTakesLongButTroubleAndAnEmptyPageSaySoAtOnce() {
    var status by mutableStateOf(ThreadStatus.Syncing)
    var hasContent by mutableStateOf(true)
    var said: String? = null
    fun changes(change: () -> Unit) {
      change()
      Snapshot.sendApplyNotifications()
      compose.mainClock.advanceTimeBy(100)
    }
    compose.mainClock.autoAdvance = false
    compose.setContent { said = statusWords(status, hasContent) }
    compose.mainClock.advanceTimeBy(CATCHES_UP_SILENTLY_MS - 100)
    assertNull(said)
    compose.mainClock.advanceTimeBy(200)
    assertNotNull(said)

    changes { status = ThreadStatus.Current }
    assertNull(said)
    changes { status = ThreadStatus.Offline }
    assertNotNull(said)

    changes {
      status = ThreadStatus.Opening
      hasContent = false
    }
    assertNotNull(said)
  }

  private var now = 0L
  private var rows by mutableStateOf(notes(60))
  private var isCurrent by mutableStateOf(false)
  private lateinit var handle: TranscriptHandle

  private val page: @Composable () -> Unit = {
    FastThemeProvider {
      val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }) }
      handle = rememberTranscriptHandle { now }
      Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.height(400.dp), isCurrent)
    }
  }

  private fun opened(restoration: StateRestorationTester? = null) {
    if (restoration != null) restoration.setContent(page) else compose.setContent(page)
    compose.waitForIdle()
    assertTrue(handle.atEnd)
  }

  private fun caughtUp(afterMs: Long, count: Int) {
    now += afterMs
    rows = notes(count)
    isCurrent = true
    compose.waitForIdle()
  }

  @Test
  fun rowsThatArriveOnceTheReaderScrolledUpLeaveThePageWhereItIs() {
    opened()
    compose.onRoot().performTouchInput { swipeDown(startY = 80f, endY = 340f) }
    compose.waitForIdle()
    val read = handle.list.firstVisibleItemIndex
    caughtUp(afterMs = CATCHES_UP_SILENTLY_MS + 100, count = 120)
    assertEquals(read, handle.list.firstVisibleItemIndex)
    assertFalse(handle.atEnd)
    handle.scrollToEnd()
    compose.waitForIdle()
    assertTrue(handle.atEnd)
  }

  @Test
  fun rowsThatArriveWhileNothingWasSaidYetAreShownFromTheEnd() {
    opened()
    caughtUp(afterMs = 900, count = 120)
    assertTrue(handle.atEnd)
  }

  @Test
  fun slowCatchUpAndPlainTapAtBottomKeepFollowingUntilUserScrollsUp() {
    opened()
    compose.onRoot().performTouchInput { click() }
    caughtUp(afterMs = CATCHES_UP_SILENTLY_MS + 500, count = 120)
    assertTrue(handle.atEnd)
  }

  @Test
  fun aPageThatStillEndsOnScreenAfterALateRowFollowsTheReplyThatGrowsPastIt() {
    rows = notes(2)
    opened()
    caughtUp(afterMs = 5_000, count = 3)
    assertTrue(handle.atEnd)
    for (count in listOf(4, 40, 120)) {
      caughtUp(afterMs = 1_000, count)
      assertTrue("at $count rows", handle.atEnd)
    }
  }

  @Test
  fun aThreadThatFollowedBeforeARotationFollowsAfterItEvenWhileTheConnectionIsAway() {
    val restoration = StateRestorationTester(compose)
    opened(restoration)
    caughtUp(afterMs = 100, count = 60)
    isCurrent = false
    compose.waitForIdle()
    restoration.emulateSavedInstanceStateRestore()
    compose.waitForIdle()
    caughtUp(afterMs = 60_000, count = 120)
    assertTrue(handle.atEnd)
  }

  @Test
  fun aReaderWhoFollowsAThreadKeepsFollowingItAfterTheConnectionWasAway() {
    opened()
    caughtUp(afterMs = 100, count = 60)
    isCurrent = false
    compose.waitForIdle()
    caughtUp(afterMs = 60_000, count = 120)
    assertTrue(handle.atEnd)
  }
}
