package dev.deepu.fast.app.nav

import androidx.compose.runtime.RememberObserver
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle

/** One press on a Home row, told apart from every other press by identity. */
class Press internal constructor()

/** The handle a press, a tap or a link opens before the thread screen first composes, so that screen starts with what the handle already holds. Main thread only. */
class WarmHandles(private val core: T3Core) : RememberObserver {
  private class Held(val press: Press, val handle: ThreadHandle)

  private var held: Held? = null

  /** Returns the identity of this press. A second press on the same thread keeps the handle and takes it over. */
  fun press(ref: ThreadRef): Press {
    val press = Press()
    val kept = held?.handle?.takeIf { it.ref == ref }
    if (kept == null) held?.handle?.close()
    held = Held(press, kept ?: core.thread(ref))
    return press
  }

  /** Closes the handle only while [press] is still the press that holds it. */
  fun cancel(press: Press) {
    if (held?.press === press) clear()
  }

  /** Hands the warm handle for [ref] to the screen that opens it, once. */
  fun take(ref: ThreadRef): ThreadHandle? = held?.handle?.takeIf { it.ref == ref }?.also { held = null }

  fun clear() {
    held?.handle?.close()
    held = null
  }

  override fun onRemembered() = Unit

  override fun onForgotten() = clear()

  override fun onAbandoned() = clear()
}
