package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.DispatchGate
import dev.deepu.fast.core.outbox.DispatchOutcome
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.outbox.Seen
import dev.deepu.fast.core.outbox.Uploader
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheKey
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.ThreadManifest
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChildAsks
import dev.deepu.fast.core.present.HostThreads
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.ThreadFamily
import dev.deepu.fast.core.present.ThreadLabel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadPresenter
import dev.deepu.fast.core.runtime.Front
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.Residents
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EngineConfig internal constructor(
  val owner: Owner,
  val storage: Storage,
  val cacheFeed: CacheFeed,
  val connector: SessionConnector,
  val fills: FillPort,
  /**
   * Where the engine runs. Cancelling it ends the engine like a crash: what its threads had not yet
   * stored is lost, and a message with no stored outcome may go again, under the same command id, on
   * the next start; one stored as unconfirmed never goes again by itself. The app ends an engine with
   * [EnvironmentEngine.close], which first stores every outcome already queued.
   */
  val scope: CoroutineScope,
  val dispatchers: EngineDispatchers,
  /** Wall time, only for what is stored or compared with what the host or the disk said. */
  val nowMs: () -> Long,
  /** A monotonic clock shared by every engine of the process, for every interval. */
  val elapsedMs: () -> Long,
  internal val front: () -> Front,
  internal val residents: Residents,
  val faults: FaultSink,
  val onError: (Throwable) -> Unit,
  val bounds: EngineBounds = EngineBounds(),
  val limits: StreamLimits = StreamLimits(),
  /** The acknowledgement window the host's descriptor advertised, or 1 when it named none. Read only when the first socket opens. */
  val ackWindow: Lazy<Int> = lazyOf(1),
  /** The host's name as the list shows it beside each of its threads. */
  val label: String? = null,
  internal val operationsReadAtOpen: List<StoredOperation>? = null,
  /** What the host's credential allows, which the registry learns when it first reads the credential. */
  val grant: Grant = Grant(),
  /** Puts a message's images on the host before the message leaves. */
  val uploader: Uploader = Uploader.NONE,
  /** Whether the device has a usable network now. Without one the engine dials nothing. Read on every [EnvironmentEngine.networkChanged] and [EnvironmentEngine.networkKnown]. */
  internal val network: () -> Boolean = { true },
  /** Whether the network now counts what it carries. A lost host is then tried less often. */
  internal val metered: () -> Boolean = { false },
  /** Whether the user is at the device, in this app or another. */
  internal val screenOn: () -> Boolean = { false },
  /** Null keeps the engine from reading threads the user has not opened. */
  internal val ahead: AheadLane? = null,
  /** Called on any thread after [EnvironmentEngine.hostThreads] changed. */
  internal val threadsChanged: () -> Unit = {},
  /** The user's changes to threads that the host does not have yet, for the first list this engine shows. */
  internal val patches: List<RowPatch> = emptyList(),
  internal val scrollActive: () -> Boolean = { false },
)

/** A hold on one thread from touch-down. While any lease is held the thread stays resident and subscribed. */
@OptIn(ExperimentalAtomicApi::class)
class ThreadLease internal constructor(private val owner: ThreadOwner, private val id: Long, private val front: () -> Front, private val released: (ThreadOwner) -> Unit) {
  private val open = AtomicBoolean(true)
  private val visible = StillVisible { open.load() && front().inFront }
  private var lastReported = NOT_REPORTED
  private var reportedFront = NOT_REPORTED

  val thread: ThreadId
    get() = owner.thread

  val view: StateFlow<ThreadView>
    get() = owner.view

  /** The thread as the screen shows it. Published by the thread's owner, the same flow for every lease on it. */
  val model: StateFlow<ThreadModel>
    get() = owner.model

  /** Checks [intent] against the thread as it is now and, only if it still applies, hands it to the outbox in the same step. */
  suspend fun submit(intent: ThreadIntent): IntentResult = owner.submit(owner.freshOperation(), intent).await()

  /** As [submit], for a caller that minted [operation] itself. The answer completes even if the thread leaves memory first. */
  fun submit(operation: OperationId, intent: ThreadIntent): Deferred<IntentResult> = owner.submit(operation, intent)

  fun loadOlder() {
    owner.post(ThreadMessage.LoadOlder)
  }

  internal fun unsent(operation: OperationId, refusal: Refusal) {
    owner.post(ThreadMessage.SendDropped(operation, refusal))
  }

  internal fun markViewed() = owner.markViewed()

  internal fun presented(model: ThreadModel) {
    if (!open.load() || model.owner !== owner.modelOwner) return
    val now = front()
    if (model.revision < lastReported || (model.revision == lastReported && now.epoch == reportedFront)) return
    lastReported = model.revision
    reportedFront = now.epoch
    owner.markViewed()
    owner.post(ThreadMessage.Presented(model.revision, model.proof, visible, now.epoch, id))
  }

  internal val presenterWork: Pair<Long, Long>
    get() = owner.presenterWork

  /** The keys of the first and last visible rows. A key that is not a row changes nothing. */
  fun viewport(firstRow: String, lastRow: String) {
    owner.post(ThreadMessage.Viewport(firstRow, lastRow))
  }

  /** The fold rows whose open state the user flipped from the default. */
  fun folds(toggled: Set<String>) {
    owner.post(ThreadMessage.Folds(toggled.toSet()))
  }

  fun release() {
    if (open.exchange(false)) released(owner)
  }

  private companion object {
    const val NOT_REPORTED = Long.MIN_VALUE
  }
}

/**
 * The sync engine of one grant on one host. It owns the session epoch, what the host said about
 * itself, which threads are wanted and resident, and the connection between the outbox and the
 * session. It never holds a thread's state: each resident thread has its own owner, and the engine
 * only decides which of them exist and which of them are subscribed.
 *
 * Everything that changes the engine arrives in its mailbox and runs in its turn: a lease, the
 * link's news, what the host said, a timer, the cache's events, the outbox's receipts. Nothing else
 * touches its state, and its turn never waits. A grant that is paired again gets a new engine; this
 * one is closed by the pairing itself, before the new grant exists.
 */
