package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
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
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.lane.wire.OlderSettledCursor
import dev.deepu.fast.core.lane.wire.OlderSettledQuery
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.StoredShell
import dev.deepu.fast.core.present.HostListOutput
import dev.deepu.fast.core.present.Revisions
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndIncrement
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

  class BaseLoaded(val attempt: Long, val gen: Long) : ShellMessage

  data object Flush : ShellMessage

  data object WriteLost : ShellMessage

  class Close(val stored: CompletableDeferred<Unit>, val unwritten: Unwritten) : ShellMessage

  class Receipts(val receipts: Collection<Receipt>) : ShellMessage

  class Flip(val atMs: Long) : ShellMessage

  class Patches(val read: () -> List<RowPatch>) : ShellMessage

  class Observed(val active: Boolean) : ShellMessage

  class WantedOlderPages(val pages: Int) : ShellMessage

  data object RetryOlderSettled : ShellMessage

  class PageLoaded(val generation: Long, val cursor: SettledCursor, val page: OlderSettledPage) : ShellMessage

  class PageFailed(val generation: Long, val cursor: SettledCursor, val reason: String) : ShellMessage

  class RefreshCounts(val generation: Long) : ShellMessage

  class CountsLoaded(val generation: Long, val counts: Map<String, Int>) : ShellMessage

  class CountsFailed(val generation: Long) : ShellMessage
}

@kotlin.OptIn(ExperimentalAtomicApi::class)
internal class ShellOwner(parts: EngineParts, label: String?) : StreamActor<ShellState, ShellStreamValue, ShellMessage>(ShellSpec, parts) {
  private class ListInputs(
    val state: ShellState?,
    val receipts: Collection<Receipt>,
    val patches: List<RowPatch>,
    val extraSettled: Map<String, ThreadSummary>,
    val extraVersion: Long,
    val olderBefore: Timestamp,
    val olderTotalCount: Int,
    val olderFrontier: SettledCursor?,
    val olderLoading: Boolean,
    val olderFailed: Boolean,
  )

