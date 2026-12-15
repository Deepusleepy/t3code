package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.reduce.Rejection
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.wire.ThreadStreamCodec
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface ThreadMessage {
  data object Opened : ThreadMessage

  /** This grant was refused the thread earlier. It is not asked for again. */
  data object Refused : ThreadMessage

  class PaintLoaded(val paint: ThreadState?) : ThreadMessage

  class BaseLoaded(val attempt: Long, val gen: Long, val base: StoredBase<ThreadState>?, val failure: BaseMismatch?, val bytes: Long) : ThreadMessage

  class Submit(val intent: ThreadIntent, val reply: CompletableDeferred<IntentResult>) : ThreadMessage

  data object LoadOlder : ThreadMessage

  class FillLoaded(val gen: Long, val cursor: String, val page: HistoryPage, val chars: Int) : ThreadMessage

  class FillFailed(val gen: Long, val cursor: String, val reason: String, val form: OptIn?) : ThreadMessage

  class Settled(val mark: Long) : ThreadMessage

  class Encoded(val bytes: Long, val failure: Exception?) : ThreadMessage

  data object Flush : ThreadMessage

  data object WriteLost : ThreadMessage

  class Trim(val targetBytes: Long) : ThreadMessage

  class Receipts(val receipts: Map<OperationId, Receipt>) : ThreadMessage

  class Retire(val stored: CompletableDeferred<Unit>?) : ThreadMessage
}

/**
 * One resident thread. It holds the thread's stream, its paint, its fills, the checks between a tap
 * and the outbox, and its size. Per token it reduces and publishes; it never walks the thread, never
 * touches SQL and never waits: a tap is checked and handed to the outbox in one turn, and the
 * outbox answers the caller when storage has.
 */
