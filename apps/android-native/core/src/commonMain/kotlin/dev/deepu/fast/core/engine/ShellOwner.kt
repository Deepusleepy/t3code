package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettledPage
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isOlderSettledThread
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.domain.withoutPages
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.lane.wire.OlderSettledCursor
import dev.deepu.fast.core.lane.wire.OlderSettledQuery
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.StoredShell
import dev.deepu.fast.core.present.AskFollower
import dev.deepu.fast.core.present.HostThreads
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface ShellMessage {
  class StoredLoaded(val read: Result<StoredShell?>) : ShellMessage

  data object Flush : ShellMessage

  data object WriteLost : ShellMessage

  class Close(val stored: CompletableDeferred<Unit>, val unwritten: Unwritten) : ShellMessage

  class Receipts(val receipts: Collection<Receipt>) : ShellMessage

  class Patches(val read: () -> List<RowPatch>) : ShellMessage

  class ReadOlder(val from: SettledCursor) : ShellMessage

  class OlderRead(val ask: OlderAsk, val page: Result<OlderSettledPage>) : ShellMessage

  data object Recount : ShellMessage

  data object ReadCounts : ShellMessage

  class CountsRead(val gen: Long, val page: OlderSettledPage?) : ShellMessage
}

/** One page read of older settled threads, with the threads that left the list while it was out. */
internal class OlderAsk(val gen: Long, val session: SessionPort) {
  val left = HashSet<String>()
}

internal val Receipt.isUnsent: Boolean
  get() = kind is OperationKind.Message && status != ReceiptStatus.Echoed && status != ReceiptStatus.Accepted

