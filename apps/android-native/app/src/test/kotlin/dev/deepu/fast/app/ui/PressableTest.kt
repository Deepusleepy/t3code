package dev.deepu.fast.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.FastThemeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PressableTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val requester = FocusRequester()
  private lateinit var input: InputModeManager
  private var clicks = 0
  private var compositions = 0

  private fun show(enabled: Boolean) =
    compose.setContent {
      input = LocalInputModeManager.current
      FastThemeProvider {
        Pressable(onClick = { clicks++ }, modifier = Modifier.size(64.dp).focusRequester(requester), enabled = enabled, label = LABEL) {
          compositions++
          Box(Modifier.size(64.dp).background(Color.Red))
        }
      }
    }

  private val button
    get() = compose.onNodeWithContentDescription(LABEL)

  private fun drawn(): Int {
    val at = button.fetchSemanticsNode().boundsInWindow.center
    return compose.runOnIdle {
      val window = compose.activity.window.decorView
      Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888).also { window.draw(Canvas(it)) }.getPixel(at.x.toInt(), at.y.toInt())
    }
  }

  @Test
  fun pressHighlightsUntilReleaseWithoutRecomposingContent() {
    show(enabled = true)
    assertEquals(RED, drawn())
    val before = compositions
    button.performTouchInput { down(center) }
    assertNotEquals(RED, drawn())
    button.performTouchInput { up() }
    assertEquals(RED, drawn())
    assertEquals(before, compositions)
    assertEquals(1, clicks)
  }

  @Test
  fun aButtonThatDoesNothingLooksDimmed() {
    show(enabled = false)
    assertNotEquals(RED, drawn())
  }

  @Test
  fun everyKeyThatClicksClicksOnceEvenWhenItRepeats() {
    show(enabled = true)
    compose.runOnIdle {
      input.requestInputMode(InputMode.Keyboard)
      requester.requestFocus()
    }
    button.assertIsFocused()
    val keys = listOf(Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter)
    for (key in keys) {
      button.performKeyPress(event(key, NativeKeyEvent.ACTION_DOWN, 0))
      button.performKeyPress(event(key, NativeKeyEvent.ACTION_DOWN, 1))
      button.performKeyPress(event(key, NativeKeyEvent.ACTION_UP, 0))
    }
    assertEquals(keys.size, clicks)
  }

  private fun event(key: Key, action: Int, repeat: Int) = KeyEvent(NativeKeyEvent(0L, 0L, action, key.nativeKeyCode, repeat))

  private companion object {
    const val LABEL = "Copy code"
    const val RED = android.graphics.Color.RED
  }
}
