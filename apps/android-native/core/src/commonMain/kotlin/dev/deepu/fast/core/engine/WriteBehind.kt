package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.persist.CacheChange
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * When one thread's base goes to the cache. The cache gets a whole base, with its paint, at three
 * moments only: when the thread goes quiet with no run executing, when it leaves memory and when the
 * app goes to the background. It runs inside its thread's owner and never touches SQL: a write is
 * encoded on the decode pool and handed to the engine.
 */
internal class WriteBehind(
  private val thread: ThreadId,
  private val parts: EngineParts,
  private val subscription: Subscription<ThreadState, *>,
  /** Asks for [settled] with the given mark once the quiet stretch has passed. */
  private val settleLater: (mark: Long) -> Unit,
  /** A write left for the cache with [bytes] of base, or failed. Called from the decode pool. */
  private val wrote: (bytes: Long, failure: Exception?) -> Unit,
) {
  private var mark = 0L
  private var unwritten = false
  private var encoding = false
  private var settling = false
  private var handoff: Job? = null

  /** What is held changed in a way the cache should learn. */
  fun moved() {
    mark++
    unwritten = true
    settle()
  }

  /** What is held did not change, but it may be storable now. */
  fun retry() {
    if (unwritten) settle()
  }

  /** The newest write never reached disk. */
  fun lost() {
    unwritten = true
  }

  /** Nothing held is worth a write any more, as after a deletion. */
  fun dropped() {
    unwritten = false
  }

  fun settled(at: Long) {
    settling = false
    if (!unwritten) return
    if (at != mark) {
      settle()
      return
    }
    val state = subscription.state ?: return
    if (state.runs.any { it.status.isExecuting }) return
    write(alone = true)
  }

  fun flush() {
    if (unwritten) write(alone = true)
  }

  /** The last write of an owner that is leaving. [stored] completes once it and any write before it are on their way to the cache, or at once when there is nothing to write. */
  fun last(stored: CompletableDeferred<Unit>?) {
    if (unwritten) write(alone = false)
    val pending = handoff
    if (pending == null) stored?.complete(Unit) else pending.invokeOnCompletion { stored?.complete(Unit) }
  }

  /** An encoding ended. True when what it wrote is still what is held. */
  fun encoded(failure: Exception?): Boolean {
    encoding = false
    if (unwritten) settle()
    return failure == null && !unwritten
  }

  private fun settle() {
    if (settling) return
    settling = true
    settleLater(mark)
  }

  private fun write(alone: Boolean) {
    val state = subscription.state ?: return
    if ((alone && encoding) || !subscription.isStorable || !state.cursor.isKnown) return
    val basis = subscription.basis() ?: return
    unwritten = false
    encoding = true
    val revision = parts.storage.cacheRevisions.next()
    handoff = parts.decodeScope.launch {
      var bytes = 0L
      var failure: Exception? = null
      try {
        val resume = ModelBlobs.thread.encode(state)
        val change = CacheChange.ThreadBase(parts.owner, thread, revision, ModelBlobs.basis.encode(basis), state.cursor.value, ModelBlobs.thread.encode(Residency.paintTail(state)), resume)
        bytes = resume.size.toLong()
        parts.toEngine(EngineMessage.Write(change, state.cursor))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failed: Exception) {
        failure = failed
      }
      wrote(bytes, failure)
    }
  }
}

internal enum class Unwritten {
  Store,
  Drop,
}
