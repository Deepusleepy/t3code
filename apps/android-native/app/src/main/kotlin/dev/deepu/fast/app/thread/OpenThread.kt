package dev.deepu.fast.app.thread

import androidx.compose.runtime.staticCompositionLocalOf
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.T3Core
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.IntState
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.mutableIntStateOf
import dev.deepu.fast.core.runtime.ThreadHandle

/**
 * The handle of one thread screen and its draft field. When the screen leaves, the field's last text
 * is handed to the handle before it closes; a composition thrown away before it was used closes
 * the handle only. [claims] counts the times a claim replaced the field's text under the user.
 */
class OpenThread(val handle: ThreadHandle, val field: TextFieldState) : RememberObserver {
  private val claimed = mutableIntStateOf(0)
  val claims: IntState = claimed

  fun claim() {
    val text = handle.claim(field.text.toString()) ?: return
    field.setTextAndPlaceCursorAtEnd(text)
    claimed.intValue++
  }

  override fun onRemembered() = Unit

  override fun onForgotten() {
    handle.edit(field.text.toString())
    handle.close()
  }

  override fun onAbandoned() = handle.close()
}

internal class DraftTargets {
  val fields = mutableMapOf<ThreadRef, TextFieldState>()

  fun append(core: T3Core, ref: ThreadRef, quote: String): Boolean {
    val field = fields[ref] ?: return core.addToDraft(ref, quote)
    val existing = field.text.toString()
    field.setTextAndPlaceCursorAtEnd(if (existing.isBlank()) quote else "$existing\n\n$quote")
    return true
  }
}

internal val LocalDraftTargets = staticCompositionLocalOf<DraftTargets?> { null }