@OptIn(ExperimentalAtomicApi::class)
class EnvironmentEngine
private constructor(
  private val config: EngineConfig,
  private val threads: AtomicReference<Map<ThreadId, ThreadOwner>?>,
  private val outbox: Outbox,
  private val job: Job,
  private val grant: GrantLease,
) {
  companion object {
    /**
     * Takes the grant, loads its stored operations, starts the link and reads the cache manifests
     * once. An engine opened for a grant the environment no longer has comes back closed and never
     * connects.
     */
    suspend fun open(config: EngineConfig): EnvironmentEngine {
      val grant = config.storage.hold(config.owner)
      val job = SupervisorJob(config.scope.coroutineContext[Job])
      job.invokeOnCompletion { grant.release() }
      val threads = AtomicReference<Map<ThreadId, ThreadOwner>?>(emptyMap())
      val gate = DispatchGate { departure, session ->
        if (grant.isCurrent) ThreadGate.answer(threads.load()?.get(departure.thread)?.view?.value, departure, session, config.grant) else GRANT_REPLACED
      }
      val outbox =
        try {
          Outbox.openTimed(grant, config.storage.user, CoroutineScope(config.scope.coroutineContext + job + config.dispatchers.engine), config.nowMs, config.elapsedMs, config.onError, gate, readAtOpen = config.operationsReadAtOpen, uploader = config.uploader)
        } catch (failure: Throwable) {
          job.cancel()
          throw failure
        }
      val engine = EnvironmentEngine(config, threads, outbox, job, grant)
      grant.onRevoked { engine.stop(Unwritten.Drop) }
      if (grant.isCurrent) engine.start()
      return engine
    }

    private val GRANT_REPLACED = GateAnswer.Wait(WaitReason.GrantReplaced)
    private const val NO_EPOCH = 0L
    private const val NO_EXPIRY = -1L
    private const val STORES_WITHIN_MS = 2_000L
    private const val UNSTORED_AT_ONCE = 2
    private const val EACH_RANK_AGO_MS = 24 * 3_600_000L
    private const val READ_AHEAD_COUNTS_AS_OPENED_AGO_MS = 7 * EACH_RANK_AGO_MS
    private const val OPENED_THROTTLE_MS = 3_600_000L
    private const val OFFLINE_BACKGROUND_GRACE_MS = 10_000L
  }

  private class Entry(val owner: ThreadOwner) {
    var label: ThreadLabel? = null
    var family: ThreadFamily = ThreadFamily.None
    var idleSinceMs = 0L
    var bytes = 0L
    var attachedEpoch = NO_EPOCH
    var openedAtRecorded = false
    var leavesOnceStored: Unstored? = null
  }

  /** A thread read ahead whose new copy is still on its way to the disk, where [durable] is what the disk holds. */
  private class Unstored(val durable: Seq, val untilMs: Long)

  private sealed interface Call {
    class Leased(val owner: ThreadOwner, val lease: Long) : Call

    class Released(val owner: ThreadOwner) : Call

    data object Lifecycle : Call

    data object NetworkChanged : Call

    data object NetworkKnown : Call

    class TrimMemory(val pressure: MemoryPressure) : Call

    data object Shed : Call

    data object ScrollIdle : Call

    class FromOwner(val message: EngineMessage) : Call

    class FromCache(val event: CacheEvent) : Call

    class MirrorRead(val manifests: Map<ThreadId, ThreadManifest>) : Call

    data object MirrorUnreadable : Call

    class Receipts(val receipts: Map<OperationId, Receipt>) : Call

    class Awaited(val threads: Set<ThreadId>) : Call

    class SessionUp(val session: SessionPort) : Call

    class SessionDown(val session: SessionPort) : Call

    class SessionDoubted(val session: SessionPort, val isDoubted: Boolean) : Call

    class Opening(val ask: (StreamAsk) -> Unit) : Call

    class GraceOver(val leftFrontAt: Long) : Call

    class IdleOver(val leftFrontAt: Long) : Call

    class Expired(val atMs: Long) : Call

    data object FingerLeft : Call

    data object AheadWoke : Call

    data object LookForStale : Call

    class Close(val done: CompletableDeferred<Unit>, val unwritten: Unwritten) : Call

    class Closed(val done: CompletableDeferred<Unit>) : Call
  }

  private val bounds = config.bounds
  private val scope = CoroutineScope(config.scope.coroutineContext + job + config.dispatchers.engine)
  private val mailbox =
    object : Mailbox<Call>(scope, config.onError) {
      override fun handle(message: Call) = this@EnvironmentEngine.handle(message)

      override fun undelivered(message: Call, cause: Throwable?) {
        when (message) {
          is Call.Close -> message.done.complete(Unit)
          is Call.Closed -> message.done.complete(Unit)
          else -> Unit
        }
      }
    }
  private val scrolling = AtomicBoolean(false)
  private val forms = FormLedger()
  private val parts =
    EngineParts(
      config.owner, forms, AttemptIds(), config.limits, bounds, config.nowMs, config.faults, config.onError,
      config.elapsedMs, config.front, CoroutineScope(config.scope.coroutineContext + job), config.dispatchers, config.storage, config.fills, config.grant, config.threadsChanged,
      scrollActive = { scrolling.load() || config.scrollActive() },
    ) { message -> mailbox.post(Call.FromOwner(message)) }
  private val shellOwner = ShellOwner(parts, config.label, config.patches)
  private val wire =
    Link(
      config.connector, bounds, config.elapsedMs, scope, config.network(),
      object : LinkEvents {
        override fun opening(ask: (StreamAsk) -> Unit) {
          mailbox.post(Call.Opening(ask))
        }

        override fun doubted(session: SessionPort, isDoubted: Boolean) {
          mailbox.post(Call.SessionDoubted(session, isDoubted))
        }

        override fun up(session: SessionPort) {
          mailbox.post(Call.SessionUp(session))
        }

        override fun down(session: SessionPort) {
          mailbox.post(Call.SessionDown(session))
        }
      },
      config.metered,
    )
  private val residents = LinkedHashMap<ThreadId, Entry>()
  private val leaseIds = AtomicLong(0)
  private val shutdown = AtomicReference<CompletableDeferred<Unit>?>(null)
  private val prefetched = AtomicReference<PrefetchedPaint?>(null)
  private val mirror = CacheMirror(config.owner)
  private val forbidden = AtomicReference<Set<ThreadId>>(emptySet())
  private val positions = ListPositions()
  private val stale =
    StaleWatch(
      positions = positions,
      elapsedMs = config.elapsedMs,
      observedRttMs = { wire.observedRttMs },
      isSessionLoading = { session?.isLoading == true },
      sessionHeardAtMs = { session?.heardAtMs ?: 0L },
    )
  private val ahead = config.ahead?.let { ReadAhead(it, positions, AheadPort()) }
  private val tapped = AtomicReference<ThreadId?>(null)
  private var awaited: Set<ThreadId> = emptySet()
  private var session: SessionPort? = null
  private val live = MutableStateFlow<SessionPort?>(null)
  private var epoch = NO_EPOCH
  private var shellAttachedEpoch = NO_EPOCH
  private var info: ServerInfo? = null
  private var inFront = true
  private var hotBackground = false
  private var frontEpoch = Long.MIN_VALUE
  private var leftFrontCount = 0L
  private var closing = false
  private var grace: Job? = null
  private var expiry: Job? = null
  private var expiryAtMs = NO_EXPIRY
  private var staleLook: Job? = null
  private var staleLookAtMs: Long? = null

  val owner: Owner
    get() = config.owner

  internal val permissions: Grant get() = config.grant
  internal val cache get() = config.storage.cache

  internal fun mayRead(thread: ThreadId) = thread !in forbidden.load()

  internal fun threadView(thread: ThreadId) = if (mayRead(thread)) threads.load()?.get(thread)?.view else null

  internal val grantLease: GrantLease
    get() = grant

  val shell: StateFlow<ShellView>
    get() = shellOwner.view

  /** Completes once the stored list was read and published, with rows or without, or the engine closed. Local: it never waits on the network. */
  val firstListPaint: Deferred<Unit>
    get() = shellOwner.firstListPaint

  val link: StateFlow<LinkState>
    get() = wire.state

  /** The socket the engine is on, for requests outside the sync engine. Null between sessions. */
  internal val sessions: StateFlow<SessionPort?>
    get() = live

  /** Asks the link to connect now instead of after its backoff. */
  internal fun hurry() = wire.hurry()

  /** Whether a thread of this host is on screen. */
  internal val isWatched: Boolean
    get() = wire.isWatched

  /** What this host puts into the thread list, with every unsent message even where the list has no thread. */
  internal val hostThreads: HostThreads
    get() = shellOwner.threads

  internal fun readOlderSettled(from: SettledCursor) = shellOwner.readOlder(from)

  internal fun recountOlderSettled() = shellOwner.recount()

  internal fun rowPatches(read: () -> List<RowPatch>) = shellOwner.rowPatches(read)

  /** Keeps an open screen of [thread] from marking it read again. The next open does. */
  internal fun leaveUnread(thread: ThreadId) {
    threads.load()?.get(thread)?.post(ThreadMessage.LeaveUnread)
  }

  /** When the host archived [thread], or null when this session has not heard of it. */
  internal fun archivedAt(thread: ThreadId): Timestamp? = shellOwner.departed[thread.value]?.takeIf { it.isPresent }

  internal fun leftShell(thread: ThreadId) = thread.value in shellOwner.departed

  /** When the guest link into [thread] ends. Only a thread this device has read says so. */
  internal fun guestLinkUntil(thread: ThreadId): Timestamp = threads.load()?.get(thread)?.view?.value?.state?.meta?.guestLinkUntil ?: Timestamp.None

  /** The local outcome of every message and control of this grant. */
  val receipts: StateFlow<Map<OperationId, Receipt>>
    get() = outbox.receipts

  /** Drops [operation] as the user last saw it, whether or not its thread is open. Nothing happens once it went out again since. */
  internal fun discard(operation: OperationModel) {
    outbox.discard(Seen(operation.id, operation.attempt))
  }

  /**
   * Makes [thread] resident and, when a session is up, puts its subscribe on the wire after one
   * hand-off to the engine's pool, before any storage work. Only the first open of a process can
   * wait on storage, for the one read of the grant's stored cursors that starts with the engine.
   * It may be called from the main thread. Null once the engine is closing.
   */
  fun prefetch(thread: ThreadId) {
    if (shutdown.load() != null) return
    val current = threads.load() ?: return
    current[thread]?.let { resident ->
      tapped.store(thread)
      if (resident.view.value.state == null) resident.preloadPaint()
      return
    }
    if (thread in forbidden.load()) return
    val existing = prefetched.load()
    if (existing != null && existing.thread == thread && !existing.isCancelled) return
    val slot = PrefetchedPaint(thread)
    prefetched.exchange(slot)?.cancel()
    config.storage.cache.readPaintAsync(config.owner, thread, parts.scope, config.onError, Paint::decode) { paint ->
      if (slot.isCancelled) return@readPaintAsync
      if (paint == null || paint.state.meta.id != thread) {
        slot.completeMiss()
        return@readPaintAsync
      }
      slot.attachedOwner()?.let { owner ->
        owner.deliverPaint(paint)
        return@readPaintAsync
      }
      val prepared = preparePaint(thread, paint, slot.modelOwner)
      slot.completePrepared(prepared)
    }
  }

  fun cancelPrefetch(thread: ThreadId? = null) {
    if ((thread == null || tapped.load() == thread) && tapped.exchange(null) != null) mailbox.post(Call.FingerLeft)
    val current = prefetched.load() ?: return
    if (thread != null && current.thread != thread) return
    if (prefetched.compareAndSet(current, null)) current.cancel()
  }

  internal fun seedPaint(thread: ThreadId, state: ThreadState) {
    if (shutdown.load() != null || state.meta.id != thread) return
    val current = threads.load() ?: return
    if (thread in current || thread in forbidden.load()) return
    val slot = PrefetchedPaint(thread)
    slot.completePrepared(preparePaint(thread, Paint(state, null), slot.modelOwner))
    prefetched.exchange(slot)?.cancel()
  }

  private fun takePrefetch(thread: ThreadId): PrefetchedPaint? {
    val current = prefetched.load() ?: return null
    if (current.thread != thread) return null
    return if (prefetched.compareAndSet(current, null)) current else null
  }

  private fun linkFreshness(): Freshness =
    when (wire.state.value) {
      LinkState.Online, LinkState.Connecting -> Freshness.Syncing
      else -> Freshness.Stale(StaleReason.Offline)
    }

  private fun preparePaint(thread: ThreadId, paint: Paint, modelOwner: Any): PreparedPaint {
    val label = labelOf(thread)
    val family = familyOf(thread)
    val freshness = linkFreshness()
    val receipts = outbox.receipts.value.values.filter { it.thread == thread }
    val presenter = ThreadPresenter(modelOwner, parts.bounds.unpresentedPatches, parts.bounds.inlineOpenBlockChars, parts.grant)
    var needsLane = false
    presenter.lane = { needsLane = true }
    presenter.leased(paint.state)
    val view = ThreadView(1, paint.state, ViewSource.Paint, freshness, emptyMap(), Subscription.NO_SESSION)
    val model = presenter.present(view, receipts, label, emptyList(), family)
    return PreparedPaint(paint, freshness, label, family, receipts, modelOwner, presenter, model, needsLane)
  }

  fun open(thread: ThreadId): ThreadLease? {
    val allowed = thread !in forbidden.load()
    var slot = if (allowed) takePrefetch(thread)?.takeUnless { it.isCancelled } else null
    if (!allowed) cancelPrefetch(thread)
    while (true) {
      val current = threads.load() ?: run {
        slot?.cancel()
        return null
      }
      var owner = current[thread]
      val created = owner == null
      val prepared = if (created) slot?.preparedOrNull() else null
      if (owner == null) {
        owner = newOwner(thread, prepared, slot?.modelOwner)
        if (slot?.isCancelled == false) owner.markPaintAsked()
        if (!threads.compareAndSet(current, current + (thread to owner))) {
          owner.discard()
          continue
        }
      }
      if (owner.tryLease()) {
        val lease = leaseIds.incrementAndFetch()
        mailbox.post(Call.Leased(owner, lease))
        if (created && allowed) {
          val pending = slot
          slot = null
          if (pending != null) {
            if (prepared == null) pending.attach(owner)
          } else {
            owner.preloadPaint()
          }
        } else {
          slot?.cancel()
          slot = null
        }
        return ThreadLease(owner, lease, config.front) { released -> released.unlease(); mailbox.post(Call.Released(released)) }
      }
      threads.compareAndSet(current, current - thread)
    }
  }

  private class PrefetchedPaint(val thread: ThreadId) {
    val modelOwner = Any()
    private val state = AtomicReference<Any?>(PENDING)

    val isCancelled: Boolean
      get() = state.load() === CANCELLED

    fun preparedOrNull(): PreparedPaint? = state.load() as? PreparedPaint

    fun attachedOwner(): ThreadOwner? = state.load() as? ThreadOwner

    fun cancel() {
      state.compareAndSet(PENDING, CANCELLED)
    }

    fun completeMiss() {
      when (val prev = state.exchange(MISS)) {
        is ThreadOwner -> prev.deliverPaint(null)
        else -> Unit
      }
    }

    fun completePrepared(prepared: PreparedPaint) {
      while (true) {
        when (val prev = state.load()) {
          PENDING -> if (state.compareAndSet(PENDING, prepared)) return
          is ThreadOwner -> {
            prev.deliverPaint(prepared.paint)
            return
          }
          else -> return
        }
      }
    }

    fun attach(owner: ThreadOwner) {
      while (true) {
        when (val prev = state.load()) {
          PENDING -> if (state.compareAndSet(PENDING, owner)) return
          is PreparedPaint -> {
            owner.deliverPaint(prev.paint)
            return
          }
          else -> {
            owner.deliverPaint(null)
            return
          }
        }
      }
    }

    private companion object {
      val PENDING = Any()
      val CANCELLED = Any()
      val MISS = Any()
    }
  }

  internal fun lifecycleChanged() {
    mailbox.post(Call.Lifecycle)
  }

  internal fun networkChanged() {
    mailbox.post(Call.NetworkChanged)
  }

  internal fun networkKnown() {
    mailbox.post(Call.NetworkKnown)
  }

  /** The user touched the screen with this host on it. A connection that went quiet is checked and a lost one is dialled again. */
  internal fun touched() = wire.touched()

  internal fun trimMemory(pressure: MemoryPressure) {
    mailbox.post(Call.TrimMemory(pressure))
  }

  internal val owners: Collection<ThreadOwner>
    get() = threads.load()?.values.orEmpty()

  internal fun shed() {
    mailbox.post(Call.Shed)
  }

  fun setScrollActive(active: Boolean) {
    if (scrolling.exchange(active) == active) return
    if (!active) scrollIdle()
  }

  internal fun scrollIdle() {
    mailbox.post(Call.ScrollIdle)
  }

  internal suspend fun saveDraft(thread: ThreadId, revision: Long, text: String): Boolean = config.storage.user.saveDraft(grant, thread, revision, text)

  internal suspend fun confirm(operation: OperationId): Boolean {
    val thread = outbox.receipts.value[operation]?.thread ?: return false
    val reopened = outbox.confirm(operation, thread).await()
    return reopened == Reopened.Going || reopened == Reopened.Waiting
  }

  /**
   * Stores what is unwritten, closes the socket and stops every owner. Closing twice is the same as
   * closing once: a later close, or a revocation, waits for the first one's writes. A close whose
   * caller is cancelled still finishes.
   */
  suspend fun close() = stop(Unwritten.Store)

  private suspend fun stop(unwritten: Unwritten) =
    withContext(NonCancellable) {
      val first = CompletableDeferred<Unit>()
      val done =
        if (shutdown.compareAndSet(null, first)) {
          job.invokeOnCompletion { first.complete(Unit) }
          mailbox.post(Call.Close(first, unwritten))
          first
        } else {
          checkNotNull(shutdown.load())
        }
      done.await()
      outbox.close()
      job.cancelAndJoin()
    }

  private fun start() {
    wire.ackWindow = config.ackWindow
    config.cacheFeed.listen(config.owner) { event -> mailbox.post(Call.FromCache(event)) }
    readShell()
    readMirror()
    scope.launch { outbox.receipts.collect { receipts -> mailbox.post(Call.Receipts(receipts)) } }
    scope.launch { outbox.awaited.collect { threads -> mailbox.post(Call.Awaited(threads)) } }
    scope.launch { wire.state.collect { threads.load()?.values?.forEach { if (it.isLeased) it.post(ThreadMessage.LinkMoved) } } }
    wire.start()
    mailbox.post(Call.Lifecycle)
  }

  private fun offTurn(work: suspend () -> Call?): Job = scope.launch { work()?.let(mailbox::post) }

  private fun offTurn(failed: (Exception) -> Call?, work: suspend () -> Call): Job =
    offTurn {
      try {
        work()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        failed(failure)
      }
    }

  private fun handle(call: Call) {
    when (call) {
      is Call.Leased -> if (isCurrent(call.owner)) leased(call.owner, call.lease)
      is Call.Released -> if (isCurrent(call.owner)) {
        val entry = residents[call.owner.thread]
        if (entry != null && entry.owner === call.owner && !call.owner.isLeased) {
          recordOpened(entry)
          entry.idleSinceMs = config.elapsedMs()
          call.owner.post(ThreadMessage.Flush)
          if (call.owner.isViewed) call.owner.post(ThreadMessage.Retained)
        }
        reconcile(trim = false)
      }
      Call.Lifecycle -> {
        val now = config.front()
        if (now.inFront) cameToFront(now.epoch) else leftFront()
      }
      Call.NetworkChanged -> networkChangedOnTurn(config.network())
      Call.NetworkKnown -> config.network().let { if (it != wire.networkAvailable) networkChangedOnTurn(it) }
      is Call.TrimMemory -> trimMemoryOnTurn(call.pressure)
      Call.Shed -> reconcile(trim = false)
      Call.ScrollIdle -> if (!closing && !scrolling.load() && !config.scrollActive()) {
        for (entry in residents.values) if (entry.owner.hasDeferredWrite) entry.owner.post(ThreadMessage.ScrollIdle)
      }
      is Call.FromOwner -> fromOwner(call.message)
      is Call.FromCache -> fromCache(call.event)
      is Call.MirrorRead -> {
        mirror.load(call.manifests)
        reconcile(trim = false)
      }
      Call.MirrorUnreadable -> {
        mirror.load(emptyMap())
        reconcile(trim = false)
      }
      is Call.Receipts -> {
        shellOwner.receipts(call.receipts.values)
        for (entry in residents.values) entry.owner.post(ThreadMessage.Receipts(call.receipts))
      }
      is Call.Awaited -> awaited(call.threads)
      is Call.SessionUp -> sessionUp(call.session)
      is Call.SessionDown -> sessionDown(call.session)
      is Call.SessionDoubted -> if (session === call.session) doubted(call.isDoubted)
      is Call.Opening -> askAhead(call.ask)
      is Call.GraceOver -> if (!inFront && call.leftFrontAt == leftFrontCount) {
        if (hotBackground) {
          hotBackground = false
          shellAttachedEpoch = NO_EPOCH
          shellOwner.detach()
          shellOwner.flush()
          for (entry in residents.values) entry.owner.post(ThreadMessage.Flush)
          reconcile(trim = false)
        }
        if (!config.metered() && config.screenOn() && wire.idle()) pauseIn(bounds.idleSocketMs, Call.IdleOver(leftFrontCount)) else wire.pause()
      }
      is Call.IdleOver -> if (!inFront && call.leftFrontAt == leftFrontCount) wire.pause()
      is Call.Expired -> if (call.atMs == expiryAtMs) {
        expiryAtMs = NO_EXPIRY
        reconcile(trim = false)
      }
      Call.FingerLeft -> reconcile(trim = false)
      Call.AheadWoke -> if (!closing) ahead?.woke()
      Call.LookForStale -> lookForStale()
      is Call.Close -> close(call.done, call.unwritten)
      is Call.Closed -> {
        call.done.complete(Unit)
        mailbox.stop()
      }
    }
    ahead?.lookOnceReady()
  }

  private fun isCurrent(owner: ThreadOwner): Boolean = threads.load()?.get(owner.thread) === owner

  private fun leased(owner: ThreadOwner, lease: Long) {
    ahead?.opened(owner.thread)
    tapped.store(null)
    if (!isCurrent(owner)) return
    val liveSession = session
    if (liveSession != null && config.elapsedMs() - liveSession.heardAtMs >= bounds.touchQuietMs) wire.check()
    val isNew = admitIfNew(owner)
    reconcile(trim = false)
    if (isNew && owner.thread !in forbidden.load()) owner.preloadPaint()
    owner.post(ThreadMessage.Opened(lease))
    residents[owner.thread]?.let { entry ->
      entry.label = labelOf(owner.thread)
      owner.post(ThreadMessage.Label(entry.label))
      entry.family = familyOf(owner.thread)
      owner.post(ThreadMessage.Family(entry.family))
    }
    if (isNew) owner.post(ThreadMessage.Receipts(outbox.receipts.value))
  }

  private fun recordOpened(entry: Entry) {
    if (entry.openedAtRecorded) return
    entry.openedAtRecorded = true
    val now = config.nowMs()
    val last = mirror.lastOpenedAtMs(entry.owner.thread)
    if (last != null && now - last in 0 until OPENED_THROTTLE_MS) return
    mirror.recordOpened(entry.owner.thread, now)
    config.storage.cache.opened(config.owner, entry.owner.thread, now)
  }

  private fun admitIfNew(owner: ThreadOwner): Boolean {
    val thread = owner.thread
    if (residents[thread]?.owner === owner) return false
    residents[thread] = Entry(owner)
    if (thread in forbidden.load()) owner.post(ThreadMessage.Refused)
    return true
  }

  private fun awaited(now: Set<ThreadId>) {
    if (closing) return
    for (thread in awaited) if (thread !in now) residents[thread]?.let { if (!it.owner.isLeased) it.idleSinceMs = config.elapsedMs() }
    awaited = now
    val admitted = ArrayList<ThreadOwner>()
    for (thread in now) {
      val owner = ownerOf(thread) ?: return
      if (admitIfNew(owner)) admitted += owner
    }
    reconcile(trim = false)
    for (owner in admitted) owner.post(ThreadMessage.Receipts(outbox.receipts.value))
  }

  private fun newOwner(thread: ThreadId, prepared: PreparedPaint? = null, modelOwner: Any? = null): ThreadOwner {
    val label = labelOf(thread)
    return ThreadOwner(thread, parts, outbox, ::linkFreshness, label, if (label == null) ThreadFamily.None else familyOf(thread), prepared, modelOwner)
  }

  private fun ownerOf(thread: ThreadId): ThreadOwner? {
    while (true) {
      val current = threads.load() ?: return null
      current[thread]?.let { return it }
      val owner = newOwner(thread)
      if (threads.compareAndSet(current, current + (thread to owner))) return owner
      owner.discard()
    }
  }

  private fun reconcile(trim: Boolean, attachShell: Boolean = false) {
    if (closing) return
    val now = config.elapsedMs()
    for (entry in residents.values.filter { level(it) == null }) evict(entry.owner.thread)
    val plan = Demand.settle(config.owner, config.residents, now, bounds, ::held, ::evict)
    if (trim && plan.trim != null) residents[plan.trim]?.owner?.post(ThreadMessage.Trim(plan.trimToBytes))
    scheduleExpiry(plan.nextExpiryAtMs)
    wire.isWatched = residents.values.any { it.owner.isLeased }
    val session = session ?: return
    val info = info ?: return
    for (entry in residents.values) if (goesFirst(entry)) stream(entry, session, info)
    if (attachShell && (inFront || hotBackground) && shellAttachedEpoch != epoch) {
      shellAttachedEpoch = epoch
      shellOwner.attach(session, epoch, info)
    }
    streamRest()
  }

  /** What is on screen, the list and what a waiting message needs get the network to themselves until the host answered them. */
  private fun streamRest() {
    val session = session ?: return
    val info = info ?: return
    for (entry in residents.values) if (!goesFirst(entry)) stream(entry, session, info)
  }

  private fun goesFirst(entry: Entry): Boolean = level(entry).let { it == DemandLevel.Foreground || it == DemandLevel.Awaited }

  private fun isFirstServed(): Boolean = shellOwner.servedOn == epoch && residents.values.none { goesFirst(it) && it.owner.servedOn != epoch }

  private fun held(): List<Resident> = residents.values.mapNotNull { entry -> level(entry)?.let { Resident(entry.owner.thread, it, entry.idleSinceMs, entry.bytes) } }

  private fun level(entry: Entry): DemandLevel? =
    when {
      entry.owner.isLeased -> DemandLevel.Foreground
      entry.owner.thread in awaited -> DemandLevel.Awaited
      entry.owner.isViewed -> DemandLevel.Retained
      ahead?.isReading(entry.owner.thread) == true || isLeaving(entry) -> DemandLevel.Ahead
      else -> null
    }

  private fun isWanted(entry: Entry): Boolean = level(entry)?.let { Demand.streams(it, inFront, hotBackground) } ?: false

  private fun isLeaving(entry: Entry): Boolean {
    val unstored = entry.leavesOnceStored ?: return false
    return entry.owner.thread == tapped.load() || (config.elapsedMs() < unstored.untilMs && mirror.durable(entry.owner.thread) == unstored.durable)
  }

  private fun stream(entry: Entry, session: SessionPort, info: ServerInfo) {
    val wanted = isWanted(entry)
    if (wanted && entry.attachedEpoch != epoch) {
      if (!mirror.isLoaded || !(goesFirst(entry) || isFirstServed())) return
      entry.attachedEpoch = epoch
      stale.asked(entry.owner.thread)
      entry.owner.attach(session, epoch, info, mirror.cursor(entry.owner.thread))
    } else if (!wanted && entry.attachedEpoch != NO_EPOCH) {
      entry.attachedEpoch = NO_EPOCH
      entry.owner.detach()
    }
  }

  private fun evict(thread: ThreadId): Boolean {
    val entry = residents[thread] ?: return false
    if (!entry.owner.tryRetire()) return false
    residents.remove(thread)
    stale.forget(thread)
    forget(entry.owner)
    entry.owner.post(ThreadMessage.Retire(null, Unwritten.Store))
    outbox.forget(thread)
    return true
  }

  private fun forget(owner: ThreadOwner) {
    while (true) {
      val current = threads.load() ?: return
      if (current[owner.thread] !== owner || threads.compareAndSet(current, current - owner.thread)) return
    }
  }

  private fun scheduleExpiry(atMs: Long?) {
    val next = atMs ?: NO_EXPIRY
    if (next == expiryAtMs) return
    expiry?.cancel()
    expiryAtMs = next
    if (atMs == null) return
    expiry =
      offTurn {
        delay(atMs - config.elapsedMs())
        Call.Expired(atMs)
      }
  }

  private fun fromOwner(message: EngineMessage) {
    when (message) {
      is EngineMessage.Write -> write(message.change, message.seq)
      is EngineMessage.ModelBytes -> {
        if (!isCurrent(message.owner)) return
        val entry = residents[message.owner.thread] ?: return
        if (entry.owner !== message.owner) return
        if (level(entry) != DemandLevel.Ahead) recordOpened(entry)
        val grew = message.bytes > entry.bytes
        entry.bytes = message.bytes
        reconcile(trim = grew)
      }
      is EngineMessage.BaseUnusable -> {
        mirror.forget(message.thread)
        write(CacheChange.ThreadUnresumable(config.owner, message.thread, config.storage.cacheRevisions.next()), Seq.None)
      }
      is EngineMessage.Hurry -> if (isCurrent(message.owner) && session == null && wire.isRunning) wire.hurry()
      is EngineMessage.Visit -> visit(message.owner, message.request)
      is EngineMessage.Listed -> {
        positions.apply(message.moves)
        if (message.moves.wentBack) {
          stale.restarted()
          ahead?.restarted(message.moves.restartedAt)
        }
        if (message.moves.threads.keys.any(residents::containsKey)) lookForStale()
      }
      is EngineMessage.Answered -> {
        if (!isCurrent(message.owner)) return
        val view = message.owner.view.value
        if (view.freshness == Freshness.Current) stale.answered(message.owner.thread, view.state?.cursor ?: Seq.None)
        ahead?.answered(message.owner.thread, view.freshness)
        ahead?.look()
        lookForStale()
      }
      EngineMessage.Served -> streamRest()
      EngineMessage.ShellPublished -> {
        ahead?.look()
        for (entry in residents.values) {
          if (!entry.owner.isLeased) continue
          val label = labelOf(entry.owner.thread)
          if (label != entry.label) {
            entry.label = label
            entry.owner.post(ThreadMessage.Label(label))
          }
          val family = familyOf(entry.owner.thread)
          if (family != entry.family) {
            entry.family = family
            entry.owner.post(ThreadMessage.Family(family))
          }
        }
      }
      is EngineMessage.Deleted -> {
        cancelPrefetch(message.thread)
        mirror.forget(message.thread)
        threads.load()?.get(message.thread)?.post(ThreadMessage.Deleted)
        write(CacheChange.ThreadDeleted(config.owner, message.thread, config.storage.cacheRevisions.next()), Seq.None)
      }
      is EngineMessage.Forbidden -> {
        forbidden.store(forbidden.load() + message.thread)
        threads.load()?.get(message.thread)?.post(ThreadMessage.Refused)
        write(CacheChange.ThreadDeleted(config.owner, message.thread, config.storage.cacheRevisions.next()), Seq.None)
      }
    }
  }

  private fun lookForStale() {
    if (closing) return
    stale.looking()
    for (entry in residents.values) {
      val view = entry.owner.view.value
      val state = view.state ?: continue
      if (entry.attachedEpoch != epoch || view.currentOn != epoch || view.freshness != Freshness.Current) continue
      if (stale.isBehind(entry.owner.thread, state.cursor)) entry.owner.post(ThreadMessage.AskAgain(positions.named(entry.owner.thread)))
    }
    val atMs = stale.nextLookAtMs
    if (atMs == staleLookAtMs) return
    staleLook?.cancel()
    staleLookAtMs = atMs
    staleLook =
      atMs?.let {
        offTurn {
          delay(it - config.elapsedMs())
          Call.LookForStale
        }
      }
  }

  private inner class AheadPort : ReadAhead.Port {
    override val list: ShellView
      get() = shellOwner.view.value

    override val patches: Map<String, List<RowPatch>>
      get() = shellOwner.threads.patches

    override val asks: ChildAsks
      get() = shellOwner.asks.at(list.state?.threads)

    override val nowMs: Long
      get() = config.nowMs()

    override val elapsedMs: Long
      get() = config.elapsedMs()

    override val isSettled: Boolean
      get() =
        !closing && inFront && session != null && info != null && mirror.isLoaded && list.freshness == Freshness.Current &&
          residents.values.count { it.leavesOnceStored != null && level(it) == DemandLevel.Ahead } < UNSTORED_AT_ONCE &&
          residents.values.none { it.owner.isLeased && it.owner.view.value.freshness.let { fresh -> fresh == Freshness.Syncing || fresh is Freshness.Stale } }

    override fun isHeld(thread: ThreadId): Boolean = (isResident(thread) && residents[thread]?.let(::level) != DemandLevel.Ahead) || thread in forbidden.load()

    override fun stored(thread: ThreadId): Seq = mirror.durable(thread)

    private fun isResident(thread: ThreadId): Boolean = threads.load()?.containsKey(thread) != false

    override fun begin(thread: ThreadId): Boolean = !isResident(thread) && config.residents.hasRoom() && ownerOf(thread)?.let(::admitIfNew) == true

    override fun admitted(thread: ThreadId) {
      reconcile(trim = false)
      residents[thread]?.owner?.post(ThreadMessage.Receipts(outbox.receipts.value))
    }

    override fun ended(thread: ThreadId, rank: Int?) {
      val entry = residents[thread]
      val held = entry?.owner?.view?.value?.state?.cursor ?: Seq.None
      val durable = mirror.durable(thread)
      if (entry != null && rank != null) {
        val isNew = held.isKnown && held != durable
        if (isNew) {
          config.storage.cache.opened(config.owner, thread, config.nowMs() - READ_AHEAD_COUNTS_AS_OPENED_AGO_MS - rank * EACH_RANK_AGO_MS)
          entry.owner.post(ThreadMessage.Flush)
          offTurn {
            delay(STORES_WITHIN_MS)
            Call.Shed
          }
        }
        entry.leavesOnceStored = Unstored(durable, if (isNew) config.elapsedMs() + STORES_WITHIN_MS else 0)
      }
      reconcile(trim = false)
    }

    override fun wake(afterMs: Long): Job =
      offTurn {
        delay(afterMs)
        Call.AheadWoke
      }
  }

  /** What [thread] or a child below it waits on the user for. */
  fun waitsFor(thread: ThreadId): Flow<ChildAsk?> = shell.map { shellOwner.asks.at(it.state?.threads).within(thread) }

  /** Where [thread] works now, or null while the thread list does not hold it. */
  fun folderOf(thread: ThreadId): Flow<ThreadFolder?> =
    shell.map { view ->
      val summary = view.state?.threads?.get(thread.value) ?: return@map null
      val project = view.state.projects[summary.projectId.value]
      (summary.worktreePath ?: project?.workspaceRoot)?.let { ThreadFolder(it, project?.title, summary.branch, isConfirmed = view.freshness == Freshness.Current) }
    }

  private fun familyOf(thread: ThreadId): ThreadFamily = shellOwner.asks.at(shellOwner.view.value.state?.threads).family(config.owner.env, thread)

  private fun labelOf(thread: ThreadId): ThreadLabel? {
    val state = shellOwner.view.value.state ?: return null
    val summary = state.threads[thread.value] ?: return null
    if (thread in forbidden.load() || summary.deletedAt.isPresent) return null
    val project = state.projects[summary.projectId.value]
    return ThreadLabel(summary.title, project?.title, project?.workspaceRoot)
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun visit(owner: ThreadOwner, request: VisitRequest) {
    val live = session
    val goes =
      live != null && isCurrent(owner) && grant.isCurrent && epoch == request.session && request.visible.holds() &&
        config.front().epoch == request.front && ThreadGate.visit(owner.view.value, epoch)
    if (!goes) {
      owner.post(ThreadMessage.Visited(request, left = false))
      return
    }
    val outcome = live.commands.dispatch(CommandWire.visit(outbox.freshId(), owner.thread, isoInstant(request.visitedAt.epochMs)))
    outcome.invokeOnCompletion { failure -> owner.post(ThreadMessage.Visited(request, left = failure == null && outcome.getCompleted() is DispatchOutcome.Accepted)) }
  }

  private fun write(change: CacheChange, seq: Seq) {
    mirror.submitted(change, seq)
    config.storage.cache.submit(change)
  }

  private fun fromCache(event: CacheEvent) {
    if (event == CacheEvent.Lagged) {
      readMirror()
      shellOwner.writeLost()
      return
    }
    for (thread in mirror.event(event)) residents[thread]?.let { entry ->
      entry.leavesOnceStored = null
      entry.owner.post(ThreadMessage.WriteLost)
    }
    if (event is CacheEvent.Durable) (event.key.resource as? CacheResource.Thread)?.let { if (mirror.durable(it.id).isKnown) ahead?.stored(it.id) }
    if (event is CacheEvent.Evicted) (event.key.resource as? CacheResource.Thread)?.let { ahead?.dropped(it.id) }
    if (residents.values.any { it.leavesOnceStored != null && level(it) == null }) reconcile(trim = false)
    val shellKey = CacheKey(config.owner, CacheResource.Shell)
    val shellLost =
      when (event) {
        is CacheEvent.WriteFailed -> shellKey in event.keys
        is CacheEvent.Evicted -> event.key == shellKey
        is CacheEvent.Unreadable -> event.key == shellKey
        else -> false
      }
    if (shellLost) shellOwner.writeLost()
  }

  private fun readShell() {
    config.storage.cache.readShellAsync(config.owner, parts.scope, shellOwner::storedLoadedOffMain)
  }

  private fun readMirror() {
    mirror.reading()
    offTurn({ failure ->
      config.onError(failure)
      Call.MirrorUnreadable
    }) {
      Call.MirrorRead(config.storage.cache.manifests(config.owner))
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun sessionUp(opened: SessionPort) {
    if (closing || opened.info.isCancelled) return
    val known = opened.info.getCompleted()
    epoch++
    session = opened
    info = known
    wire.ackWindow = lazyOf(known.ackWindow ?: 1)
    forms.host(known.build)
    live.value = opened
    outbox.connect(CommandPort { payload -> wire.check(); opened.commands.dispatch(payload) }, epoch)
    reconcile(trim = false, attachShell = true)
  }

  private fun askAhead(ask: (StreamAsk) -> Unit) {
    if (closing) return
    if (mirror.isLoaded) for (entry in residents.values) if (goesFirst(entry) && isWanted(entry)) entry.owner.askAhead(ask, mirror.cursor(entry.owner.thread))
    if (inFront || hotBackground) shellOwner.askAhead(ask)
  }

  private fun doubted(isDoubted: Boolean) {
    for (entry in residents.values) entry.owner.doubted(epoch, isDoubted)
    shellOwner.doubted(epoch, isDoubted)
  }

  private fun sessionDown(closed: SessionPort) {
    if (session !== closed) return
    ahead?.stop()
    session = null
    shellAttachedEpoch = NO_EPOCH
    live.value = null
    info = null
    outbox.disconnect()
    shellOwner.sessionLost(epoch)
    for (entry in residents.values) {
      entry.attachedEpoch = NO_EPOCH
      entry.owner.sessionLost(epoch)
    }
  }

  private fun hasExecutingForegroundRun(): Boolean =
    residents.values.any { it.owner.isLeased && it.owner.view.value.state?.runs?.any { run -> run.status.isExecuting } == true }

  private fun backgroundGraceWindowMs(): Long =
    if (hasExecutingForegroundRun()) {
      if (config.screenOn()) bounds.activeBackgroundGraceMs else bounds.lockedRunningGraceMs
    } else {
      bounds.backgroundGraceMs
    }

  private fun leftFront() {
    if (!inFront) return
    ahead?.stop()
    inFront = false
    wire.inFront = false
    cancelPrefetch()
    val graceMs = if (session == null) minOf(bounds.backgroundGraceMs, OFFLINE_BACKGROUND_GRACE_MS) else backgroundGraceWindowMs()
    val keepHot = graceMs > 0L && session != null
    hotBackground = keepHot
    if (!keepHot) {
      shellAttachedEpoch = NO_EPOCH
      shellOwner.detach()
    }
    shellOwner.flush()
    for (entry in residents.values) entry.owner.post(ThreadMessage.Flush)
    reconcile(trim = false)
    pauseIn(graceMs, Call.GraceOver(++leftFrontCount))
  }

  private fun pauseIn(ms: Long, over: Call) {
    grace?.cancel()
    grace =
      offTurn {
        delay(ms)
        over
      }
  }

  private fun cameToFront(interval: Long) {
    val wasInFront = inFront
    if (!wasInFront && !closing) {
      hotBackground = false
      inFront = true
      wire.inFront = true
      grace?.cancel()
      grace = null
      reachHost(resuming = true)
      reconcile(trim = false, attachShell = true)
    }
    if (interval != frontEpoch) {
      frontEpoch = interval
      for (entry in residents.values) if (entry.owner.isLeased) entry.owner.post(ThreadMessage.Front(interval))
    }
  }

  private fun networkChangedOnTurn(available: Boolean) {
    if (closing) return
    wire.setNetwork(available)
    if (available && inFront) reachHost()
  }

  private fun reachHost(resuming: Boolean = false) {
    when {
      !wire.isRunning -> wire.start()
      session == null -> wire.hurry()
      else -> wire.check(resuming)
    }
  }

  private fun trimMemoryOnTurn(pressure: MemoryPressure) {
    if (closing) return
    if (pressure == MemoryPressure.Low) config.ahead?.pressed()
    ahead?.stop()
    cancelPrefetch()
    val retained = residents.values.filter { level(it) == DemandLevel.Retained }.sortedBy { it.idleSinceMs }
    val keep = if (pressure == MemoryPressure.Background) minOf(bounds.maxResident, 4) else 0
    val dropCount = (retained.size - keep).coerceAtLeast(0)
    for (index in 0 until dropCount) evict(retained[index].owner.thread)
    for (index in dropCount until retained.size) retained[index].owner.post(ThreadMessage.TrimPresentation)
    reconcile(trim = false)
  }

  private fun close(done: CompletableDeferred<Unit>, unwritten: Unwritten) {
    ahead?.stop()
    closing = true
    cancelPrefetch()
    config.residents.remove(config.owner)
    config.cacheFeed.leave(config.owner)
    expiry?.cancel()
    grace?.cancel()
    grace = null
    wire.pause()
    val owners = threads.exchange(null).orEmpty()
    val stored = ArrayList<CompletableDeferred<Unit>>(owners.size + 1)
    for (owner in owners.values) {
      owner.tryRetire()
      stored += CompletableDeferred<Unit>().also { owner.post(ThreadMessage.Retire(it, unwritten)) }
    }
    stored += CompletableDeferred<Unit>().also { shellOwner.close(it, unwritten) }
    residents.clear()
    offTurn {
      stored.awaitAll()
      Call.Closed(done)
    }
  }
}
