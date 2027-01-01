package dev.deepu.fast.app.palette

import android.view.KeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import dev.deepu.fast.app.nav.RootTab

enum class KeyboardShortcut(val tab: RootTab? = null) {
  Palette, NewChat, Search, Settings, Back,
  Chats(RootTab.Chats), Inbox(RootTab.Inbox), Pulls(RootTab.Pulls),
  Usage(RootTab.Usage), Issues(RootTab.Issues), Schedules(RootTab.Schedules),
}

fun Modifier.fastKeyboardShortcuts(dispatch: (KeyboardShortcut) -> Boolean): Modifier =
  fastKeyboardShortcuts(enabled = true, dispatch = dispatch)

fun Modifier.fastKeyboardShortcuts(
  enabled: Boolean = true,
  handleEscape: Boolean = true,
  dispatch: (KeyboardShortcut) -> Boolean,
): Modifier = if (!enabled) this else onPreviewKeyEvent {
  dispatchShortcut(it.nativeKeyEvent, dispatch, handleEscape)
}

internal fun dispatchShortcut(event: KeyEvent, dispatch: (KeyboardShortcut) -> Boolean, handleEscape: Boolean = true): Boolean {
  if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || event.isCanceled) return false
  if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) return handleEscape && event.hasNoModifiers() && dispatch(KeyboardShortcut.Back)
  if (!event.hasModifiers(KeyEvent.META_CTRL_ON) && !event.hasModifiers(KeyEvent.META_META_ON)) return false
  return dispatch(when (event.keyCode) {
    KeyEvent.KEYCODE_K -> KeyboardShortcut.Palette
    KeyEvent.KEYCODE_N -> KeyboardShortcut.NewChat
    KeyEvent.KEYCODE_F -> KeyboardShortcut.Search
    KeyEvent.KEYCODE_COMMA -> KeyboardShortcut.Settings
    KeyEvent.KEYCODE_1 -> KeyboardShortcut.Chats
    KeyEvent.KEYCODE_2 -> KeyboardShortcut.Inbox
    KeyEvent.KEYCODE_3 -> KeyboardShortcut.Pulls
    KeyEvent.KEYCODE_4 -> KeyboardShortcut.Usage
    KeyEvent.KEYCODE_5 -> KeyboardShortcut.Issues
    KeyEvent.KEYCODE_6 -> KeyboardShortcut.Schedules
    else -> return false
  })
}
