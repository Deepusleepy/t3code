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
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle

private class EmittedValue(var text: String)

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
  maxLength: Int = Int.MAX_VALUE,
  keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
  onKeyboardAction: KeyboardActionHandler? = null,
  decorator: TextFieldDecorator? = null,
) {
  val state = remember(secret) { TextFieldState(value) }
  val emitted = remember(secret) { EmittedValue(value) }
  val currentOnValueChange by rememberUpdatedState(onValueChange)
  LaunchedEffect(state) {
    snapshotFlow { state.text.toString() }.collect { current ->
      if (current != emitted.text) {
        emitted.text = current
        currentOnValueChange(current)
      }
    }
  }
  LaunchedEffect(state, value) {
    if (value != emitted.text && value != state.text.toString()) {
      emitted.text = value
      state.setTextAndPlaceCursorAtEnd(value)
    }
  }
  val transformation = remember(maxLength) {
    if (maxLength < Int.MAX_VALUE) InputTransformation.maxLength(maxLength) else null
  }
  if (secret) {
    BasicSecureTextField(
      state, modifier, enabled = enabled, readOnly = readOnly, inputTransformation = transformation,
      textStyle = textStyle, cursorBrush = cursorBrush, keyboardOptions = keyboardOptions,
      onKeyboardAction = onKeyboardAction, decorator = decorator, textObfuscationMode = TextObfuscationMode.Hidden,
    )
  } else {
    BasicTextField(
      state, modifier, enabled = enabled, readOnly = readOnly, inputTransformation = transformation,
      textStyle = textStyle, cursorBrush = cursorBrush, keyboardOptions = keyboardOptions,
      onKeyboardAction = onKeyboardAction, decorator = decorator,
      lineLimits = if (maxLines == 1) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(minLines, maxLines),
    )
  }
}
