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
internal class ShellOwner(parts: EngineParts) : StreamActor<ShellState, ShellStreamValue>(ShellSpec, parts) {
  private data object LoadPaint

  private class PaintLoaded(val paint: ShellState?)

  private data object Flush

  private data object WriteFailed

  private class Close(val stored: CompletableDeferred<Unit>)

  private val published = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused)))
  val view: StateFlow<ShellView> = published.asStateFlow()

  private var revision = 0L
  private var paint: ShellState? = null
  private var changed = false
  private var unwritten = false
  private var replaced = false

  fun loadPaint() {
    post(LoadPaint)
  }

  fun flush() {
    post(Flush)
  }

  fun writeFailed() {
    post(WriteFailed)
  }

  /** Stops the stream and ends the owner. [stored] completes once the last paint is on its way to the cache. */
  fun close(stored: CompletableDeferred<Unit>) {
    if (!post(Close(stored))) stored.complete(Unit)
  }

  override suspend fun receive(message: Any) {
    when (message) {
      LoadPaint -> readPaint()
      is PaintLoaded -> if (message.paint != null && subscription.state == null) {
        paint = message.paint
        changed = true
      }
      Flush -> write(null)
      WriteFailed -> unwritten = true
      is Close -> {
        dropStream()
        write(message.stored)
        stop()
      }
    }
  }

  override fun turnEnded(changes: Int) {
    if (changes and (Change.CONTENT or Change.REPLACED) != 0) {
      paint = null
      unwritten = true
      if (changes and Change.REPLACED != 0) replaced = true
    }
    if (replaced && changes and Change.COMPLETED != 0) {
      replaced = false
      write(null)
    }
    if (changes == 0 && !changed) return
    changed = false
    val live = subscription.state
    published.value = ShellView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness)
  }

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) = error("the shell has no stored base")

  private fun readPaint() {
    parts.decodeScope.launch {
      val stored =
        try {
          parts.storage.cache.shellPaint(parts.owner)?.let(ModelBlobs.shell::decode)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (unreadable: BlobFormatException) {
          null
        } catch (failed: Exception) {
          parts.onError(failed)
          null
        }
      post(PaintLoaded(stored))
    }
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
