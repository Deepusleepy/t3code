package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.outbox.DispatchGuard
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.TargetEvidence
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.ThreadManifest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class EngineConfig(
  val owner: Owner,
  val storage: Storage,
  val cacheFeed: CacheFeed,
  val connector: SessionConnector,
  val fills: FillPort,
  val scope: CoroutineScope,
  val dispatchers: EngineDispatchers,
  val nowMs: () -> Long,
  val faults: FaultSink,
  val onError: (Throwable) -> Unit,
  val bounds: EngineBounds = EngineBounds(),
  val limits: StreamLimits = StreamLimits(),
  /** The acknowledgement window the host's descriptor advertised, or 1 when it named none. */
  val ackWindow: Int = 1,
)

/** A hold on one thread from touch-down. While any lease is held the thread stays resident and subscribed. */
@OptIn(ExperimentalAtomicApi::class)
class ThreadLease internal constructor(private val owner: ThreadOwner, private val released: (ThreadOwner) -> Unit) {
  private val open = AtomicBoolean(true)

  val thread: ThreadId
    get() = owner.thread

  val view: StateFlow<ThreadView>
    get() = owner.view

  /** Checks [intent] against the thread as it is now and, only if it still applies, hands it to the outbox in the same step. */
  suspend fun submit(intent: ThreadIntent): IntentResult = owner.submit(intent)

  fun loadOlder() = owner.loadOlder()

