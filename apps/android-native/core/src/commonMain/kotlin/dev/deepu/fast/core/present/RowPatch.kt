package dev.deepu.fast.core.present

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadSummary

/**
 * What a thread action does to its row until the host's own state shows it. [sequence] is null
 * until the host accepts the command; from then on the patch shows only while the shell has not
 * reached it, so the row never flickers back when the truth lands.
 */
internal class RowPatch(val thread: ThreadId, val effect: RowEffect, val sequence: Seq?) {
  fun shownAt(cursor: Seq): Boolean = sequence == null || sequence > cursor

  val accepted: Boolean
    get() = sequence != null

  fun accepted(at: Seq): RowPatch = RowPatch(thread, effect, at)
}

internal sealed interface RowEffect {
  data object Hide : RowEffect

  class Title(val title: String) : RowEffect

  /** The row as the action will make it, for a thread the shell does not hold yet. */
  class Show(val summary: ThreadSummary) : RowEffect
}
