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
import dev.deepu.fast.core.outbox.ControlCommand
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One resident thread. It holds the thread's state, its subscription, its fills, the checks between
 * a tap and the outbox, and the schedule of cache writes. Per token it reduces and publishes; it
 * never walks the thread and never touches SQL. The cache gets a whole base, with its paint, at
 * three moments only: when the thread goes quiet with no run executing, when it leaves memory and
 * when the app goes to the background.
 */
@kotlin.OptIn(ExperimentalAtomicApi::class)
internal class ThreadOwner(val thread: ThreadId, parts: EngineParts, private val outbox: Outbox) :
  StreamActor<ThreadState, ThreadStreamValue>(ThreadSpec(thread), parts) {
  private class DurableCursor(val seq: Seq)

  private data object Opened

  private class PaintLoaded(val paint: ThreadState?)

  private class BaseLoaded(val attempt: Long, val gen: Long, val base: StoredBase<ThreadState>?, val failure: BaseMismatch?, val bytes: Long)

  private class Submit(val intent: ThreadIntent, val reply: CompletableDeferred<IntentResult>)

  private data object LoadOlder

  private class FillLoaded(val gen: Long, val cursor: String, val page: HistoryPage, val chars: Int)

  private class FillFailed(val gen: Long, val cursor: String, val reason: String, val form: OptIn?)

  private class SettleTick(val version: Long)

  private class Encoded(val bytes: Long, val failure: Exception?)

  private data object Flush

  private data object WriteFailed

  private class Trim(val targetBytes: Long)

  private class Receipts(val receipts: Map<OperationId, Receipt>)

  private class Retire(val stored: CompletableDeferred<Unit>?)

  private class Issued(val command: ControlCommand, val version: RequestVersion?) {
    var checkAfter = NOT_CHECKING
  }

  private val leases = AtomicInt(0)
  private val published = MutableStateFlow(ThreadView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused), emptyMap()))
  val view: StateFlow<ThreadView> = published.asStateFlow()

  private var revision = 0L
  private var paint: ThreadState? = null
  private var paintAsked = false
  private var changed = false
  private var contentVersion = 0L
  private var dirty = false
  private var encoding = false
  private var settleTimer: Job? = null
  private var fillCursor: String? = null
  private var fillGen = 0L
  private var turnChars = 0L
  private var approxBytes = 0L
  private var loadedBytes = 0L
  private var awaitingEcho: List<String> = emptyList()
  private val issued = LinkedHashMap<OperationId, Issued>()
  private var controls: Map<OperationId, ControlOutcome> = emptyMap()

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

  /** [durable] is the cursor of the base on disk, as the engine's mirror knows it. */
  fun attach(session: SessionPort, epoch: Long, info: ServerInfo?, durable: Seq) {
    post(DurableCursor(durable))
    attach(session, epoch, info)
  }

  fun opened() {
    post(Opened)
  }

  /** A thread that already left memory is not known to be current, and says so. */
  suspend fun submit(intent: ThreadIntent): IntentResult {
    val reply = CompletableDeferred<IntentResult>()
    if (!post(Submit(intent, reply))) return IntentResult.Refused(IntentRefusal.NotCurrent)
    return reply.await()
  }

  fun loadOlder() {
    post(LoadOlder)
  }

  fun flush() {
    post(Flush)
  }

  fun writeFailed() {
    post(WriteFailed)
  }

  fun trim(targetBytes: Long) {
    post(Trim(targetBytes))
  }

  fun receipts(receipts: Map<OperationId, Receipt>) {
    post(Receipts(receipts))
  }

  /** Stops the stream, writes what is unwritten and ends the owner. [stored] completes once that write is on its way to the cache. */
  fun retire(stored: CompletableDeferred<Unit>?) {
    if (!post(Retire(stored))) stored?.complete(Unit)
  }

  override suspend fun receive(message: Any) {
    when (message) {
      is DurableCursor -> if (subscription.state == null) subscription.durable(message.seq)
      Opened -> {
        subscription.renew()
        loadPaint()
      }
      is PaintLoaded -> showPaint(message.paint)
      is BaseLoaded -> {
        if (message.failure == BaseMismatch.Unreadable) parts.toEngine(EngineMessage.BaseUnreadable(thread))
        loadedBytes = message.bytes
        subscription.baseLoaded(message.attempt, message.gen, message.base, message.failure)
      }
      is Submit -> message.reply.complete(submitted(message.intent))
      LoadOlder -> loadOlder(subscription.state)
      is FillLoaded -> fillLoaded(message)
      is FillFailed -> fillFailed(message)
      is SettleTick -> settleTick(message.version)
      is Encoded -> encoded(message)
      Flush -> if (dirty) write(alone = true, stored = null)
      WriteFailed -> dirty = true
      is Trim -> trim(message.targetBytes, subscription.state)
      is Receipts -> followReceipts(message.receipts)
      is Retire -> {
        dropStream()
        if (!dirty || !write(alone = false, stored = message.stored)) message.stored?.complete(Unit)
        stop()
      }
    }
  }

  override fun received(chars: Int) {
    turnChars += chars
  }

  override fun turnEnded(changes: Int) {
    if (changes and Change.TERMINAL != 0) {
      paint = null
      dirty = false
      parts.toEngine(EngineMessage.Write(CacheChange.ThreadDeleted(parts.owner, thread, parts.storage.cacheRevisions.next()), Seq.None))
    }
    if (changes and (Change.CONTENT or Change.REPLACED or Change.RESTORED) != 0) paint = null
    if (changes and Change.RESTORED != 0) measured(loadedBytes * HEAP_PER_BLOB_BYTE)
    if (changes and (Change.CONTENT or Change.REPLACED) != 0) {
      contentVersion++
      dirty = true
      armSettle()
      if (changes and Change.REPLACED != 0) measured(turnChars * HEAP_PER_WIRE_CHAR) else approxBytes += turnChars * HEAP_PER_WIRE_CHAR
      if (awaitingEcho.isNotEmpty()) checkEchoes()
    } else if (dirty && changes and (Change.COMPLETED or Change.BASIS) != 0) {
      armSettle()
    }
    turnChars = 0
    if (issued.isNotEmpty() && resolveControls()) changed = true
    if (changes == 0 && !changed) return
    changed = false
    val live = subscription.state
    published.value = ThreadView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness, controls)
    if (changes and Change.FRESHNESS != 0 && subscription.freshness != Freshness.Syncing) outbox.recheck()
  }

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
    parts.decodeScope.launch {
      var base: StoredBase<ThreadState>? = null
      var failure: BaseMismatch? = null
      var bytes = 0L
      try {
        val stored = parts.storage.cache.resumeBase(parts.owner, thread)
        if (stored == null) {
          failure = BaseMismatch.Absent
        } else {
          bytes = stored.resume.size.toLong()
          base = StoredBase(ModelBlobs.basis.decode(stored.basis), ModelBlobs.thread.decode(stored.resume))
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (unreadable: BlobFormatException) {
        failure = BaseMismatch.Unreadable
      } catch (failed: Exception) {
        parts.onError(failed)
        failure = BaseMismatch.Absent
      }
      post(BaseLoaded(attempt, baseGen, base, failure, bytes))
    }
  }

  /** Paint never replaces anything the host said: live state, a deletion or a refusal all win over a late read. */
  private fun showPaint(stored: ThreadState?) {
    if (stored == null || subscription.state != null || subscription.freshness == Freshness.Deleted || subscription.freshness == Freshness.Forbidden) return
    paint = stored
    changed = true
  }

  private fun loadPaint() {
    if (paintAsked || subscription.state != null) return
    paintAsked = true
    parts.decodeScope.launch {
      val stored =
        try {
          parts.storage.cache.paint(parts.owner, thread, ModelBlobs.thread)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failed: Exception) {
          parts.onError(failed)
          null
        }
      post(PaintLoaded(stored))
    }
  }

  private suspend fun submitted(intent: ThreadIntent): IntentResult {
    val state = subscription.state
    val freshness = subscription.freshness
    ThreadIntents.refusal(intent, state, freshness)?.let { return IntentResult.Refused(it) }
    return when (intent) {
      is ThreadIntent.Send -> IntentResult.Sent(outbox.send(MessageCommand(thread, intent.text, intent.attachments, intent.mode), intent.draftRevision))
      is ThreadIntent.Retry -> {
        val earlier = issued[intent.operation]
        if (earlier != null) {
          ThreadIntents.refusal(earlier.command, earlier.version, state, freshness)?.let { return IntentResult.Refused(it) }
          earlier.checkAfter = NOT_CHECKING
          if (intent.operation in controls) {
            controls = controls - intent.operation
            changed = true
          }
        }
        IntentResult.Retried(outbox.retry(intent.operation))
      }
      else -> {
        val command = checkNotNull(ThreadIntents.command(intent, thread))
        val operation = outbox.control(command)
        if (issued.size >= MAX_ISSUED) issued.remove(issued.keys.first())
        issued[operation] = Issued(command, ThreadIntents.version(intent))
        IntentResult.Issued(operation)
      }
    }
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
    val each = issued.entries.iterator()
    while (each.hasNext()) {
      val (operation, issue) = each.next()
      when (receipts[operation]?.status) {
        null, ReceiptStatus.Accepted, is ReceiptStatus.Rejected -> {
          each.remove()
          if (operation in controls) {
            controls = controls - operation
            changed = true
          }
        }
        ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent ->
          if (issue.checkAfter == NOT_CHECKING) {
            issue.checkAfter = subscription.completions
            controls = controls + (operation to ControlOutcome.Checking)
            changed = true
            subscription.refresh()
          }
        else -> Unit
      }
    }
  }

  /** An unanswered control is judged against a catch-up that finished after its outcome went missing, and judged again whenever the thread moves. */
  private fun resolveControls(): Boolean {
    if (subscription.freshness != Freshness.Current) return false
    var moved = false
    for ((operation, issue) in issued) {
      if (issue.checkAfter == NOT_CHECKING || subscription.completions <= issue.checkAfter) continue
      val outcome = if (ThreadIntents.refusal(issue.command, issue.version, subscription.state, Freshness.Current) == null) ControlOutcome.RetryOffered else ControlOutcome.Superseded
      if (controls[operation] != outcome) {
        controls = controls + (operation to outcome)
        moved = true
      }
    }
    return moved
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
    if (state.isDeleted || (fillCursor == cursor && fillGen == gen)) return
    fillCursor = cursor
    fillGen = gen
    edited(state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Loading)), stored = false)
    val forms = parts.forms.requested(OptInStream.Thread)
    parts.decodeScope.launch {
      val message =
        try {
          val body = parts.fills.history(thread, cursor, forms)
          FillLoaded(gen, cursor, ThreadStreamCodec(thread).decodeHistoryPage(body), body.length)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (fault: WireFault) {
          FillFailed(gen, cursor, fault.message ?: "unreadable history page", fault.form)
        } catch (failed: Exception) {
          FillFailed(gen, cursor, failed.message ?: "history fill failed", null)
        }
      post(message)
    }
  }

  /** A reply counts only while the base it was asked for and the cursor it was asked with are both still the ones held. */
  private fun isCurrentFill(gen: Long, cursor: String): ThreadState? {
    val asked = fillCursor == cursor && fillGen == gen
    if (asked) fillCursor = null
    val state = subscription.state
    if (!asked || state == null || gen != subscription.baseGen || state.timeline.olderCursor != cursor) {
      report(StreamFault.StaleFill(cursor))
      return null
    }
    return state
  }

  private fun fillLoaded(reply: FillLoaded) {
    val state = isCurrentFill(reply.gen, reply.cursor) ?: return
    when (val merged = ThreadReducer.mergeHistory(state, reply.page, reply.cursor)) {
      is ThreadReduction.Applied -> {
        edited(Residency.pinUnreplayable(merged.state, reply.page, reply.cursor), stored = true)
        measured(approxBytes + reply.chars * HEAP_PER_WIRE_CHAR)
      }
      ThreadReduction.Unchanged -> edited(state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Idle)), stored = false)
      is ThreadReduction.Rejected -> {
        val reason = merged.reason
        if (reason is Rejection.StaleFill) report(StreamFault.StaleFill(reply.cursor)) else report(StreamFault.Rejected(reason.toString(), reason.form))
        edited(state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Failed(reason.toString()))), stored = false)
      }
    }
  }

  private fun fillFailed(reply: FillFailed) {
    val state = isCurrentFill(reply.gen, reply.cursor) ?: return
    report(StreamFault.FillFailed(reply.reason))
    if (reply.form != null && parts.forms.fault(reply.form)) report(StreamFault.FormDisabled(reply.form))
    edited(state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Failed(reply.reason))), stored = false)
  }

  /** A change the owner made itself. [stored] says the cache entry should follow it. */
  private fun edited(next: ThreadState, stored: Boolean) {
    subscription.edit(next, rebase = false)
    changed = true
    if (!stored) return
    contentVersion++
    dirty = true
    armSettle()
  }

  /**
   * Far pages go first, each back to the cursor that fetched it. When the far edge cannot be asked
   * for again and fetched history is still held, the whole window is asked for afresh, which is
   * always smaller.
   */
  private fun trim(targetBytes: Long, held: ThreadState?) {
    var state = held ?: return
    var bytes = approxBytes
    while (bytes > targetBytes) {
      val smaller = Residency.dropFarPage(state) ?: break
      bytes = bytes * rows(smaller) / maxOf(rows(state), 1)
      state = smaller
    }
    if (state !== held) {
      edited(state, stored = true)
      measured(bytes)
    }
    if (bytes > targetBytes && Residency.holdsHistory(state)) subscription.rewindow()
  }

  private fun rows(state: ThreadState): Int = state.timeline.pages.sumOf { it.refs.size }

  private fun measured(bytes: Long) {
    approxBytes = bytes
    parts.toEngine(EngineMessage.ModelBytes(thread, bytes))
  }

  private fun armSettle() {
    if (settleTimer != null) return
    val version = contentVersion
    settleTimer = scope.launch { delay(parts.bounds.settleMs); post(SettleTick(version)) }
  }

  private fun settleTick(version: Long) {
    settleTimer = null
    if (!dirty) return
    if (version != contentVersion) {
      armSettle()
      return
    }
    val state = subscription.state ?: return
    if (state.runs.any { it.status.isExecuting }) return
    write(alone = true, stored = null)
  }

  /**
   * Encodes the base as it stands now, away from the owner. [alone] waits for an encode still
   * running; the last write of a leaving thread does not, and revisions keep the two in order. A
   * state that is not a proven base writes nothing and stays unwritten.
   */
  private fun write(alone: Boolean, stored: CompletableDeferred<Unit>?): Boolean {
    val state = subscription.state ?: return false
    if ((alone && encoding) || !subscription.baseValid || state.isDeleted || !state.cursor.isKnown) return false
    val basis = subscription.basis() ?: return false
    dirty = false
    encoding = true
    val revision = parts.storage.cacheRevisions.next()
    parts.decodeScope.launch {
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
      } finally {
        stored?.complete(Unit)
      }
      post(Encoded(bytes, failure))
    }
    return true
  }

  private fun encoded(result: Encoded) {
    encoding = false
    if (result.failure != null) {
      report(StreamFault.StoreFailed(result.failure.toString()))
    } else if (!dirty) {
      measured(result.bytes * HEAP_PER_BLOB_BYTE)
    }
    if (dirty) armSettle()
  }

  private companion object {
    const val RETIRED = -1
    const val NOT_CHECKING = -1L
    const val MAX_ISSUED = 32

    /** A blob byte is roughly two bytes of heap once it is records and strings again; wire text is a little heavier than its blob. */
    const val HEAP_PER_BLOB_BYTE = 2L
    const val HEAP_PER_WIRE_CHAR = 2L
  }
}
