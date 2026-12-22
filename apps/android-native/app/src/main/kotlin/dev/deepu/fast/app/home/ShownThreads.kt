package dev.deepu.fast.app.home

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.deepu.fast.core.present.ThreadListModel
import kotlinx.coroutines.flow.StateFlow

/** The list on screen. It stands still while any row is held, by a finger or while it closes, and then takes everything that came meanwhile at once. */
@Stable
class ShownThreads(private val live: StateFlow<ThreadListModel>) {
  var model by mutableStateOf(live.value)
    private set

  private val holders = HashSet<Any>()
  private val whenFree = ArrayList<() -> Unit>()

  suspend fun follow(): Nothing = live.collect { if (holders.isEmpty()) model = it }

  fun hold(holder: Any) {
    holders += holder
  }

  /** [reset] runs together with the new list, so a closed row never opens again in the old one. */
  fun release(holder: Any, reset: () -> Unit) {
    if (!holders.remove(holder)) return reset()
    whenFree += reset
    if (holders.isNotEmpty()) return
    model = live.value
    whenFree.forEach { it() }
    whenFree.clear()
  }
}
