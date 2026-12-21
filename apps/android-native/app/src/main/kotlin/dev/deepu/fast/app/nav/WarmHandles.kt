package dev.deepu.fast.app.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle

class Press internal constructor()

@Stable
class WarmHandles(private val core: T3Core) : RememberObserver {
  private class Held(val press: Press, val handle: ThreadHandle)

  private var held: Held? = null

  fun touchDown(ref: ThreadRef) {
    core.prefetch(ref)
  }

  fun cancelTouch(ref: ThreadRef) {
    core.cancelPrefetch(ref)
  }

  fun press(ref: ThreadRef): Press {
    val press = Press()
    val kept = held?.handle?.takeIf { it.ref == ref }
    if (kept == null) held?.handle?.close()
    held = Held(press, kept ?: core.thread(ref))
    return press
  }

  fun cancel(press: Press) {
    if (held?.press === press) clear()
  }

  fun held(ref: ThreadRef): ThreadHandle? = held?.handle?.takeIf { it.ref == ref }

  fun take(ref: ThreadRef): ThreadHandle? = held?.handle?.takeIf { it.ref == ref }?.also { held = null }

  fun clear() {
    held?.handle?.close()
    held = null
  }

  override fun onRemembered() = Unit

  override fun onForgotten() = clear()

  override fun onAbandoned() = clear()
}

@Composable
@NonRestartableComposable
fun ReleaseWarmOnRouteChange(warm: WarmHandles, top: String) {
  LaunchedEffect(top) { warm.clear() }
}