  private val published = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused)))
  val view: StateFlow<ShellView> = published.asStateFlow()

  private val listerRef = AtomicReference<ThreadListPresenter?>(ThreadListPresenter(parts.owner.env, label))
  private val initialOutput = HostListOutput.empty(Revisions.next())
  private val hostLists = MutableStateFlow(initialOutput)
  private val lists = MutableStateFlow(initialOutput.model)
  private val observerCount = AtomicInt(0)
  @Volatile private var listDirty = false
  @Volatile private var nextFlipHintMs: Long? = null
  @Volatile private var latestInputs = ListInputs(null, emptyList(), emptyList(), emptyMap(), 0L, Timestamp.None, 0, null, false, false)
  @Volatile private var extraSnapshot: Map<String, ThreadSummary> = emptyMap()

  val hostList: StateFlow<HostListOutput> = hostLists.asStateFlow()

  val list: StateFlow<ThreadListModel> =
    DemandStateFlow(
      inner = lists,
      onDemand = { active -> if (active) addListObserver() else removeListObserver() },
      onRead = { catchUpList() },
    )

  private var receipts: Collection<Receipt> = emptyList()
  private var patches: List<RowPatch> = emptyList()
  private var flip: Job? = null
  private var flipAtMs: Long? = null

  private var shellGeneration = 0L
  private var lastShellState: ShellState? = null
  private var wantedPages = 0
  private var loadedPages = 0
  private val extraThreads = LinkedHashMap<String, ThreadSummary>()
  private var extraVersion = 0L
  private var olderBefore: Timestamp = Timestamp.None
  private var olderCounts: Map<String, Int> = emptyMap()
  private var olderTotalCount = 0
  private var olderFrontier: SettledCursor? = null
  private var olderLoad: LoadState = LoadState.Idle
  private var pageJob: Job? = null
  private var countDirty = false
  private var countTimer: Job? = null
  private var countInFlight = false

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

  fun addListObserver() {
    if (observerCount.fetchAndIncrement() == 0) {
      catchUpList()
      post(ShellMessage.Observed(true))
    }
  }

  fun removeListObserver() {
    if (observerCount.decrementAndFetch() == 0) {
      post(ShellMessage.Observed(false))
    }
  }

  fun currentHostList(): HostListOutput {
    if (observerCount.load() == 0) catchUpList()
    return hostLists.value
  }

  fun wantedOlderPages(pages: Int) {
    post(ShellMessage.WantedOlderPages(pages.coerceAtLeast(0)))
  }

  fun retryOlderSettled() {
    post(ShellMessage.RetryOlderSettled)
  }

  fun threadSummary(id: ThreadId): ThreadSummary? = published.value.state?.threads?.get(id.value) ?: extraSnapshot[id.value]

  fun close(stored: CompletableDeferred<Unit>, unwritten: Unwritten) {
    post(ShellMessage.Close(stored, unwritten))
  }

  override fun received(values: List<ShellStreamValue>, chars: Int) {
    if (extraThreads.isEmpty()) return
    var removedAny = false
    for (value in values) {
      val removedId =
        when (value) {
          is ShellStreamValue.ThreadRemoved -> value.threadId.value
          is ShellStreamValue.ThreadUpdated -> if (value.location != ShellLocation.Active) value.thread.id.value else null
          is ShellStreamValue.ThreadPatched -> if (value.location != ShellLocation.Active) value.threadId.value else null
          else -> null
        }
      if (removedId != null && extraThreads.remove(removedId) != null) removedAny = true
    }
    if (removedAny) publishExtraSnapshot()
  }

  override fun receive(message: ShellMessage) {
    when (message) {
      is ShellMessage.StoredLoaded -> storedLoaded(message)
      is ShellMessage.BaseLoaded -> subscription.baseLoaded(message.attempt, message.gen, stored, if (stored == null) BaseMismatch.Absent else null)
      ShellMessage.Flush -> flushAsked = true
      is ShellMessage.Receipts -> {
        receipts = message.receipts
        updateListInputs()
      }
      is ShellMessage.Patches -> {
        patches = message.read()
        updateListInputs()
      }
      is ShellMessage.Flip ->
        if (message.atMs == flipAtMs) {
          flipAtMs = null
          if (observerCount.load() > 0) presentNow() else listDirty = true
        }
      is ShellMessage.Observed ->
        if (message.active) {
          if (listDirty || flipDue()) presentNow() else armFlip(nextFlipHintMs)
          if (countDirty) scheduleCountRefresh()
        } else {
          cancelFlip()
          countTimer?.cancel()
          countTimer = null
        }
      is ShellMessage.WantedOlderPages -> handleWantedPages(message.pages)
      ShellMessage.RetryOlderSettled -> handleRetryOlderSettled()
      is ShellMessage.PageLoaded -> handlePageLoaded(message)
      is ShellMessage.PageFailed -> handlePageFailed(message)
      is ShellMessage.RefreshCounts -> handleRefreshCounts(message.generation)
      is ShellMessage.CountsLoaded -> handleCountsLoaded(message)
      is ShellMessage.CountsFailed -> if (message.generation == shellGeneration) countInFlight = false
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
    cancelFlip()
    pageJob?.cancel()
    countTimer?.cancel()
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
      resetOlderSettled(null, newGeneration = true)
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
      val shown = live ?: paint
      syncOlderSettledState(shown, changes, live != null)
      published.value = ShellView(++revision, shown, if (live == null && paint != null) ViewSource.Paint else ViewSource.Live, subscription.freshness)
      updateListInputs()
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

  private fun syncOlderSettledState(shown: ShellState?, changes: Changes, isLiveState: Boolean) {
    val prev = lastShellState
    lastShellState = shown
    if (shown == null) {
      resetOlderSettled(null, newGeneration = false)
      return
    }
    if (changes.any(Changes.Replaced)) {
      resetOlderSettled(shown, newGeneration = true)
      if (wantedPages > 0 && olderFrontier != null) maybeFetchNextPage()
      return
    }
    if (isLiveState && shellGeneration == 0L && subscription.isLive) {
      resetOlderSettled(shown, newGeneration = true)
      val cut = shown.olderSettled
      if (cut != null && shown.cursor != cut.asOfSeq) {
        countDirty = true
        if (observerCount.load() > 0) scheduleCountRefresh()
      }
      if (wantedPages > 0 && olderFrontier != null) maybeFetchNextPage()
      return
    }
    if (!isLiveState && shellGeneration == 0L) {
      val cut = shown.olderSettled
      olderBefore = cut?.before ?: Timestamp.None
      olderCounts = cut?.countsByProject.orEmpty()
      olderTotalCount = olderCounts.values.sum()
      olderFrontier = null
      olderLoad = LoadState.Idle
      return
    }
    val cut = shown.olderSettled
    if (cut == null || !olderBefore.isPresent) {
      if (olderBefore.isPresent || olderCounts.isNotEmpty()) resetOlderSettled(shown, newGeneration = false)
      return
    }
    if (prev != null && shown.threads !== prev.threads) {
      var affected = false
      val ok =
        shown.threads.forEachPutSince(prev.threads) { id ->
          if (affected) return@forEachPutSince
          val beforeThread = prev.threads[id]
          val afterThread = shown.threads[id]
          if (afterThread == null) {
            affected = true
          } else if (olderCountKeyDiffers(beforeThread, afterThread, olderBefore)) {
            affected = true
          }
        }
      if (!ok || affected) {
        countDirty = true
        if (observerCount.load() > 0) scheduleCountRefresh()
      }
    }
    if (activeSession != null && wantedPages > loadedPages && olderLoad == LoadState.Idle && olderFrontier != null) {
      maybeFetchNextPage()
    }
  }

  private fun olderCountKeyDiffers(before: ThreadSummary?, after: ThreadSummary, cut: Timestamp): Boolean {
    val beforeRelevant = before != null && before.lineage.listed && (isOlderSettledThread(before, cut) || !before.createdAt.isPresent || before.createdAt.epochMs < cut.epochMs)
    val afterRelevant = after.lineage.listed && (isOlderSettledThread(after, cut) || !after.createdAt.isPresent || after.createdAt.epochMs < cut.epochMs)
    if (!beforeRelevant && !afterRelevant) return false
    if (beforeRelevant != afterRelevant) return true
    val b = before!!
    return b.projectId != after.projectId || isOlderSettledThread(b, cut) != isOlderSettledThread(after, cut)
  }

  private fun resetOlderSettled(state: ShellState?, newGeneration: Boolean) {
    if (newGeneration) shellGeneration++
    pageJob?.cancel()
    pageJob = null
    countTimer?.cancel()
    countTimer = null
    countInFlight = false
    countDirty = false
    loadedPages = 0
    if (extraThreads.isNotEmpty()) {
      extraThreads.clear()
      publishExtraSnapshot()
    }
    val cut = state?.olderSettled
    olderBefore = cut?.before ?: Timestamp.None
    olderCounts = cut?.countsByProject.orEmpty()
    olderTotalCount = olderCounts.values.sum()
    olderFrontier = if (shellGeneration > 0L && cut != null && cut.before.isPresent) SettledCursor(cut.before, null) else null
    olderLoad = LoadState.Idle
  }

  private fun handleWantedPages(pages: Int) {
    if (pages == 0) {
      if (wantedPages == 0 && loadedPages == 0 && extraThreads.isEmpty() && olderLoad == LoadState.Idle) return
      wantedPages = 0
      loadedPages = 0
      pageJob?.cancel()
      pageJob = null
      if (extraThreads.isNotEmpty()) {
        extraThreads.clear()
        publishExtraSnapshot()
      }
      olderFrontier = if (shellGeneration > 0L && olderBefore.isPresent) SettledCursor(olderBefore, null) else null
      olderLoad = LoadState.Idle
      updateListInputs()
      return
    }
    if (pages <= wantedPages) return
    wantedPages = pages
    maybeFetchNextPage()
  }

  private fun handleRetryOlderSettled() {
    if (olderLoad !is LoadState.Failed) return
    olderLoad = LoadState.Idle
    updateListInputs()
    if (wantedPages > loadedPages) maybeFetchNextPage()
  }

  private fun maybeFetchNextPage() {
    if (wantedPages <= loadedPages) return
    if (shellGeneration == 0L || olderLoad != LoadState.Idle) return
    val cursor = olderFrontier ?: return
    val session = activeSession ?: return
    val gen = shellGeneration
    val requested = parts.forms.requested(OptInStream.Shell)
    val query =
      OlderSettledQuery(
        before = OlderSettledCursor(isoInstant(cursor.settledAt.epochMs), cursor.threadId),
        limit = OLDER_SETTLED_PAGE_SIZE.toLong(),
        compactShell = OptIn.CompactShell in requested,
        compactIds = OptIn.ShellCompactIds in requested,
      )
    val payload = StringBuilder(160).also(query::write).toString()
    olderLoad = LoadState.Loading
    updateListInputs()
    pageJob?.cancel()
    pageJob =
      parts.decodeScope.launch {
        val message =
          try {
            val raw =
              session.call(OLDER_SETTLED_RPC, payload) { r ->
                val start = r.pos
                r.skipValue()
                r.text.substring(start, r.pos)
              }
            val page = ShellStreamCodec().decodeOlderSettledPage(raw)
            ShellMessage.PageLoaded(gen, cursor, page)
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (failure: Exception) {
            ShellMessage.PageFailed(gen, cursor, failure.message ?: "failed")
          }
        post(message)
      }
  }

  private fun handlePageLoaded(message: ShellMessage.PageLoaded) {
    if (message.generation != shellGeneration || message.cursor != olderFrontier || wantedPages == 0) return
    pageJob = null
    val page = message.page
    val liveThreads = published.value.state?.threads
    var addedAny = false
    for (thread in page.threads) {
      val id = thread.id.value
      if (liveThreads?.get(id) == null) {
        extraThreads[id] = thread
        addedAny = true
      }
    }
    if (addedAny) publishExtraSnapshot()
    olderCounts = page.countsByProject
    olderTotalCount = olderCounts.values.sum()
    loadedPages++
    val last = page.threads.lastOrNull()
    olderFrontier =
      if (page.threads.size < OLDER_SETTLED_PAGE_SIZE || last == null || !last.settledAt.isPresent) null
      else SettledCursor(last.settledAt, last.id)
    olderLoad = LoadState.Idle
    updateListInputs()
    if (wantedPages > loadedPages && olderFrontier != null) maybeFetchNextPage()
  }

  private fun handlePageFailed(message: ShellMessage.PageFailed) {
    if (message.generation != shellGeneration || message.cursor != olderFrontier || wantedPages == 0) return
    pageJob = null
    olderLoad = LoadState.Failed(message.reason)
    updateListInputs()
  }

  private fun scheduleCountRefresh() {
    if (shellGeneration == 0L || !olderBefore.isPresent || activeSession == null) return
    countTimer?.cancel()
    val gen = shellGeneration
    countTimer = postLater(COUNT_REFRESH_DELAY_MS, ShellMessage.RefreshCounts(gen))
  }

  private fun handleRefreshCounts(gen: Long) {
    countTimer = null
    if (gen != shellGeneration || !countDirty || countInFlight || !olderBefore.isPresent) return
    val session = activeSession ?: return
    countInFlight = true
    val query = OlderSettledQuery(before = OlderSettledCursor(isoInstant(olderBefore.epochMs)), limit = 0L)
    val payload = StringBuilder(96).also(query::write).toString()
    fetch({ ShellMessage.CountsFailed(gen) }) {
      val raw =
        session.call(OLDER_SETTLED_RPC, payload) { r ->
          val start = r.pos
          r.skipValue()
          r.text.substring(start, r.pos)
        }
      val page = ShellStreamCodec().decodeOlderSettledPage(raw)
      ShellMessage.CountsLoaded(gen, page.countsByProject)
    }
  }

  private fun handleCountsLoaded(message: ShellMessage.CountsLoaded) {
    if (message.generation != shellGeneration) return
    countInFlight = false
    countDirty = false
    olderCounts = message.counts
    olderTotalCount = olderCounts.values.sum()
    updateListInputs()
  }

  private fun publishExtraSnapshot() {
    extraVersion++
    extraSnapshot = if (extraThreads.isEmpty()) emptyMap() else HashMap(extraThreads)
  }

  private fun updateListInputs() {
    latestInputs =
      ListInputs(
        state = published.value.state,
        receipts = receipts,
        patches = patches,
        extraSettled = extraSnapshot,
        extraVersion = extraVersion,
        olderBefore = olderBefore,
        olderTotalCount = olderTotalCount,
        olderFrontier = olderFrontier,
        olderLoading = olderLoad == LoadState.Loading,
        olderFailed = olderLoad is LoadState.Failed,
      )
    if (observerCount.load() == 0) {
      listDirty = true
      cancelFlip()
      return
    }
    presentNow()
  }

  private fun presentNow() {
    val inputs = latestInputs
    listDirty = false
    val (output, nextFlip) =
      withLister { presenter ->
        val out =
          presenter.presentOutput(
            state = inputs.state,
            receipts = inputs.receipts,
            nowMs = parts.nowMs(),
            patches = inputs.patches,
            extraSettled = inputs.extraSettled,
            extraVersion = inputs.extraVersion,
            olderBefore = inputs.olderBefore,
            olderTotalCount = inputs.olderTotalCount,
            olderFrontier = inputs.olderFrontier,
            olderLoading = inputs.olderLoading,
            olderFailed = inputs.olderFailed,
          )
        out to presenter.nextFlipAtMs
      }
    nextFlipHintMs = nextFlip
    if (output !== hostLists.value) {
      hostLists.value = output
      lists.value = output.model
    }
    armFlip(nextFlip)
  }

  private fun catchUpList() {
    if (!listDirty && !flipDue()) return
    val inputs = latestInputs
    listDirty = false
    val (output, nextFlip) =
      withLister { presenter ->
        val out =
          presenter.presentOutput(
            state = inputs.state,
            receipts = inputs.receipts,
            nowMs = parts.nowMs(),
            patches = inputs.patches,
            extraSettled = inputs.extraSettled,
            extraVersion = inputs.extraVersion,
            olderBefore = inputs.olderBefore,
            olderTotalCount = inputs.olderTotalCount,
            olderFrontier = inputs.olderFrontier,
            olderLoading = inputs.olderLoading,
            olderFailed = inputs.olderFailed,
          )
        out to presenter.nextFlipAtMs
      }
    nextFlipHintMs = nextFlip
    if (output !== hostLists.value) {
      hostLists.value = output
      lists.value = output.model
    }
  }

  private fun flipDue(): Boolean = nextFlipHintMs?.let { parts.nowMs() >= it } == true

  private fun armFlip(at: Long?) {
    if (observerCount.load() == 0) {
      cancelFlip()
      return
    }
    if (at == flipAtMs) return
    flip?.cancel()
    flipAtMs = at
    flip = at?.let { postLater(maxOf(0L, it - parts.nowMs()), ShellMessage.Flip(it)) }
  }

  private fun cancelFlip() {
    flip?.cancel()
    flip = null
    flipAtMs = null
  }

  private inline fun <R> withLister(block: (ThreadListPresenter) -> R): R {
    while (true) {
      val presenter = listerRef.exchange(null)
      if (presenter != null) {
        try {
          return block(presenter)
        } finally {
          listerRef.store(presenter)
        }
      }
    }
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

  private companion object {
    const val OLDER_SETTLED_RPC = "orchestration.getOlderSettledThreads"
    const val OLDER_SETTLED_PAGE_SIZE = 25
    const val COUNT_REFRESH_DELAY_MS = 500L
  }
}