@kotlin.OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class ThreadOwner(val thread: ThreadId, parts: EngineParts, private val outbox: Outbox) :
  StreamActor<ThreadState, ThreadStreamValue, ThreadMessage>(ThreadSpec(thread), parts) {
  private val leases = AtomicInt(0)
  private val published = MutableStateFlow(ThreadView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused), emptyMap(), Subscription.NO_SESSION))
  val view: StateFlow<ThreadView> = published.asStateFlow()

  private val controls = ControlFollowUp(thread)
  private val writes = WriteBehind(thread, parts, subscription, { mark -> postLater(parts.bounds.settleMs, ThreadMessage.Settled(mark)) }) { bytes, failure -> post(ThreadMessage.Encoded(bytes, failure)) }
  private var revision = 0L
  private var paint: ThreadState? = null
  private var paintAsked = false
  private var changed = false
  private var fillCursor: String? = null
  private var fillGen = 0L
  private var turnChars = 0L
  private var approxBytes = 0L
  private var reportedBytes = 0L
  private var loadedBytes = 0L
  private var awaitingEcho: List<String> = emptyList()

  val isLeased: Boolean
    get() = leases.load() > 0

  /** Takes a lease unless the engine already let the thread go. */
  fun tryLease(): Boolean {
    while (true) {
      val held = leases.load()
      if (held < 0) return false
      if (leases.compareAndSet(held, held + 1)) return true
    }
  }

  fun unlease() {
    leases.fetchAndDecrement()
  }

  /** Marks the thread as gone, unless a lease arrived first. */
  fun tryRetire(): Boolean = leases.compareAndSet(0, RETIRED)

  fun opened() {
    post(ThreadMessage.Opened)
  }

  fun refused() {
    post(ThreadMessage.Refused)
  }

  /** Answers once the intent was refused, or once the outbox took it and storage answered. A thread that already left memory is not known to be current, and says so. */
  suspend fun submit(intent: ThreadIntent): IntentResult {
    val reply = CompletableDeferred<IntentResult>()
    post(ThreadMessage.Submit(intent, reply))
    return reply.await()
  }

  fun loadOlder() {
    post(ThreadMessage.LoadOlder)
  }

  fun flush() {
    post(ThreadMessage.Flush)
  }

  fun writeLost() {
    post(ThreadMessage.WriteLost)
  }

  fun trim(targetBytes: Long) {
    post(ThreadMessage.Trim(targetBytes))
  }

  fun receipts(receipts: Map<OperationId, Receipt>) {
    post(ThreadMessage.Receipts(receipts))
  }

  /** Stops the stream, writes what is unwritten and ends the owner. [stored] completes once that write is on its way to the cache. */
  fun retire(stored: CompletableDeferred<Unit>?) {
    post(ThreadMessage.Retire(stored))
  }

  override fun receive(message: ThreadMessage) {
    when (message) {
      ThreadMessage.Opened -> {
        subscription.renew()
        loadPaint()
      }
      ThreadMessage.Refused -> subscription.forbidden()
      is ThreadMessage.PaintLoaded -> showPaint(message.paint)
      is ThreadMessage.BaseLoaded -> {
        if (message.failure == BaseMismatch.Unreadable || message.failure == BaseMismatch.Resource) parts.toEngine(EngineMessage.BaseUnusable(thread))
        loadedBytes = message.bytes
        subscription.baseLoaded(message.attempt, message.gen, message.base, message.failure)
      }
      is ThreadMessage.Submit -> submit(message.intent, message.reply)
      ThreadMessage.LoadOlder -> loadOlder(subscription.state)
      is ThreadMessage.FillLoaded -> fillLoaded(message)
      is ThreadMessage.FillFailed -> fillFailed(message)
      is ThreadMessage.Settled -> writes.settled(message.mark)
      is ThreadMessage.Encoded -> encoded(message)
      ThreadMessage.Flush -> writes.flush()
      ThreadMessage.WriteLost -> writes.lost()
      is ThreadMessage.Trim -> trim(message.targetBytes, subscription.state)
      is ThreadMessage.Receipts -> followReceipts(message.receipts)
      is ThreadMessage.Retire -> {
        dropStream()
        writes.last(message.stored)
        stop()
      }
    }
  }

  override fun undelivered(message: ThreadMessage, cause: Throwable?) {
    when (message) {
      is ThreadMessage.Submit -> if (cause == null) message.reply.complete(IntentResult.Refused(IntentRefusal.NotCurrent)) else message.reply.completeExceptionally(cause)
      is ThreadMessage.Retire -> message.stored?.complete(Unit)
      else -> Unit
    }
  }

  override fun received(chars: Int) {
    turnChars += chars
  }

  override fun turnEnded(changes: Changes) {
    if (changes.any(Changes.Terminal)) {
      paint = null
      writes.dropped()
      parts.toEngine(EngineMessage.Write(CacheChange.ThreadDeleted(parts.owner, thread, parts.storage.cacheRevisions.next()), Seq.None))
    }
    if (changes.any(Changes.Cleared)) {
      paint = null
      writes.dropped()
      measured(0)
      parts.toEngine(EngineMessage.Forbidden(thread))
    }
    if (changes.any(Changes.Content + Changes.Restored)) paint = null
    if (changes.any(Changes.Restored)) measured(loadedBytes * HEAP_PER_BLOB_BYTE)
    if (changes.any(Changes.Content)) {
      if (changes.any(Changes.Replaced)) measured(turnChars * HEAP_PER_WIRE_CHAR) else grew(turnChars * HEAP_PER_WIRE_CHAR)
      if (awaitingEcho.isNotEmpty()) checkEchoes()
    }
    if (changes.any(Changes.Content + Changes.Amended)) writes.moved() else if (changes.any(Changes.Completed + Changes.Basis)) writes.retry()
    turnChars = 0
    val current = subscription.freshness == Freshness.Current
    if (current && !controls.isEmpty && controls.resolve(subscription.state, subscription.completions, outbox::superseded)) changed = true
    if (changes.isEmpty && !changed) return
    changed = false
    val live = subscription.state
    published.value = ThreadView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness, controls.outcomes, subscription.currentOn)
    if (changes.any(Changes.Freshness + Changes.Terminal + Changes.Cleared) && subscription.freshness != Freshness.Syncing) outbox.recheck()
  }

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
    reads.launch {
      var base: StoredBase<ThreadState>? = null
      var failure: BaseMismatch? = null
      var bytes = 0L
      try {
        val stored = parts.storage.cache.resumeBase(parts.owner, thread)
        if (stored == null) {
          failure = BaseMismatch.Absent
        } else {
          bytes = stored.resume.size.toLong()
          val state = ModelBlobs.thread.decode(stored.resume)
          if (state.meta.id == thread) base = StoredBase(ModelBlobs.basis.decode(stored.basis), state) else failure = BaseMismatch.Resource
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (unreadable: BlobFormatException) {
        failure = BaseMismatch.Unreadable
      } catch (failed: Exception) {
        parts.onError(failed)
        failure = BaseMismatch.Absent
      }
      post(ThreadMessage.BaseLoaded(attempt, baseGen, base, failure, bytes))
    }
  }

  private fun showPaint(stored: ThreadState?) {
    val freshness = subscription.freshness
    if (stored == null || stored.meta.id != thread || subscription.state != null || freshness == Freshness.Deleted || freshness == Freshness.Forbidden) return
    paint = stored
    changed = true
  }

  private fun loadPaint() {
    if (paintAsked || subscription.state != null) return
    paintAsked = true
    reads.launch {
      val stored =
        try {
          parts.storage.cache.paint(parts.owner, thread, ModelBlobs.thread)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failed: Exception) {
          parts.onError(failed)
          null
        }
      post(ThreadMessage.PaintLoaded(stored))
    }
  }

  private fun submit(intent: ThreadIntent, reply: CompletableDeferred<IntentResult>) {
    val state = subscription.state
    val freshness = subscription.freshness
    val refusal = ThreadIntents.refusal(intent, state, freshness)
    if (refusal != null) {
      reply.complete(IntentResult.Refused(refusal))
      return
    }
    when (intent) {
      is ThreadIntent.Send -> outbox.send(MessageCommand(thread, intent.text, intent.attachments, intent.mode), intent.draftRevision).answer(reply, IntentResult::Sent)
      is ThreadIntent.Retry -> retry(intent.operation, state, freshness, reply)
      else -> outbox.control(checkNotNull(ThreadIntents.command(intent, thread)), ThreadIntents.shown(intent), subscription.currentOn).answer(reply, IntentResult::Issued)
    }
  }

  private fun retry(operation: OperationId, state: ThreadState?, freshness: Freshness, reply: CompletableDeferred<IntentResult>) {
    val receipt = outbox.receipts.value[operation]
    if (receipt == null || receipt.thread != thread) {
      reply.complete(IntentResult.Refused(IntentRefusal.UnknownOperation))
      return
    }
    val kind = receipt.kind
    val refusal = if (kind is OperationKind.Control) ThreadIntents.refusal(kind.command, kind.shown, state, freshness) else null
    if (refusal != null) {
      reply.complete(IntentResult.Refused(refusal))
      return
    }
    outbox.retry(operation, thread, subscription.currentOn).answer(reply, IntentResult::Retried)
  }

  /** The outbox answers when storage has, on whatever thread that is, and the caller hears it there: the owner never waits for it. */
  private fun <T> Deferred<T>.answer(reply: CompletableDeferred<IntentResult>, result: (T) -> IntentResult) {
    invokeOnCompletion { failure -> if (failure == null) reply.complete(result(getCompleted())) else reply.completeExceptionally(failure) }
  }

  private fun followReceipts(receipts: Map<OperationId, Receipt>) {
    var waiting: ArrayList<String>? = null
    for (receipt in receipts.values) {
      val kind = receipt.kind
      if (receipt.thread != thread || kind !is OperationKind.Message || receipt.status == ReceiptStatus.Echoed) continue
      (waiting ?: ArrayList<String>().also { waiting = it }).add(kind.messageId)
    }
    awaitingEcho = waiting ?: emptyList()
    if (awaitingEcho.isNotEmpty()) checkEchoes()
    val before = controls.outcomes
    if (controls.receipts(receipts, subscription.completions)) subscription.refresh()
    if (controls.outcomes !== before) changed = true
  }

  private fun checkEchoes() {
    val state = subscription.state ?: return
    var left: ArrayList<String>? = null
    for (messageId in awaitingEcho) {
      if (messageId in state.messages) outbox.echoed(thread, messageId) else (left ?: ArrayList<String>().also { left = it }).add(messageId)
    }
    awaitingEcho = left ?: emptyList()
  }

  private fun loadOlder(state: ThreadState?) {
    val cursor = state?.timeline?.olderCursor ?: return
    val gen = subscription.baseGen
    if (fillCursor == cursor && fillGen == gen) return
    if (!subscription.amend(gen, state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Loading)), Changes.Marked)) return
    fillCursor = cursor
    fillGen = gen
    val forms = parts.forms.requested(OptInStream.Thread)
    reads.launch {
      val message =
        try {
          val body = parts.fills.history(thread, cursor, forms)
          ThreadMessage.FillLoaded(gen, cursor, ThreadStreamCodec(thread).decodeHistoryPage(body), body.length)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (fault: WireFault) {
          ThreadMessage.FillFailed(gen, cursor, fault.message ?: "unreadable history page", fault.form)
        } catch (failed: Exception) {
          ThreadMessage.FillFailed(gen, cursor, failed.message ?: "history fill failed", null)
        }
      post(message)
    }
  }

  /** The state a reply to the fill at [cursor] may still change, or null when the thread moved on from the base it was asked under. */
  private fun awaitedFill(gen: Long, cursor: String): ThreadState? {
    val asked = fillCursor == cursor && fillGen == gen
    if (asked) fillCursor = null
    val state = subscription.state
    if (!asked || state == null || gen != subscription.baseGen || state.timeline.olderCursor != cursor) {
      report(StreamFault.StaleFill(cursor))
      return null
    }
    return state
  }

  private fun fillLoaded(reply: ThreadMessage.FillLoaded) {
    val state = awaitedFill(reply.gen, reply.cursor) ?: return
    when (val merged = ThreadReducer.mergeHistory(state, reply.page, reply.cursor)) {
      is ThreadReduction.Applied -> if (subscription.amend(reply.gen, Residency.pinUnreplayable(merged.state, reply.page, reply.cursor), Changes.Amended)) measured(approxBytes + reply.chars * HEAP_PER_WIRE_CHAR)
      ThreadReduction.Unchanged -> fillEnded(reply.gen, state, LoadState.Idle)
      is ThreadReduction.Rejected -> {
        val reason = merged.reason
        if (reason is Rejection.StaleFill) report(StreamFault.StaleFill(reply.cursor)) else report(StreamFault.Rejected(reason.toString(), reason.form))
        fillEnded(reply.gen, state, LoadState.Failed(reason.toString()))
      }
    }
  }

  private fun fillFailed(reply: ThreadMessage.FillFailed) {
    val state = awaitedFill(reply.gen, reply.cursor) ?: return
    report(StreamFault.FillFailed(reply.reason))
    if (reply.form != null && parts.forms.fault(reply.form)) report(StreamFault.FormDisabled(reply.form))
    fillEnded(reply.gen, state, LoadState.Failed(reply.reason))
  }

  private fun fillEnded(gen: Long, state: ThreadState, load: LoadState) {
    subscription.amend(gen, state.copy(timeline = state.timeline.copy(olderLoad = load)), Changes.Marked)
  }

  private fun trim(targetBytes: Long, held: ThreadState?) {
    var state = held ?: return
    var bytes = approxBytes
    while (bytes > targetBytes) {
      val smaller = Residency.dropFarPage(state) ?: break
      bytes = bytes * rows(smaller) / maxOf(rows(state), 1)
      state = smaller
    }
    if (state !== held && subscription.amend(subscription.baseGen, state, Changes.Amended)) measured(bytes)
    if (bytes > targetBytes && Residency.holdsHistory(state)) subscription.rewindow()
  }

  private fun rows(state: ThreadState): Int = state.timeline.pages.sumOf { it.refs.size }

  private fun encoded(result: ThreadMessage.Encoded) {
    if (result.failure != null) report(StreamFault.StoreFailed(result.failure.toString()))
    if (writes.encoded(result.failure)) measured(result.bytes * HEAP_PER_BLOB_BYTE)
  }

  /** The engine hears of a thread's size when it is measured and again whenever it grew by [REPORT_GROWTH_BYTES], so a thread that streams for a long time cannot outgrow the budget unseen. */
  private fun grew(bytes: Long) {
    approxBytes += bytes
    if (approxBytes - reportedBytes >= REPORT_GROWTH_BYTES) measured(approxBytes)
  }

  private fun measured(bytes: Long) {
    approxBytes = bytes
    reportedBytes = bytes
    parts.toEngine(EngineMessage.ModelBytes(thread, bytes))
  }

  private companion object {
    const val RETIRED = -1
    const val REPORT_GROWTH_BYTES = 64L * 1024

    /** A blob byte is roughly two bytes of heap once it is records and strings again; wire text is a little heavier than its blob. */
    const val HEAP_PER_BLOB_BYTE = 2L
    const val HEAP_PER_WIRE_CHAR = 2L
  }
}
