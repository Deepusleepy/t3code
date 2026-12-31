package dev.deepu.fast.app.terminal

import android.content.ClipboardManager
import android.view.KeyEvent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt

private enum class Accessory(val label: String, val sequence: String, val keyCode: Int? = null) {
  Escape("Esc", "\u001b", KeyEvent.KEYCODE_ESCAPE),
  Tab("Tab", "\t", KeyEvent.KEYCODE_TAB),
  Control("Ctrl", ""),
  Up("↑", "\u001b[A", KeyEvent.KEYCODE_DPAD_UP),
  Down("↓", "\u001b[B", KeyEvent.KEYCODE_DPAD_DOWN),
  Left("←", "\u001b[D", KeyEvent.KEYCODE_DPAD_LEFT),
  Right("→", "\u001b[C", KeyEvent.KEYCODE_DPAD_RIGHT),
  Pipe("|", "|"),
  Slash("/", "/"),
  Tilde("~", "~"),
  Paste(TerminalWords.Paste, ""),
}

private fun controlCode(value: Char): String? = when (val c = value.uppercaseChar()) {
  in '@'..'_' -> (c.code and 31).toChar().toString()
  ' ' -> "\u0000"
  '?' -> "\u007f"
  else -> null
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TerminalKeys(
  focus: FocusRequester,
  write: (String) -> Unit,
  paste: (String) -> Unit,
) {
  val keyboard = LocalSoftwareKeyboardController.current
  val context = LocalContext.current
  var control by remember { mutableStateOf(false) }
  fun send(value: String) {
    val data = if (control && value.length == 1) controlCode(value[0]) ?: value else value
    control = false
    write(data)
  }
  fun clipboard() {
    control = false
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
    if (clip.itemCount > 0) clip.getItemAt(0).text?.let { paste(it.toString()) }
  }

  BasicTextField(
    state = rememberTextFieldState(" "),
    modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus).testTag("terminal-input").semantics { hideFromAccessibility() }
      .onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
        val data = when (event.keyCode) {
          KeyEvent.KEYCODE_DEL -> "\u007f"
          KeyEvent.KEYCODE_FORWARD_DEL -> "\u001b[3~"
          KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
          KeyEvent.KEYCODE_PASTE -> {
            clipboard()
            return@onPreviewKeyEvent true
          }
          else -> if (event.isCtrlPressed && event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            if (event.isShiftPressed && event.keyCode == KeyEvent.KEYCODE_V) {
              clipboard()
              return@onPreviewKeyEvent true
            }
            (event.keyCode - KeyEvent.KEYCODE_A + 1).toChar().toString()
          } else Accessory.entries.firstOrNull { key -> key.keyCode == event.keyCode }?.sequence
        }
        if (data != null) send(data)
        data != null
      },
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.None),
    onKeyboardAction = { send("\r") },
    inputTransformation = InputTransformation {
      if (changes.changeCount == 0) return@InputTransformation
      val range = changes.getRange(0)
      val value = asCharSequence().substring(range.min, range.max)
      revertAllChanges()
      when {
        value.isEmpty() -> send("\u007f")
        value == "\n" || value == "\r" -> send("\r")
        value.codePointCount(0, value.length) == 1 && (value[0] >= ' ' || value == "\t") -> send(value)
        else -> {
          control = false
          paste(value)
        }
      }
    },
  )
  val colors = Fast.colors
  Row(Modifier.background(colors.header).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 4.dp)) {
    for (key in Accessory.entries) {
      val active = key == Accessory.Control && control
      Pressable(
        onClick = {
          when (key) {
            Accessory.Control -> {
              control = !control
              focus.requestFocus()
              keyboard?.show()
            }
            Accessory.Paste -> clipboard()
            else -> send(key.sequence)
          }
        },
        modifier = Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
          .then(if (active) Modifier.background(colors.primary) else Modifier)
          .then(if (key == Accessory.Control) Modifier.semantics { selected = active } else Modifier),
      ) {
        Txt(key.label, Fast.type.footnoteMono, if (active) colors.primaryForeground else colors.foreground, Modifier.padding(horizontal = 8.dp))
      }
    }
  }
}
