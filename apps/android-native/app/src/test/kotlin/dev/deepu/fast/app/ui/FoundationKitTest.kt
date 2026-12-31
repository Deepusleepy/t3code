package dev.deepu.fast.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.FontChoice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoundationKitTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun stableProjectHuesMatchAcrossDevicesAndNormalizedNames() {
    assertEquals(projectMonogramColor("  Ａlpha "), projectMonogramColor("alpha"))
    assertEquals(projectMonogramColor("project"), projectMonogramColor("  "))
    assertNotEquals(projectMonogramColor("alpha"), projectMonogramColor("beta"))
    assertEquals(Color(0xFF3B82F6), projectMonogramColor("e"))
  }

  @Test
  fun toggleReflectsTheControlledValueAndStopsWhenDisabled() {
    val checked = mutableStateOf(false)
    compose.setContent {
      FastThemeProvider {
        FastSwitch(checked.value, { checked.value = it }, Modifier.testTag("toggle"), enabled = !checked.value)
      }
    }
    val toggle = compose.onNodeWithTag("toggle")
    toggle.assertIsOff().performClick().assertIsOn()
    toggle.performClick().assertIsOn()
  }

  @Test
  fun draggingDownDismissesTheSheetOnceAndRemovesTheDialog() {
    val visible = mutableStateOf(true)
    var dismissals = 0
    compose.setContent {
      FastThemeProvider {
        FastSheet(visible.value, {
          dismissals++
          visible.value = false
        }) {
          Box(Modifier.fillMaxWidth().height(240.dp).testTag("content"))
        }
      }
    }
    compose.onNodeWithTag("content").performTouchInput { swipeDown() }
    compose.onNodeWithTag("content").assertDoesNotExist()
    assertEquals(1, dismissals)
  }

  @Test
  fun popupOffersTheCurrentSelectionAndAcceptsAnother() {
    val expanded = mutableStateOf(true)
    compose.setContent {
      FastThemeProvider {
        Box {
          FastMenu(expanded.value, { expanded.value = false }) {
            FastMenuItem("System", selected = true) {}
            FastMenuItem("Dark") { expanded.value = false }
          }
        }
      }
    }
    compose.onNodeWithText("System").assertIsSelected()
    compose.onNodeWithText("Dark").performClick().assertDoesNotExist()
  }

  @Test
  fun workingTextStaysStillAtScaleZeroAndResumesWithMotion() {
    val resolver = compose.activity.contentResolver
    val key = Settings.Global.ANIMATOR_DURATION_SCALE
    val original = Settings.Global.getString(resolver, key)
    try {
      Settings.Global.putFloat(resolver, key, 0f)
      compose.setContent {
        FastThemeProvider(font = FontChoice.System) {
          ShimmerText("Checking changes", Fast.type.body, Modifier.background(Color.White))
        }
      }
      compose.runOnIdle { compose.activity.window.decorView.dispatchWindowFocusChanged(true) }
      val bounds = compose.onNodeWithText("Checking changes").fetchSemanticsNode().boundsInWindow
      fun pixels() = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val image = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.translate(-bounds.left, -bounds.top)
        view.draw(canvas)
        image
      }
      val still = pixels()
      compose.mainClock.advanceTimeBy(560)
      assertTrue(still.sameAs(pixels()))
      compose.runOnIdle {
        Settings.Global.putFloat(resolver, key, 1f)
        resolver.notifyChange(Settings.Global.getUriFor(key), null)
      }
      compose.mainClock.advanceTimeBy(560)
      assertFalse(still.sameAs(pixels()))
    } finally {
      Settings.Global.putString(resolver, key, original)
    }
  }
}