  fun release() {
    if (open.exchange(false)) released(owner)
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
 * one is closed.
 */
@OptIn(ExperimentalAtomicApi::class)
class EnvironmentEngine private constructor(private val config: EngineConfig, private val threads: AtomicReference<Map<ThreadId, ThreadOwner>>, private val outbox: Outbox, private val job: Job) {
  companion object {
    /** Loads the grant's stored operations, starts the link and reads the cache manifests once. */
    suspend fun open(config: EngineConfig): EnvironmentEngine {
      val job = SupervisorJob(config.scope.coroutineContext[Job])
      val threads = AtomicReference<Map<ThreadId, ThreadOwner>>(emptyMap())
      val guard = DispatchGuard { thread, run, session -> evidence(threads.load()[thread]?.view?.value, run, session) }
      val outbox =
        try {
          Outbox.open(config.owner.env, config.owner.gen, config.storage.user, CoroutineScope(config.scope.coroutineContext + job + config.dispatchers.engine), config.nowMs, config.onError, guard)
        } catch (failure: Throwable) {
          job.cancel()
          throw failure
        }
      return EnvironmentEngine(config, threads, outbox, job).also { it.start() }
    }

    /**
     * What one published view proves about [run] for a message that would leave on [session]. Only a
     * view current on that very session lets it go. A run shown ended stays ended however old the
     * view is. Anything else, a thread not in memory included, settles nothing yet.
     */
    internal fun evidence(view: ThreadView?, run: RunId, session: Long): TargetEvidence {
      if (view == null) return TargetEvidence.Unsettled
      if (view.freshness == Freshness.Deleted || view.freshness == Freshness.Forbidden) return TargetEvidence.Gone(Outbox.TARGET_THREAD_GONE)
      val status = if (view.source == ViewSource.Live) view.state?.runs?.get(run.value)?.status else null
      return when {
        view.currentOn == session && session != Subscription.NO_SESSION -> if (status?.isActive == true) TargetEvidence.Holds else TargetEvidence.Gone(Outbox.TARGET_RUN_ENDED)
        status != null && !status.isActive -> TargetEvidence.Gone(Outbox.TARGET_RUN_ENDED)
        else -> TargetEvidence.Unsettled
      }
    }

    private const val NO_EPOCH = 0L
    private const val NO_EXPIRY = -1L
  }

  private class Entry(val owner: ThreadOwner) {
    var idleSinceMs = 0L
    var bytes = 0L
    var attachedEpoch = NO_EPOCH
  }

  private sealed interface Call {
    class Leased(val owner: ThreadOwner) : Call

    class Released(val owner: ThreadOwner) : Call

    class InFront(val inFront: Boolean) : Call

    class FromOwner(val message: EngineMessage) : Call

    class FromCache(val event: CacheEvent) : Call

    /** [manifests] is null when the read failed. */
    class MirrorRead(val manifests: Map<ThreadId, ThreadManifest>?) : Call

    class Receipts(val receipts: Map<OperationId, Receipt>) : Call

    class Awaited(val threads: Set<ThreadId>) : Call

    class SessionUp(val session: SessionPort) : Call

    class SessionDown(val session: SessionPort) : Call

    class HostSaid(val session: SessionPort, val info: ServerInfo) : Call

    class Probed(val session: SessionPort, val alive: Boolean) : Call

    class GraceOver(val leftFrontAt: Long) : Call

    class Expired(val atMs: Long) : Call

    class Close(val done: CompletableDeferred<Unit>) : Call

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
  private val forms = FormLedger()
  private val parts =
    EngineParts(
      config.owner, forms, AttemptIds(), config.limits, bounds, config.nowMs, config.faults, config.onError,
      CoroutineScope(config.scope.coroutineContext + job), config.dispatchers, config.storage, config.fills,
    ) { message -> mailbox.post(Call.FromOwner(message)) }
  private val shellOwner = ShellOwner(parts)
  private val wire =
    Link(
      config.connector, bounds, config.nowMs, scope,
      object : LinkEvents {
        override fun up(session: SessionPort) {
          mailbox.post(Call.SessionUp(session))
        }

        override fun down(session: SessionPort) {
          mailbox.post(Call.SessionDown(session))
        }
      },
    )
  private val residents = LinkedHashMap<ThreadId, Entry>()
  private val mirror = CacheMirror(config.owner)
  private val forbidden = HashSet<ThreadId>()
  private var awaited: Set<ThreadId> = emptySet()
  private var session: SessionPort? = null
  private var epoch = NO_EPOCH
  private var info: ServerInfo? = null
  private var probing: SessionPort? = null
  private var inFront = true
  private var leftFrontCount = 0L
  private var closing = false
  private var expiry: Job? = null
  private var expiryAtMs = NO_EXPIRY

  val owner: Owner
    get() = config.owner

  val shell: StateFlow<ShellView>
    get() = shellOwner.view

  val link: StateFlow<LinkState>
    get() = wire.state

  /** The local outcome of every message and control of this grant. */
  val receipts: StateFlow<Map<OperationId, Receipt>>
    get() = outbox.receipts

  /**
   * Makes [thread] resident and, when a session is up, puts its subscribe on the wire after one
   * hand-off to the engine's pool, before any storage work. Only the first open of a process can
   * wait on storage, for the one read of the grant's stored cursors that starts with the engine.
   * It may be called from the main thread. A lease taken after [close] shows nothing and refuses
   * every intent.
   */
  fun open(thread: ThreadId): ThreadLease {
    while (true) {
      val current = threads.load()
      var owner = current[thread]
      if (owner == null) {
        owner = ThreadOwner(thread, parts, outbox)
        if (!threads.compareAndSet(current, current + (thread to owner))) {
          owner.discard()
          continue
        }
      }
      if (owner.tryLease()) {
        mailbox.post(Call.Leased(owner))
        return ThreadLease(owner) { released -> released.unlease(); mailbox.post(Call.Released(released)) }
      }
      threads.compareAndSet(current, current - thread)
    }
  }

  /** The app came to the front. A socket kept through the background is probed before it is trusted, and a wait before the next connect ends. */
  fun foreground() {
    mailbox.post(Call.InFront(true))
  }

  /** The app left the front. Unwritten state is stored, recently viewed threads stop streaming, and the socket stays for a grace period. */
  fun background() {
    mailbox.post(Call.InFront(false))
  }

  /** Saves only a revision newer than the one stored or sent, so a save that arrives late changes nothing. */
  suspend fun saveDraft(thread: ThreadId, revision: Long, text: String): Boolean = config.storage.user.saveDraft(config.owner.env, thread, revision, text)

  /** Releases a message held from an older grant or from the old app. A decision the old app queued is never released. */
  suspend fun confirm(operation: OperationId): Boolean = outbox.confirm(operation).await()

  suspend fun discard(operation: OperationId): Boolean = outbox.discard(operation).await()

  /** Stores what is unwritten, closes the socket and stops every owner. */
  suspend fun close() {
    val done = CompletableDeferred<Unit>()
    mailbox.post(Call.Close(done))
    done.await()
    outbox.close()
    job.cancelAndJoin()
  }

  private fun start() {
    wire.ackWindow = config.ackWindow
    config.cacheFeed.listen(config.owner) { event -> mailbox.post(Call.FromCache(event)) }
    shellOwner.loadPaint()
    readMirror()
    scope.launch { outbox.receipts.collect { receipts -> mailbox.post(Call.Receipts(receipts)) } }
    scope.launch { outbox.awaited.collect { threads -> mailbox.post(Call.Awaited(threads)) } }
    wire.start()
  }

  private fun handle(call: Call) {
    when (call) {
      is Call.Leased -> leased(call.owner)
      is Call.Released -> {
        val entry = residents[call.owner.thread]
        if (entry != null && entry.owner === call.owner && !call.owner.isLeased) {
          entry.idleSinceMs = config.nowMs()
          call.owner.flush()
        }
        reconcile(trim = false)
      }
      is Call.InFront -> if (call.inFront) cameToFront() else leftFront()
      is Call.FromOwner -> fromOwner(call.message)
      is Call.FromCache -> fromCache(call.event)
      is Call.MirrorRead -> {
        mirror.load(call.manifests ?: emptyMap())
        reconcile(trim = false)
      }
      is Call.Receipts -> for (entry in residents.values) entry.owner.receipts(call.receipts)
      is Call.Awaited -> awaited(call.threads)
      is Call.SessionUp -> sessionUp(call.session)
      is Call.SessionDown -> sessionDown(call.session)
      is Call.HostSaid -> hostSaid(call.session, call.info)
      is Call.Probed -> probed(call.session, call.alive)
      is Call.GraceOver -> if (!inFront && call.leftFrontAt == leftFrontCount) wire.pause()
      is Call.Expired -> if (call.atMs == expiryAtMs) {
        expiryAtMs = NO_EXPIRY
        reconcile(trim = false)
      }
      is Call.Close -> close(call.done)
      is Call.Closed -> {
        call.done.complete(Unit)
        mailbox.stop()
      }
    }
  }

  private fun leased(owner: ThreadOwner) {
    if (closing) return
    val isNew = admit(owner)
    config.storage.cache.opened(config.owner, owner.thread, config.nowMs())
    reconcile(trim = false)
    owner.opened()
    if (isNew) owner.receipts(outbox.receipts.value)
  }

  /** Makes [owner] the resident of its thread. True when it was not. A thread this grant was refused is told so before anything can ask for it. */
  private fun admit(owner: ThreadOwner): Boolean {
    val thread = owner.thread
    if (residents[thread]?.owner === owner) return false
    residents[thread] = Entry(owner)
    if (thread in forbidden) owner.refused()
    return true
  }

  /** Threads a message waits on become resident and subscribed with no screen open; one that is no longer waited on stays for a while like any thread viewed a moment ago. */
  private fun awaited(now: Set<ThreadId>) {
    if (closing) return
    for (thread in awaited) if (thread !in now) residents[thread]?.let { if (!it.owner.isLeased) it.idleSinceMs = config.nowMs() }
    awaited = now
    val admitted = ArrayList<ThreadOwner>()
    for (thread in now) {
      val owner = ownerOf(thread)
      if (admit(owner)) admitted += owner
    }
    reconcile(trim = false)
    for (owner in admitted) owner.receipts(outbox.receipts.value)
  }

  private fun ownerOf(thread: ThreadId): ThreadOwner {
    while (true) {
      val current = threads.load()
      current[thread]?.let { return it }
      val owner = ThreadOwner(thread, parts, outbox)
      if (threads.compareAndSet(current, current + (thread to owner))) return owner
      owner.discard()
    }
  }

  private fun reconcile(trim: Boolean) {
    val now = config.nowMs()
    val plan = Demand.plan(residents.values.map { Resident(it.owner.thread, level(it), it.idleSinceMs, it.bytes) }, now, bounds)
    for (thread in plan.evict) evict(thread)
    if (trim && plan.trim != null) residents[plan.trim]?.owner?.trim(plan.trimToBytes)
    scheduleExpiry(plan.nextExpiryAtMs)
    val session = session
    if (session == null || !mirror.isLoaded) return
    for (entry in residents.values) if (entry.owner.isLeased) stream(entry, session)
    for (entry in residents.values) if (!entry.owner.isLeased) stream(entry, session)
  }

  private fun level(entry: Entry): DemandLevel =
    when {
      entry.owner.isLeased -> DemandLevel.Foreground
      entry.owner.thread in awaited -> DemandLevel.Awaited
      else -> DemandLevel.Retained
    }

  private fun stream(entry: Entry, session: SessionPort) {
    val wanted = Demand.streams(level(entry), inFront)
    if (wanted && entry.attachedEpoch != epoch) {
      entry.attachedEpoch = epoch
      entry.owner.attach(session, epoch, info, mirror.durable(entry.owner.thread))
    } else if (!wanted && entry.attachedEpoch != NO_EPOCH) {
      entry.attachedEpoch = NO_EPOCH
      entry.owner.detach()
    }
  }

  private fun evict(thread: ThreadId) {
    val entry = residents[thread] ?: return
    if (!entry.owner.tryRetire()) return
    residents.remove(thread)
    forget(entry.owner)
    entry.owner.retire(null)
    outbox.forget(thread)
  }

  private fun forget(owner: ThreadOwner) {
    while (true) {
      val current = threads.load()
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
      scope.launch {
        delay(atMs - config.nowMs())
        mailbox.post(Call.Expired(atMs))
      }
  }

  private fun fromOwner(message: EngineMessage) {
    when (message) {
      is EngineMessage.Write -> write(message.change, message.seq)
      is EngineMessage.ModelBytes -> {
        val entry = residents[message.thread] ?: return
        val grew = message.bytes > entry.bytes
        entry.bytes = message.bytes
        reconcile(trim = grew)
      }
      is EngineMessage.BaseUnusable -> mirror.forget(message.thread)
      is EngineMessage.Forbidden -> {
        forbidden += message.thread
        write(CacheChange.ThreadDeleted(config.owner, message.thread, config.storage.cacheRevisions.next()), Seq.None)
      }
    }
  }

  private fun write(change: CacheChange, seq: Seq) {
    mirror.submitted(change, seq)
    config.storage.cache.submit(change)
  }

  private fun fromCache(event: CacheEvent) {
    if (event == CacheEvent.Lagged) {
      readMirror()
      return
    }
    for (thread in mirror.event(event)) residents[thread]?.owner?.writeLost()
    if (event is CacheEvent.WriteFailed && event.keys.any { it.owner == config.owner && it.resource == CacheResource.Shell }) shellOwner.writeLost()
  }

  private fun readMirror() {
    mirror.reading()
    scope.launch {
      val manifests =
        try {
          config.storage.cache.manifests(config.owner)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          config.onError(failure)
          null
        }
      mailbox.post(Call.MirrorRead(manifests))
    }
  }

  private fun sessionUp(opened: SessionPort) {
    epoch++
    session = opened
    info = null
    outbox.connect(opened.commands, epoch)
    shellOwner.attach(opened, epoch, null)
    reconcile(trim = false)
    scope.launch {
      val known =
        try {
          opened.info.await()
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          opened.close()
          return@launch
        }
      mailbox.post(Call.HostSaid(opened, known))
    }
  }

  private fun hostSaid(from: SessionPort, known: ServerInfo) {
    if (session !== from) return
    info = known
    wire.ackWindow = known.ackWindow ?: 1
    forms.host(known.build)
    shellOwner.serverInfo(epoch, known)
    for (entry in residents.values) if (entry.attachedEpoch == epoch) entry.owner.serverInfo(epoch, known)
  }

  private fun sessionDown(closed: SessionPort) {
    if (session !== closed) return
    session = null
    info = null
    outbox.disconnect()
    shellOwner.sessionLost(epoch)
    for (entry in residents.values) {
      entry.attachedEpoch = NO_EPOCH
      entry.owner.sessionLost(epoch)
    }
  }

  private fun leftFront() {
    if (!inFront) return
    inFront = false
    shellOwner.flush()
    for (entry in residents.values) entry.owner.flush()
    reconcile(trim = false)
    val left = ++leftFrontCount
    scope.launch {
      delay(bounds.backgroundGraceMs)
      mailbox.post(Call.GraceOver(left))
    }
  }

  private fun cameToFront() {
    if (inFront || closing) return
    inFront = true
    val held = session
    when {
      !wire.isRunning -> wire.start()
      held == null -> wire.hurry()
      probing !== held -> {
        probing = held
        scope.launch { mailbox.post(Call.Probed(held, held.probe(bounds.probeMs))) }
      }
    }
    reconcile(trim = false)
  }

  /** One probe per session at a time: coming to the front again while it is out waits for the same answer. */
  private fun probed(held: SessionPort, alive: Boolean) {
    if (probing === held) probing = null
    if (alive || session !== held) return
    wire.hurry()
    held.close()
  }

  private fun close(done: CompletableDeferred<Unit>) {
    closing = true
    config.cacheFeed.leave(config.owner)
    expiry?.cancel()
    wire.pause()
    val stored = ArrayList<CompletableDeferred<Unit>>(residents.size + 1)
    for (entry in residents.values) {
      entry.owner.tryRetire()
      stored += CompletableDeferred<Unit>().also(entry.owner::retire)
    }
    stored += CompletableDeferred<Unit>().also(shellOwner::close)
    residents.clear()
    threads.store(emptyMap())
    scope.launch {
      stored.awaitAll()
      mailbox.post(Call.Closed(done))
    }
  }
}
