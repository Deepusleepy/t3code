package dev.deepu.fast.core.present

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadSummary

internal class RowPatch(val thread: ThreadId, val effect: RowEffect, val sequence: Seq?) {
  fun shownAt(cursor: Seq): Boolean = sequence == null || sequence > cursor

  val accepted: Boolean
    get() = sequence != null

  fun accepted(at: Seq): RowPatch = RowPatch(thread, effect, at)
}

internal sealed interface RowEffect {
  data object Hide : RowEffect

  class Title(val title: String) : RowEffect

  class Show(val summary: ThreadSummary) : RowEffect
}
