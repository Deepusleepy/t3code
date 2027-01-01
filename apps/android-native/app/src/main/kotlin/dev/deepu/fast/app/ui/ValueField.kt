package dev.deepu.fast.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ValueField(
  value: String,
  onValueChange: (String) -> Unit,
  modifier: Modifier,
  textStyle: TextStyle,
  cursorBrush: Brush,
  enabled: Boolean = true,
  readOnly: Boolean = false,
  secret: Boolean = false,
  minLines: Int = 1,
  maxLines: Int = 1,
  keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
  onKeyboardAction: KeyboardActionHandler? = null,
  decorator: TextFieldDecorator? = null,
) {
  val state = remember(secret) { TextFieldState(value) }
  if (state.text.toString() != value) SideEffect { state.setTextAndPlaceCursorAtEnd(value) }
  val update = InputTransformation {
    if (changes.changeCount > 0) onValueChange(asCharSequence().toString())
  }
  if (secret) {
    BasicSecureTextField(
      state, modifier, enabled = enabled, readOnly = readOnly, inputTransformation = update,
      textStyle = textStyle, cursorBrush = cursorBrush, keyboardOptions = keyboardOptions,
      onKeyboardAction = onKeyboardAction, decorator = decorator, textObfuscationMode = TextObfuscationMode.Hidden,
    )
  } else {
    BasicTextField(
      state, modifier, enabled = enabled, readOnly = readOnly, inputTransformation = update,
      textStyle = textStyle, cursorBrush = cursorBrush, keyboardOptions = keyboardOptions,
      onKeyboardAction = onKeyboardAction, decorator = decorator,
      lineLimits = if (maxLines == 1) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(minLines, maxLines),
    )
  }
}
