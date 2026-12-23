package dev.deepu.fast.app.home

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.ui.CompositionCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeKeptTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()

  @get:Rule(order = 1) val app = AppRig(compose)

  private val counts = CompositionCounts()

  @Test
  fun backShowsTheSameListInOneFrameWithWhatCameMeanwhile() {
    app.pair(OPENED)
    val renamed = app.refOf(RENAMED_FROM)
    app.show(counts = counts)
    app.waitFor { app.shows(OPENED) && app.shows(RENAMED_FROM) }
    val rowsOnScreen = counts["ThreadRow"]
    assertTrue("$rowsOnScreen", rowsOnScreen > 3)
    compose.onNode(hasText(OPENED)).performClick()
    app.waitFor { !app.shows(RENAMED_FROM) && app.shows("Ask anything") }
    compose.waitForIdle()

    val whenHidden = counts["ThreadRow"]
    app.world.elsewhere(renamed.threadId.value, "thread.metadata.update", "title" to RENAMED_TO)
    app.waitForCore { app.core.threads.value.rowOf(renamed)?.title == RENAMED_TO }
    compose.waitForIdle()
    assertEquals("a hidden list composes nothing", whenHidden, counts["ThreadRow"])

    compose.mainClock.autoAdvance = false
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
    compose.mainClock.advanceTimeByFrame()
    assertTrue("the first frame is current", app.shows(RENAMED_TO))
    assertTrue("only rows that changed are composed, not ${counts["ThreadRow"] - whenHidden}", counts["ThreadRow"] - whenHidden <= 2)
  }

  private companion object {
    const val OPENED = "Fix scroll jump"
    const val RENAMED_FROM = "Retry failed sends"
    const val RENAMED_TO = "Retry every failed send"
  }
}
