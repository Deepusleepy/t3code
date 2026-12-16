package dev.deepu.fast.app.thread

import androidx.compose.runtime.RememberObserver
import dev.deepu.fast.core.runtime.ThreadHandle

/** The handle of one thread screen. It closes when the screen leaves and when the composition that made it is thrown away. */
class OpenThread(val handle: ThreadHandle) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() = handle.close()

  override fun onAbandoned() = handle.close()
}
