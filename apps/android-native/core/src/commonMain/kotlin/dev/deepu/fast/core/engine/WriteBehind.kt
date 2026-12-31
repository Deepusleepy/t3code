package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.persist.CacheChange
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class WriteBehind(
  private val thread: ThreadId,
  private val parts: EngineParts,
  private val subscription: Subscription<ThreadState, *>,
  private val settleLater: (mark: Long) -> Unit,
  private val wrote: (bytes: Long, failure: Exception?) -> Unit,
) {
  @Volatile private var retiring = false
  @Volatile private var deferredForScroll = false
  private var finalRevision = 0L
  private var mark = 0L
  private var unwritten = false
  private var flushAsked = false
  private var encoding = false
  private var settling = false
  private var handoff: Job? = null

  val isDeferredForScroll: Boolean
    get() = deferredForScroll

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
  fun dropped(keepFlush: Boolean = false) {
    unwritten = false
    if (!keepFlush) flushAsked = false
    deferredForScroll = false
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
    if (parts.scrollActive()) {
      deferredForScroll = true
      if (parts.scrollActive()) return
    }
    deferredForScroll = false
    write(alone = true)
  }

  fun scrollIdle() {
    if (!deferredForScroll || parts.scrollActive()) return
    deferredForScroll = false
    if (!unwritten) return
    val state = subscription.state ?: return
    if (state.runs.any { it.status.isExecuting }) return
    write(alone = true)
  }

  fun retire() {
    retiring = true
    finalRevision = parts.storage.cacheRevisions.next()
  }

  fun requestFlush() {
    flushAsked = true
  }

  fun flush() {
    if (!flushAsked) return
    if (unwritten) write(alone = true) else flushAsked = false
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
    val revision = if (alone || !retiring) parts.storage.cacheRevisions.next() else finalRevision
    if (alone && retiring) return
    unwritten = false
    flushAsked = false
    deferredForScroll = false
    encoding = true
    handoff = parts.decodeScope.launch {
      var bytes = 0L
      var failure: Exception? = null
      try {
        val resume = ModelBlobs.thread.encode(state)
        val newest = Residency.paintTail(state).takeIf { it !== state }?.let(ModelBlobs.thread::encode)
        val paint = newest?.takeIf { it.size < resume.size / 2 }
        val change = CacheChange.ThreadBase(parts.owner, thread, revision, ModelBlobs.basis.encode(basis), state.cursor.value, paint, resume, basis.eventLogId)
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
