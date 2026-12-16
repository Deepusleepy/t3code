package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.StoredShell
import dev.deepu.fast.core.present.Revisions
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListPresenter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface ShellMessage {
  /** The list's row, read first at the engine's start: null when there is none, [failure] when it could not be read. */
  class StoredLoaded(val row: StoredShell?, val failure: Exception?) : ShellMessage

  class BaseLoaded(val attempt: Long, val gen: Long) : ShellMessage

  data object Flush : ShellMessage

  data object WriteLost : ShellMessage

  class Close(val stored: CompletableDeferred<Unit>, val unwritten: Unwritten) : ShellMessage

  class Receipts(val receipts: Collection<Receipt>) : ShellMessage

  class Flip(val atMs: Long) : ShellMessage
}

/**
 * The thread list of one environment. A cold start shows the stored list at once and resumes from it
 * by sequence when it is a resume base; the host's proof makes it state. The row is written behind:
 * once per catch-up that changed it, with a basis only while the list is a complete base from a
 * known host. It never touches a thread.
 */
internal class ShellOwner(parts: EngineParts, label: String?) : StreamActor<ShellState, ShellStreamValue, ShellMessage>(ShellSpec, parts) {
  private val published = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused)))
  val view: StateFlow<ShellView> = published.asStateFlow()

  private val lister = ThreadListPresenter(parts.owner.env, label)
  private val lists = MutableStateFlow(ThreadListModel(Revisions.next(), emptyList()))

  /** This environment's rows, published in the turn that changed them. A snoozed thread wakes on its own timer. */
  val list: StateFlow<ThreadListModel> = lists.asStateFlow()
  private var receipts: Collection<Receipt> = emptyList()
  private var flip: Job? = null
  private var flipAtMs: Long? = null

  /** Completes at the end of the turn that handled the stored row, after that turn's publication; also when that handler failed and when the owner closes. */
  val firstListPaint: Deferred<Unit>
    get() = firstPaint

  private val firstPaint = CompletableDeferred<Unit>()
  private var revision = 0L
  private var storedHandled = false
  private var paintHandled = false
  private var paint: ShellState? = null
  private var stored: StoredBase<ShellState>? = null
  private var changed = false
  private var unwritten = false
  private var rowHasBasis = false
  private var rowCursor = Seq.None
  private var handoff: Job? = null
  private var flushAsked = false

  override val holdsAttach: Boolean
    get() = !storedHandled

  fun storedLoaded(row: StoredShell?, failure: Exception?) {
    post(ShellMessage.StoredLoaded(row, failure))
  }

  fun storedLoadedOffMain(row: StoredShell?, failure: Exception?) {
    deliverOffMain(ShellMessage.StoredLoaded(row, failure))
  }

  fun flush() {
    post(ShellMessage.Flush)
  }

  /** The row may no longer hold what was last written: evicted, unreadable, or its write failed. */
  fun writeLost() {
    post(ShellMessage.WriteLost)
  }

  fun receipts(receipts: Collection<Receipt>) {
    post(ShellMessage.Receipts(receipts))
  }

  /** Stops the stream and ends the owner. [stored] completes once the last write is on its way to the cache, or at once when it is dropped. */
  fun close(stored: CompletableDeferred<Unit>, unwritten: Unwritten) {
    post(ShellMessage.Close(stored, unwritten))
  }

  override fun receive(message: ShellMessage) {
    when (message) {
      is ShellMessage.StoredLoaded -> storedLoaded(message)
      is ShellMessage.BaseLoaded -> subscription.baseLoaded(message.attempt, message.gen, stored, if (stored == null) BaseMismatch.Absent else null)
      ShellMessage.Flush -> flushAsked = true
      is ShellMessage.Receipts -> {
        receipts = message.receipts
        presentList()
      }
      is ShellMessage.Flip ->
        if (message.atMs == flipAtMs) {
          flipAtMs = null
          presentList()
        }
      ShellMessage.WriteLost -> {
        unwritten = true
        rowHasBasis = false
        rowCursor = Seq.None
      }
      is ShellMessage.Close -> endAfterTurn(message)
    }
  }

  override fun finish(message: ShellMessage) {
    if (message !is ShellMessage.Close) return
    dropStream()
    when (message.unwritten) {
      Unwritten.Store -> {
        if (isDue()) write()
        val pending = handoff
        if (pending == null) message.stored.complete(Unit) else pending.invokeOnCompletion { message.stored.complete(Unit) }
      }
      Unwritten.Drop -> message.stored.complete(Unit)
    }
    firstPaint.complete(Unit)
  }

  override fun undelivered(message: ShellMessage, cause: Throwable?) {
    if (message is ShellMessage.Close) {
      message.stored.complete(Unit)
      firstPaint.complete(Unit)
    }
  }

  private fun storedLoaded(message: ShellMessage.StoredLoaded) {
    if (storedHandled) return
    storedHandled = true
    paintHandled = true
    try {
      message.failure?.let { if (it !is BlobFormatException) parts.onError(it) }
      val row = message.row
      if (row != null && !subscription.isGone && subscription.state == null) restore(row)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      if (failure !is BlobFormatException) parts.onError(failure)
      paint = null
      stored = null
      unwritten = true
    } finally {
      releaseAttach()
    }
  }

  private fun restore(row: StoredShell) {
    val state = ModelBlobs.shell.decode(row.state)
    val basis = row.basis?.let(ModelBlobs.basis::decode)
    paint = state
    changed = true
    rowHasBasis = basis != null
    rowCursor = state.cursor
    if (basis == null) return
    stored = StoredBase(basis, state)
    if (basis.mismatch(parts.owner, parts.forms.requested(ShellSpec.stream), ShellSpec.schema, parts.nowMs()) == null) subscription.durable(state.cursor)
  }

  override fun turnEnded(changes: Changes, inPlace: Boolean) {
    if (changes.any(Changes.Cleared)) {
      paint = null
      stored = null
      unwritten = false
      rowHasBasis = false
      rowCursor = Seq.None
      parts.toEngine(EngineMessage.Write(CacheChange.ShellGone(parts.owner, parts.storage.cacheRevisions.next()), Seq.None))
    }
    val live = subscription.state
    if (live != null) {
      stored = null
      paint = null
      if (changes.any(Changes.Content)) unwritten = true
      if (changes.any(Changes.Completed) && live.cursor > rowCursor) unwritten = true
      if (changes.any(Changes.Completed + Changes.Basis)) writeOnCatchUp()
    } else if (rowHasBasis && changes.any(Changes.Basis)) {
      stored = null
      paint?.let { store(it, null) }
    }
    var publishedNow = false
    if (!changes.isEmpty || changed) {
      changed = false
      published.value = ShellView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness)
      presentList()
      publishedNow = true
    }
    if (paintHandled) {
      paintHandled = false
      firstPaint.complete(Unit)
    }
    if (publishedNow) parts.toEngine(EngineMessage.ShellPublished)
    if (flushAsked) {
      flushAsked = false
      if (isDue()) write()
    }
  }

  private fun presentList() {
    val rows = lister.present(published.value.state, receipts, parts.nowMs())
    if (rows !== lists.value.rows) lists.value = ThreadListModel(Revisions.next(), rows)
    val at = lister.nextFlipAtMs
    if (at == flipAtMs) return
    flip?.cancel()
    flipAtMs = at
    flip = at?.let { postLater(maxOf(0L, it - parts.nowMs()), ShellMessage.Flip(it)) }
  }

  private fun writeOnCatchUp() {
    when {
      subscription.isStorable -> if (unwritten || !rowHasBasis) write()
      subscription.isAwaitingIdentity -> Unit
      unwritten || rowHasBasis -> write()
    }
  }

  private fun isDue(): Boolean = subscription.state != null && (unwritten || (subscription.isStorable && !rowHasBasis))

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
    post(ShellMessage.BaseLoaded(attempt, baseGen))
  }

  private fun write() {
    val state = subscription.state ?: return
    store(state, subscription.basis()?.takeIf { subscription.isStorable })
  }

  private fun store(state: ShellState, basis: CacheBasis?) {
    unwritten = false
    rowHasBasis = basis != null
    rowCursor = state.cursor
    val revision = parts.storage.cacheRevisions.next()
    handoff = parts.decodeScope.launch {
      try {
        parts.toEngine(EngineMessage.Write(CacheChange.Shell(parts.owner, revision, basis?.let(ModelBlobs.basis::encode), ModelBlobs.shell.encode(state)), Seq.None))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failed: Exception) {
        parts.faults.report(StreamKey.Shell, StreamFault.StoreFailed(failed.toString()))
      }
    }
  }
}
