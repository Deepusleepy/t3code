package dev.deepu.fast.app.thread

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.RememberObserver
import dev.deepu.fast.core.runtime.ThreadHandle

/**
 * The handle of one thread screen and its draft field. When the screen leaves, the field's last text
 * is handed to the handle before it closes; a composition thrown away before it was used closes
 * the handle only.
 */
class OpenThread(val handle: ThreadHandle, val field: TextFieldState) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() {
    handle.edit(field.text.toString())
    handle.close()
  }

  override fun onAbandoned() = handle.close()
}
