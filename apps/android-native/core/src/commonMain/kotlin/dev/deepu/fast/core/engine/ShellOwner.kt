package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The thread list of one environment. It resumes only from state this process holds; what it stores
 * is paint for the next cold start, written after the first catch-up on a new snapshot, when the app
 * goes to the background and when the engine closes. It never touches a thread.
 */
internal sealed interface ShellMessage {
  data object LoadPaint : ShellMessage

  class PaintLoaded(val paint: ShellState?) : ShellMessage

  data object Flush : ShellMessage

  data object WriteLost : ShellMessage

  class Close(val stored: CompletableDeferred<Unit>, val unwritten: Unwritten) : ShellMessage
}

internal class ShellOwner(parts: EngineParts) : StreamActor<ShellState, ShellStreamValue, ShellMessage>(ShellSpec, parts) {
  private val published = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused)))
  val view: StateFlow<ShellView> = published.asStateFlow()

  private var revision = 0L
  private var paint: ShellState? = null
  private var changed = false
  private var unwritten = false
  private var replaced = false

  fun loadPaint() {
    post(ShellMessage.LoadPaint)
  }

  fun flush() {
    post(ShellMessage.Flush)
  }

  fun writeLost() {
    post(ShellMessage.WriteLost)
  }

  /** Stops the stream and ends the owner. [stored] completes once the last paint is on its way to the cache, or at once when it is dropped. */
  fun close(stored: CompletableDeferred<Unit>, unwritten: Unwritten) {
    post(ShellMessage.Close(stored, unwritten))
  }

  override fun receive(message: ShellMessage) {
    when (message) {
      ShellMessage.LoadPaint -> readPaint()
      is ShellMessage.PaintLoaded -> if (message.paint != null && subscription.state == null) {
        paint = message.paint
        changed = true
      }
      ShellMessage.Flush -> write(null)
      ShellMessage.WriteLost -> unwritten = true
      is ShellMessage.Close -> {
        dropStream()
        when (message.unwritten) {
          Unwritten.Store -> write(message.stored)
          Unwritten.Drop -> message.stored.complete(Unit)
        }
        stop()
      }
    }
  }

  override fun undelivered(message: ShellMessage, cause: Throwable?) {
    if (message is ShellMessage.Close) message.stored.complete(Unit)
  }

  override fun turnEnded(changes: Changes, inPlace: Boolean) {
    if (changes.any(Changes.Content)) {
      paint = null
      unwritten = true
      if (changes.any(Changes.Replaced)) replaced = true
    }
    if (replaced && changes.any(Changes.Completed)) {
      replaced = false
      write(null)
    }
    if (changes.isEmpty && !changed) return
    changed = false
    val live = subscription.state
    published.value = ShellView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness)
  }

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) = error("the shell has no stored base")

  private fun readPaint() =
    fetch({ failure ->
      if (failure !is BlobFormatException) parts.onError(failure)
      ShellMessage.PaintLoaded(null)
    }) {
      ShellMessage.PaintLoaded(parts.storage.cache.shellPaint(parts.owner)?.let(ModelBlobs.shell::decode))
    }

  private fun write(stored: CompletableDeferred<Unit>?) {
    val state = subscription.state
    if (state == null || !unwritten) {
      stored?.complete(Unit)
      return
    }
    unwritten = false
    val revision = parts.storage.cacheRevisions.next()
    parts.decodeScope.launch {
      try {
        parts.toEngine(EngineMessage.Write(CacheChange.ShellPaint(parts.owner, revision, ModelBlobs.shell.encode(state)), Seq.None))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failed: Exception) {
        parts.faults.report(StreamKey.Shell, StreamFault.StoreFailed(failed.toString()))
      } finally {
        stored?.complete(Unit)
      }
    }
  }
}
