package dev.deepu.fast.app.home

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import kotlinx.coroutines.flow.StateFlow

/** A row that keeps the list still. */
fun interface RowHolder {
  /** The screen is out of sight, so whatever the row was doing is over. */
  fun letGo()
}

/** The list on screen. It stands still while any row is held, by a finger or while it closes, and then takes everything that came meanwhile at once. */
@Stable
class ShownThreads(private val live: StateFlow<ThreadListModel>) {
  var model by mutableStateOf(live.value)
    private set

  private val holders = HashSet<RowHolder>()
  private val whenFree = ArrayList<() -> Unit>()

  suspend fun follow(): Nothing =
    try {
      live.collect { if (holders.isEmpty()) model = it }
    } finally {
      holders.toList().forEach(RowHolder::letGo)
    }

  fun catchUp() {
    if (holders.isEmpty()) model = live.value
  }

  /** False when the list stands still and [row] changed behind it. */
  fun isCurrent(row: ThreadListRow): Boolean = holders.isEmpty() || live.value.rowOf(row.ref) == row

  fun hold(holder: RowHolder) {
    holders += holder
  }

  /** [reset] runs together with the new list, so a closed row never opens again in the old one. */
  fun release(holder: RowHolder, reset: () -> Unit) {
    if (!holders.remove(holder)) return reset()
    whenFree += reset
    if (holders.isNotEmpty()) return
    model = live.value
    whenFree.forEach { it() }
    whenFree.clear()
  }
}
