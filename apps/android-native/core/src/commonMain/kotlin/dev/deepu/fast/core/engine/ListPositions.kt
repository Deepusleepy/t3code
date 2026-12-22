package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellStreamValue

/** What one delivery of the list stream said about how far threads have come. */
internal class ListMoves private constructor(
  val restartedAt: Seq,
  /** The snapshot ends before what the list already held, so the host was restored from an older copy. */
  val wentBack: Boolean,
  val threads: Map<ThreadId, Seq>,
) {
  companion object {
    fun of(values: List<ShellStreamValue>, held: Seq): ListMoves? {
      var restartedAt = Seq.None
      val threads = HashMap<ThreadId, Seq>()
      for (index in values.indices) {
        when (val value = values[index]) {
          is ShellStreamValue.Snapshot -> {
            restartedAt = value.sequence
            threads.clear()
          }
          is ShellStreamValue.ThreadUpdated -> threads[value.thread.id] = value.sequence
          is ShellStreamValue.ThreadPatched -> threads[value.threadId] = value.sequence
          else -> Unit
        }
      }
      return if (restartedAt.isKnown || threads.isNotEmpty()) ListMoves(restartedAt, restartedAt.isKnown && restartedAt < held, threads) else null
    }
  }
}

/** The newest event of each thread the list has told of. A list snapshot names no thread, so after one a thread is only known to be no further than the snapshot. */
internal class ListPositions {
  private val moved = HashMap<ThreadId, Seq>()
  private var base = Seq.None

  fun apply(moves: ListMoves) {
    if (moves.restartedAt.isKnown) {
      moved.clear()
      base = moves.restartedAt
    }
    for ((thread, at) in moves.threads) if (at > named(thread)) moved[thread] = at
  }

  fun startAt(cursor: Seq) {
    if (!base.isKnown) base = cursor
  }

  fun named(thread: ThreadId): Seq = moved[thread] ?: Seq.None

  fun atMost(thread: ThreadId): Seq = moved[thread] ?: base
}
