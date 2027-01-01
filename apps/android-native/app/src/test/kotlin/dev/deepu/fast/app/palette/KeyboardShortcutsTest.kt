package dev.deepu.fast.app.palette

import android.app.Application
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.nav.RootTab
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeyboardShortcutsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @OptIn(ExperimentalTestApi::class)
  @Test fun focusedEditorGetsLettersAndTheParentHandlesOnlyTheShortcut() {
    val commands = mutableListOf<KeyboardShortcut>()
    val text = mutableStateOf("")
    compose.setContent {
      Box(Modifier.fastKeyboardShortcuts(commands::add)) {
        BasicTextField(text.value, { text.value = it })
      }
    }
    val field = compose.onNode(hasSetTextAction())
    field.performClick().assertIsFocused()
    field.performKeyInput {
      pressKey(Key.K)
      keyDown(Key.CtrlLeft)
      pressKey(Key.K)
      keyUp(Key.CtrlLeft)
    }
    field.assertTextEquals("k")
    assertEquals(listOf(KeyboardShortcut.Palette), commands)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun terminalCanOwnAllKeysAndSheetsCanOwnEscapeAlone() {
    val commands = mutableListOf<KeyboardShortcut>()
    val terminalFocused = mutableStateOf(true)
    compose.setContent {
      val shortcuts = if (terminalFocused.value) Modifier.fastKeyboardShortcuts(enabled = false, dispatch = commands::add)
        else Modifier.fastKeyboardShortcuts(handleEscape = false, dispatch = commands::add)
      Box(shortcuts) {
        BasicTextField("", {})
      }
    }
    val field = compose.onNode(hasSetTextAction()).performClick()
    fun pressKeys() = field.performKeyInput {
      keyDown(Key.CtrlLeft)
      pressKey(Key.K)
      keyUp(Key.CtrlLeft)
      pressKey(Key.Escape)
    }
    pressKeys()
    compose.runOnIdle {
      assertTrue(commands.isEmpty())
      terminalFocused.value = false
    }
    pressKeys()
    assertEquals(listOf(KeyboardShortcut.Palette), commands)
  }

  private fun key(code: Int, modifiers: Int = 0, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0) =
    KeyEvent(1, 2, action, code, repeat, modifiers)

  @Test fun eitherPlatformModifierDispatchesExactlyOnceAndHandlersCanDecline() {
    val commands = mutableListOf<KeyboardShortcut>()
    for (modifier in listOf(KeyEvent.META_CTRL_ON, KeyEvent.META_META_ON)) {
      commands.clear()
      for (code in listOf(KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_COMMA)) {
        assertTrue(dispatchShortcut(key(code, modifier), commands::add))
        assertFalse(dispatchShortcut(key(code, modifier, KeyEvent.ACTION_UP), commands::add))
        assertFalse(dispatchShortcut(key(code, modifier, repeat = 1), commands::add))
      }
      assertEquals(listOf(KeyboardShortcut.Palette, KeyboardShortcut.NewChat, KeyboardShortcut.Search, KeyboardShortcut.Settings), commands)
      commands.clear()
      for (code in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_6) assertTrue(dispatchShortcut(key(code, modifier), commands::add))
      assertEquals(RootTab.entries - RootTab.Settings, commands.mapNotNull { it.tab })
    }
    assertTrue(dispatchShortcut(key(KeyEvent.KEYCODE_ESCAPE), commands::add))
    assertEquals(KeyboardShortcut.Back, commands.last())
    assertFalse(dispatchShortcut(key(KeyEvent.KEYCODE_ESCAPE), { false }))
  }

  @Test fun plainTypingEditingAndAltGrPassThroughWithoutDispatch() {
    for (code in listOf(KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_1,
      KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_SPACE)) {
      for (mask in listOf(0, KeyEvent.META_SHIFT_ON, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON, KeyEvent.META_ALT_ON or KeyEvent.META_CTRL_ON)) {
        assertFalse(dispatchShortcut(key(code, mask), { error("Intercepted typing") }))
      }
    }
    for (code in listOf(KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_7)) {
      assertFalse(dispatchShortcut(key(code, KeyEvent.META_CTRL_ON), { error("Unexpected shortcut") }))
    }
  }
}
