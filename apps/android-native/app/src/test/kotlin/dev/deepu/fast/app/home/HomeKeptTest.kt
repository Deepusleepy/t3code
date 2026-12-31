package dev.deepu.fast.app.home

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.requestFocus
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
@Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi")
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

  @Test
  fun aKeyPressedAgainAfterHomeIsLeftDoesNotReachIt() {
    app.pair(OPENED)
    app.show()
    app.waitFor { app.shows(OPENED) }
    compose.runOnIdle { compose.activity.window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)) }
    val settings = compose.onNode(hasContentDescription("Settings") or hasText("Settings"))
    settings.requestFocus()
    settings.assertIsFocused()
    fun enter() {
      compose.runOnUiThread { for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) compose.activity.window.decorView.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER)) }
      compose.waitForIdle()
    }
    enter()
    app.waitFor { !app.shows(OPENED) }
    enter()
    if (!app.shows(OPENED)) compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
    assertTrue("one Back leaves Settings", app.shows(OPENED))
  }

  private companion object {
    const val OPENED = "Fix scroll jump"
    const val RENAMED_FROM = "Retry failed sends"
    const val RENAMED_TO = "Retry every failed send"
  }
}
