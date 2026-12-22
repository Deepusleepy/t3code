package dev.deepu.fast.core.present

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadSummary

/** [marked] shows the row as pending until the host has the change. */
internal class RowPatch(val thread: ThreadId, val effect: RowEffect, val sequence: Seq?, val marked: Boolean = true) {
  fun shownAt(cursor: Seq): Boolean = sequence == null || sequence > cursor

  val accepted: Boolean
    get() = sequence != null

  fun accepted(at: Seq): RowPatch = RowPatch(thread, effect, at, marked)

  fun marked(marked: Boolean): RowPatch = RowPatch(thread, effect, sequence, marked)
}

internal sealed interface RowEffect {
  data object Hide : RowEffect

  class Title(val title: String) : RowEffect

  class Show(val summary: ThreadSummary) : RowEffect

  class Change(val on: (ThreadSummary) -> ThreadSummary) : RowEffect
}

/** [held] as the user's own changes leave it, oldest change first. Null is a thread that is not in the list. */
internal fun List<RowPatch>.over(held: ThreadSummary?): ThreadSummary? =
  fold(held) { row, patch ->
    when (val effect = patch.effect) {
      RowEffect.Hide -> null
      is RowEffect.Show -> row ?: effect.summary
      is RowEffect.Title -> row?.copy(title = effect.title)
      is RowEffect.Change -> row?.let(effect.on)
    }
  }