internal class ShellOwner(parts: EngineParts, label: String?, private var patches: List<RowPatch> = emptyList()) : StreamActor<ShellState, ShellStreamValue, ShellMessage>(ShellSpec, parts) {
  private val published = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused)))
  val view: StateFlow<ShellView> = published.asStateFlow()

  val asks = AskFollower()
  private val presenter = ThreadListPresenter(parts.owner.env, label)
  @Volatile
  var threads = HostThreads(presenter, null, emptySet(), patches, live = false, asks = asks)
    private set

  @Volatile
  var departed: Map<String, Timestamp> = emptyMap()
    private set

  private var unsent: Set<String> = emptySet()
  private var olderAsk: OlderAsk? = null
  private val paged = HashSet<String>()
  private val touched = HashMap<String, ThreadSummary?>()
  private var countsStale = false
  private var countsAskedGen: Long? = null
  private var countTimer: Job? = null
  private val countsUnsure: Boolean
    get() = countsStale || countsAskedGen == subscription.baseGen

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

  fun storedLoadedOffMain(read: Result<StoredShell?>) {
    deliverOffMain(ShellMessage.StoredLoaded(read))
  }

  fun flush() {
    post(ShellMessage.Flush)
  }

  fun writeLost() {
    post(ShellMessage.WriteLost)
  }

  fun receipts(receipts: Collection<Receipt>) {
    post(ShellMessage.Receipts(receipts))
  }

  fun rowPatches(read: () -> List<RowPatch>) {
    post(ShellMessage.Patches(read))
  }

  /** Reads the page of older settled threads below [from], unless the list has moved past it. */
  fun readOlder(from: SettledCursor) {
    post(ShellMessage.ReadOlder(from))
  }

  /** Reads the counts of older settled threads again. A burst of these costs one read. */
  fun recount() {
    post(ShellMessage.Recount)
  }

  fun close(stored: CompletableDeferred<Unit>, unwritten: Unwritten) {
    post(ShellMessage.Close(stored, unwritten))
  }

  override fun receive(message: ShellMessage) {
    when (message) {
      is ShellMessage.StoredLoaded -> storedLoaded(message)
      ShellMessage.Flush -> flushAsked = true
      is ShellMessage.Receipts -> {
        unsent = message.receipts.mapNotNullTo(HashSet()) { receipt -> receipt.thread.value.takeIf { receipt.isUnsent } }
        publishThreads()
      }
      is ShellMessage.Patches -> {
        patches = message.read()
        publishThreads()
      }
      is ShellMessage.ReadOlder -> readPage(message.from)
      is ShellMessage.OlderRead -> pageRead(message.ask, message.page)
      ShellMessage.Recount -> if (countTimer == null) countTimer = postLater(COUNT_DELAY_MS, ShellMessage.ReadCounts)
      ShellMessage.ReadCounts -> readCounts()
      is ShellMessage.CountsRead -> countsRead(message.gen, message.page)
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
      message.read.exceptionOrNull()?.let { if (it !is BlobFormatException) parts.onError(it) }
      val row = message.read.getOrNull()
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
    countsStale = countsBehind(state)
    if (basis == null) return
    stored = StoredBase(basis, state)
    if (basis.mismatch(parts.owner, parts.forms.requested(ShellSpec.stream), ShellSpec.schema) == null) subscription.durable(state.cursor, basis.eventLogId)
  }

  override fun received(values: List<ShellStreamValue>, chars: Int) {
    val held = subscription.state ?: stored?.state
    ListMoves.of(values, held?.cursor ?: Seq.None)?.let { parts.toEngine(EngineMessage.Listed(it)) }
    val older = held?.takeIf { it.olderSettled != null } ?: return
    for (value in values) {
      when (value) {
        is ShellStreamValue.ThreadRemoved -> touch(older, value.sequence, value.threadId.value, gone = true)
        is ShellStreamValue.ThreadUpdated -> touch(older, value.sequence, value.thread.id.value, gone = value.location != ShellLocation.Active)
        is ShellStreamValue.ThreadPatched -> touch(older, value.sequence, value.threadId.value, gone = value.location != ShellLocation.Active)
        else -> Unit
      }
    }
  }

  private var pendingDepartures: MutableMap<String, Timestamp>? = null

  init {
    subscription.onApplied = ::noteDeparture
  }

  private fun noteDeparture(before: ShellState?, value: ShellStreamValue) {
    when (value) {
      is ShellStreamValue.Snapshot -> pendingDepartures = if (departed.isEmpty()) null else LinkedHashMap()
      is ShellStreamValue.ThreadUpdated -> noteDeparture(value.thread.id.value, value.thread.archivedAt.takeIf { value.location != ShellLocation.Active })
      is ShellStreamValue.ThreadPatched -> {
        val id = value.threadId.value
        if (value.location == ShellLocation.Active) {
          noteDeparture(id, null)
        } else {
          val previous = before?.threads?.get(id)?.archivedAt ?: (pendingDepartures ?: departed)[id] ?: Timestamp.None
          noteDeparture(id, value.patch.archivedAtOr(previous))
        }
      }
      is ShellStreamValue.ThreadRemoved -> {
        noteDeparture(value.threadId.value, Timestamp.None.takeIf { value.deleted || before?.olderSettled != null })
        if (value.deleted) parts.toEngine(EngineMessage.Deleted(value.threadId))
      }
      else -> Unit
    }
  }

  private fun noteDeparture(id: String, at: Timestamp?) {
    if (at == null && id !in (pendingDepartures ?: departed)) return
    val next = pendingDepartures ?: departed.toMutableMap().also { pendingDepartures = it }
    if (at != null) next[id] = at else next.remove(id)
  }

  private fun touch(held: ShellState, at: Seq, id: String, gone: Boolean) {
    if (gone) olderAsk?.left?.add(id)
    paged -= id
    if (at > held.cursor && id !in touched) touched[id] = held.threads[id]
  }

  private fun checkCounts(state: ShellState) {
    if (touched.isEmpty()) return
    val cut = state.olderSettled?.before
    if (cut != null && !countsStale) countsStale = touched.any { (id, was) -> mayMoveCount(was, state.threads[id], cut) }
    touched.clear()
  }

  private fun countsBehind(state: ShellState?): Boolean = state?.olderSettled?.let { it.asOfSeq < state.cursor } == true

  override fun onAttached() {
    if (olderAsk != null && olderAsk?.session === activeSession) return
    olderAsk = null
    olderLoad(LoadState.Idle)
  }

  override fun turnEnded(changes: Changes, inPlace: Boolean) {
    if (changes.any(Changes.LogReplaced)) {
      rowHasBasis = false
      rowCursor = Seq.None
      parts.toEngine(EngineMessage.Write(CacheChange.ShellGone(parts.owner, parts.storage.cacheRevisions.next()), Seq.None))
    }
    if (changes.any(Changes.Cleared)) {
      pendingDepartures = null
      departed = emptyMap()
      paint = null
      stored = null
      unwritten = false
      rowHasBasis = false
      rowCursor = Seq.None
      paged.clear()
      parts.toEngine(EngineMessage.Write(CacheChange.ShellGone(parts.owner, parts.storage.cacheRevisions.next()), Seq.None))
    } else {
      pendingDepartures?.let {
        departed = it
        pendingDepartures = null
      }
    }
    val live = subscription.state
    if (changes.any(Changes.Replaced)) {
      olderAsk = null
      countsStale = countsBehind(live)
      paged.clear()
      touched.clear()
    }
    if (live != null && subscription.isLive) checkCounts(live)
    if (live != null) {
      stored = null
      paint = null
      if (changes.any(Changes.Content + Changes.Amended)) unwritten = true
      if (changes.any(Changes.Completed) && live.cursor > rowCursor) unwritten = true
      if (changes.any(Changes.Completed + Changes.Basis)) writeOnCatchUp()
    } else if (rowHasBasis && changes.any(Changes.Basis)) {
      stored = null
      paint?.let { store(it, null) }
    }
    var publishedNow = false
    if (!changes.isEmpty || changed) {
      changed = false
      published.value = ShellView(++revision, live ?: paint, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness, subscription.confirmedSession)
      publishThreads()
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

  private fun publishThreads() {
    threads = HostThreads(
      presenter, published.value.state, unsent, patches, subscription.isLive, countsUnsure && subscription.isLive, asks,
      departed = if (subscription.isLive) departed.keys else emptySet(),
    )
    parts.threadsChanged()
  }

  private fun readPage(from: SettledCursor) {
    val session = activeSession?.takeIf { subscription.isLive } ?: return
    if (olderAsk != null || subscription.state?.olderSettled?.next != from) return
    val ask = OlderAsk(subscription.baseGen, session).also { olderAsk = it }
    olderLoad(LoadState.Loading)
    val forms = parts.forms.requested(OptInStream.Shell)
    fetch({ ShellMessage.OlderRead(ask, Result.failure(it)) }) { ShellMessage.OlderRead(ask, Result.success(session.olderSettled(from, OLDER_PAGE, forms))) }
  }

  private fun pageRead(ask: OlderAsk, read: Result<OlderSettledPage>) {
    if (olderAsk !== ask) return
    olderAsk = null
    val state = subscription.state ?: return
    val older = state.olderSettled ?: return
    val page = read.getOrNull()
    if (page == null || ask.gen != subscription.baseGen) {
      olderLoad(if (page == null && ask.session === activeSession) LoadState.Failed(read.exceptionOrNull().toString()) else LoadState.Idle)
      return
    }
    var threads = state.threads
    for (thread in page.threads) {
      val id = thread.id.value
      if (id in threads || id in ask.left) continue
      threads = threads.put(id, thread)
      paged += id
    }
    val last = page.threads.lastOrNull()?.takeIf { page.threads.size >= OLDER_PAGE && it.settledAt.isPresent }
    val next = older.copy(next = last?.let { SettledCursor(it.settledAt, it.id) }, load = LoadState.Idle)
    subscription.amend(ask.gen, state.copy(threads = threads, olderSettled = next), Changes.Amended)
  }

  private fun olderLoad(load: LoadState) {
    val state = subscription.state ?: return
    val older = state.olderSettled ?: return
    if (older.load != load) subscription.amend(subscription.baseGen, state.copy(olderSettled = older.copy(load = load)), Changes.Marked)
  }

  private fun readCounts() {
    countTimer = null
    val before = subscription.state?.olderSettled?.before ?: return
    val gen = subscription.baseGen
    val session = activeSession?.takeIf { countsStale && countsAskedGen != gen && subscription.isLive } ?: return
    countsStale = false
    countsAskedGen = gen
    fetch({ ShellMessage.CountsRead(gen, null) }) { ShellMessage.CountsRead(gen, session.olderSettled(SettledCursor(before, null), 0, OptInSet.None)) }
  }

  private fun countsRead(gen: Long, page: OlderSettledPage?) {
    if (countsAskedGen == gen) countsAskedGen = null
    if (gen != subscription.baseGen) return
    if (page == null) countsStale = true
    val state = subscription.state ?: return
    val older = state.olderSettled ?: return
    if (page != null) subscription.amend(gen, state.copy(olderSettled = older.copy(countsByProject = page.countsByProject)), Changes.Amended)
  }

  private fun writeOnCatchUp() {
    when {
      subscription.isStorable -> if (unwritten || !rowHasBasis) write()
      unwritten || rowHasBasis -> write()
    }
  }

  private fun isDue(): Boolean = subscription.state != null && (unwritten || (subscription.isStorable && !rowHasBasis))

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
    subscription.baseLoaded(attempt, baseGen, stored, if (stored == null) BaseMismatch.Absent else null)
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
    val kept = state.withoutPages(paged).let { if (countsUnsure) it else it.copy(olderSettled = it.olderSettled?.copy(asOfSeq = it.cursor)) }
    handoff = parts.decodeScope.launch {
      try {
        parts.toEngine(EngineMessage.Write(CacheChange.Shell(parts.owner, revision, basis?.let(ModelBlobs.basis::encode), ModelBlobs.shell.encode(kept)), Seq.None))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failed: Exception) {
        parts.faults.report(StreamKey.Shell, StreamFault.StoreFailed(failed.toString()))
      }
    }
  }

  private companion object {
    const val OLDER_PAGE = 25
    const val COUNT_DELAY_MS = 500L

    fun mayMoveCount(was: ThreadSummary?, held: ThreadSummary?, cut: Timestamp): Boolean {
      if (was == null && held == null) return true
      val before = was?.takeIf { mayCount(it, cut) }
      val after = held?.takeIf { mayCount(it, cut) }
      if (before == null || after == null) return before !== after
      return before.projectId != after.projectId || isOlderSettledThread(before, cut) != isOlderSettledThread(after, cut)
    }

    /** A thread settles after it is created, so one created past the cut never enters the count. */
    fun mayCount(thread: ThreadSummary, cut: Timestamp): Boolean =
      thread.lineage.listed && (isOlderSettledThread(thread, cut) || thread.createdAt.epochMs < cut.epochMs)

    /** [limit] 0 reads only the counts, and any other limit reads only rows. */
    suspend fun SessionPort.olderSettled(before: SettledCursor, limit: Int, forms: OptInSet): OlderSettledPage {
      val query =
        OlderSettledQuery(
          OlderSettledCursor(isoInstant(before.settledAt.epochMs), before.threadId),
          limit = limit.toLong(),
          compactShell = OptIn.CompactShell in forms,
          compactIds = OptIn.ShellCompactIds in forms,
        )
      return call("orchestration.getOlderSettledThreads", StringBuilder().also(query::write).toString()) { reader ->
        val start = reader.pos
        reader.skipValue()
        ShellStreamCodec().decodeOlderSettledPage(reader.text, start, reader.pos)
      }
    }
  }
}
