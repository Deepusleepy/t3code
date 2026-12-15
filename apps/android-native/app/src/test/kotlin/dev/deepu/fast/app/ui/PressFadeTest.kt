package dev.deepu.fast.app.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PressFadeTest {
  @get:Rule val compose = createComposeRule()

  private fun SemanticsNodeInteraction.renderedAlpha(): Float {
    compose.waitForIdle()
    val info = fetchSemanticsNode().layoutInfo
    val layerBlockGetter =
      generateSequence<Class<*>>(info.coordinates.javaClass) { it.superclass }
        .firstNotNullOf { cls -> runCatching { cls.getDeclaredMethod("getLayerBlock") }.getOrNull() }
        .apply { isAccessible = true }
    val inner = info.coordinates
    @Suppress("UNCHECKED_CAST")
    val block = layerBlockGetter.invoke(inner) as? (androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit)
    if (block != null) {
      val scope = GraphicsLayerScope()
      scope.block()
      return scope.alpha
    }
    for (mod in info.getModifierInfo()) {
      @Suppress("UNCHECKED_CAST")
      val modBlock = layerBlockGetter.invoke(mod.coordinates) as? (androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit)
      if (modBlock != null) {
        val scope = GraphicsLayerScope()
        scope.modBlock()
        return scope.alpha
      }
    }
    return 1f
  }

  private fun keyDown(key: Key, repeat: Int = 0) =
    KeyEvent(NativeKeyEvent(0L, 0L, NativeKeyEvent.ACTION_DOWN, key.nativeKeyCode, repeat))

  private fun keyUp(key: Key) =
    KeyEvent(NativeKeyEvent(0L, 0L, NativeKeyEvent.ACTION_UP, key.nativeKeyCode, 0))

  @Test
  fun keyboardTapAndRepeatShowFeedbackAndResetOnRelease() {
    val requester = FocusRequester()
    var clicks = 0
    compose.setContent {
      FastThemeProvider {
        PressFade(
          onClick = { clicks++ },
          modifier = Modifier.size(64.dp).focusRequester(requester),
          label = "Copy code",
        ) {
          Txt("Copy", Fast.type.footnoteMedium, Fast.colors.foreground)
        }
      }
    }
    compose.runOnIdle { requester.requestFocus() }
    val button = compose.onNodeWithContentDescription("Copy code")
    val pressedAlpha = LightTheme.motion.pressedAlpha

    for (key in listOf(Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter)) {
      val before = clicks
      assertEquals("idle before $key", 1f, button.renderedAlpha(), 0.001f)

      button.performKeyPress(keyDown(key))
      assertEquals("down feedback for $key", pressedAlpha, button.renderedAlpha(), 0.001f)

      button.performKeyPress(keyUp(key))
      assertEquals("up reset for $key", 1f, button.renderedAlpha(), 0.001f)
      assertEquals("tap click count for $key", before + 1, clicks)

      button.performKeyPress(keyDown(key, repeat = 0))
      assertEquals("repeat initial down for $key", pressedAlpha, button.renderedAlpha(), 0.001f)

      button.performKeyPress(keyDown(key, repeat = 1))
      assertEquals("repeat down for $key", pressedAlpha, button.renderedAlpha(), 0.001f)

      button.performKeyPress(keyUp(key))
      assertEquals("repeat release reset for $key", 1f, button.renderedAlpha(), 0.001f)
      assertEquals("repeat click count for $key", before + 2, clicks)
    }
  }

  @Test
  fun focusLossClearsKeyboardPressAndPointerStaysIndependent() {
    val first = FocusRequester()
    val second = FocusRequester()
    compose.setContent {
      FastThemeProvider {
        Column {
          PressFade(onClick = {}, modifier = Modifier.size(64.dp).focusRequester(first), label = "First") {
            Txt("First", Fast.type.footnoteMedium, Fast.colors.foreground)
          }
          PressFade(onClick = {}, modifier = Modifier.size(64.dp).focusRequester(second), label = "Second") {
            Txt("Second", Fast.type.footnoteMedium, Fast.colors.foreground)
          }
        }
      }
    }
    val pressedAlpha = LightTheme.motion.pressedAlpha
    val firstNode = compose.onNodeWithContentDescription("First")
    compose.runOnIdle { first.requestFocus() }

    firstNode.performKeyPress(keyDown(Key.Enter))
    assertEquals(pressedAlpha, firstNode.renderedAlpha(), 0.001f)

    compose.runOnIdle { second.requestFocus() }
    assertEquals(1f, firstNode.renderedAlpha(), 0.001f)

    compose.runOnIdle { first.requestFocus() }
    firstNode.performTouchInput { down(center) }
    assertEquals(pressedAlpha, firstNode.renderedAlpha(), 0.001f)

    firstNode.performKeyPress(keyDown(Key.Enter))
    firstNode.performKeyPress(keyUp(Key.Enter))
    assertEquals(pressedAlpha, firstNode.renderedAlpha(), 0.001f)

    firstNode.performTouchInput { up() }
    assertEquals(1f, firstNode.renderedAlpha(), 0.001f)
  }

  @Test
  fun repeatedKeyHoldDoesNotLeaveButtonFadedAfterRelease() {
    val requester = FocusRequester()
    var clicks = 0
    compose.setContent {
      FastThemeProvider {
        PressFade(onClick = { clicks++ }, modifier = Modifier.size(64.dp).focusRequester(requester), label = "Copy code") {
          Txt("Copy", Fast.type.footnoteMedium, Fast.colors.foreground)
        }
      }
    }
    compose.runOnIdle { requester.requestFocus() }
    val button = compose.onNodeWithContentDescription("Copy code")
    button.performKeyPress(keyDown(Key.Enter, repeat = 0))
    button.performKeyPress(keyDown(Key.Enter, repeat = 1))
    button.performKeyPress(keyDown(Key.Enter, repeat = 2))
    button.performKeyPress(keyUp(Key.Enter))
    assertEquals(1f, button.renderedAlpha(), 0.001f)
    assertEquals(1, clicks)
  }
}
