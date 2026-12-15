package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.DispatchGuard
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.TargetRun
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * The sync engine of one grant on one host. It owns the link, the session epoch, what the host said
 * about itself, which threads are wanted and resident, and the connection between the outbox and the
 * session. It never holds a thread's state: each resident thread has its own owner, and the engine
 * only decides which of them exist and which of them are subscribed. A grant that is paired again
 * gets a new engine; this one is closed.
 */
@OptIn(ExperimentalAtomicApi::class)
class EnvironmentEngine private constructor(private val config: EngineConfig, private val threads: AtomicReference<Map<ThreadId, ThreadOwner>>, private val outbox: Outbox, job: Job) {
  companion object {
    /** Loads the grant's stored operations, starts the link and reads the cache manifests once. */
    suspend fun open(config: EngineConfig): EnvironmentEngine {
      val job = SupervisorJob(config.scope.coroutineContext[Job])
      val threads = AtomicReference<Map<ThreadId, ThreadOwner>>(emptyMap())
      val guard = DispatchGuard { thread, run -> targetRun(threads.load()[thread], run) }
      val outbox =
        try {
          Outbox.open(config.owner.env, config.storage.user, CoroutineScope(config.scope.coroutineContext + job + config.dispatchers.engine), config.nowMs, config.onError, guard = guard)
        } catch (failure: Throwable) {
          job.cancel()
          throw failure
        }
      return EnvironmentEngine(config, threads, outbox, job).also { it.start() }
    }

    /**
     * What the thread's owner can say about [run] right now. A wanted thread that is not current yet is
     * about to be: the outbox only asks while a session is up, and every wanted thread is asked for on it.
     */
    private fun targetRun(owner: ThreadOwner?, run: RunId): TargetRun {
      val view = owner?.view?.value ?: return TargetRun.Unknown
      val freshness = view.freshness
      if (freshness == Freshness.Deleted) return TargetRun.Ended
      val active = if (view.source == ViewSource.Live) view.state?.runs?.get(run.value)?.status?.isActive else null
      return when {
        active == false -> TargetRun.Ended
        freshness == Freshness.Syncing || (freshness is Freshness.Stale && freshness.reason != StaleReason.Paused) -> TargetRun.Unsettled
        active == true && freshness == Freshness.Current -> TargetRun.Active
        else -> TargetRun.Unknown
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

  private sealed interface Call

  private class Leased(val owner: ThreadOwner) : Call

  private class Released(val owner: ThreadOwner) : Call

  private class InFront(val inFront: Boolean) : Call

  private class FromOwner(val message: EngineMessage) : Call

  private class FromCache(val event: CacheEvent) : Call

  private class Close(val done: CompletableDeferred<Unit>) : Call

  private class Closed(val done: CompletableDeferred<Unit>) : Call

  private val bounds = config.bounds
  private val scope = CoroutineScope(config.scope.coroutineContext + job + config.dispatchers.engine.limitedParallelism(1))
  private val mailbox = Channel<Call>(Channel.UNLIMITED)
  private val forms = FormLedger()
  private val parts =
    EngineParts(
      config.owner, forms, AttemptIds(), config.limits, bounds, config.nowMs, config.faults, config.onError,
      CoroutineScope(config.scope.coroutineContext + job), config.dispatchers, config.storage, config.fills,
    ) { message -> mailbox.trySend(FromOwner(message)) }
  private val shellOwner = ShellOwner(parts)
  private val residents = LinkedHashMap<ThreadId, Entry>()
  private val mirror = CacheMirror(config.owner)
  private val linkState = MutableStateFlow<LinkState>(LinkState.Connecting)
  private val engineJob = job
  private var session: SessionPort? = null
  private var epoch = 0L
  private var info: ServerInfo? = null
  private var ackWindow = config.ackWindow
  private var inFront = true
  private var reconnectAtOnce = false
  private var closing = false
  private var linkJob: Job? = null
  private var grace: Job? = null
  private var expiry: Job? = null
  private var expiryAtMs = NO_EXPIRY

  val owner: Owner
    get() = config.owner

  val shell: StateFlow<ShellView>
    get() = shellOwner.view

  val link: StateFlow<LinkState> = linkState.asStateFlow()

  /** The local outcome of every message and control of this grant. */
  val receipts: StateFlow<Map<OperationId, Receipt>>
    get() = outbox.receipts

  /** Makes [thread] resident and puts its subscribe on the wire in the same breath when a session is up. */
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
        owner.start()
      }
      if (owner.tryLease()) {
        mailbox.trySend(Leased(owner))
        return ThreadLease(owner) { released -> released.unlease(); mailbox.trySend(Released(released)) }
      }
      threads.compareAndSet(current, current - thread)
    }
  }

  /** The app came to the front. A socket kept through the background is probed before it is trusted. */
  fun foreground() {
    mailbox.trySend(InFront(true))
  }

  /** The app left the front. Unwritten state is stored, recently viewed threads stop streaming, and the socket stays for a grace period. */
  fun background() {
    mailbox.trySend(InFront(false))
  }

  /** Saves only a revision newer than the one stored or sent, so a save that arrives late changes nothing. */
  suspend fun saveDraft(thread: ThreadId, revision: Long, text: String): Boolean = config.storage.user.saveDraft(config.owner.env, thread, revision, text)

  suspend fun confirm(operation: OperationId): Boolean = outbox.confirm(operation)

  suspend fun discard(operation: OperationId): Boolean = outbox.discard(operation)

  /** Stores what is unwritten, closes the socket and stops every owner. */
  suspend fun close() {
    val done = CompletableDeferred<Unit>()
    if (mailbox.trySend(Close(done)).isSuccess) done.await()
    outbox.close()
    engineJob.cancelAndJoin()
  }

  private fun start() {
    config.cacheFeed.listen(config.owner) { event -> mailbox.trySend(FromCache(event)) }
    shellOwner.start()
    shellOwner.loadPaint()
    scope.launch { run() }
    scope.launch { loadMirror() }
    scope.launch { outbox.receipts.collect { receipts -> for (entry in residents.values) entry.owner.receipts(receipts) } }
    linkJob = scope.launch { runLink() }
  }

  private suspend fun run() {
    for (call in mailbox) {
      try {
        handle(call)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        config.onError(failure)
      }
    }
  }

  private fun handle(call: Call) {
    when (call) {
      is Leased -> leased(call.owner)
      is Released -> {
        val entry = residents[call.owner.thread]
        if (entry != null && entry.owner === call.owner && !call.owner.isLeased) {
          entry.idleSinceMs = config.nowMs()
          call.owner.flush()
        }
        reconcile(trim = false)
      }
      is InFront -> if (call.inFront) cameToFront() else leftFront()
      is FromOwner -> fromOwner(call.message)
      is FromCache -> fromCache(call.event)
      is Close -> close(call.done)
      is Closed -> {
        mailbox.close()
        call.done.complete(Unit)
      }
    }
  }

  private fun leased(owner: ThreadOwner) {
    if (closing) return
    val thread = owner.thread
    var entry = residents[thread]
    if (entry == null || entry.owner !== owner) {
      entry = Entry(owner)
      residents[thread] = entry
      owner.receipts(outbox.receipts.value)
    }
    config.storage.cache.opened(config.owner, thread, config.nowMs())
    owner.opened()
    reconcile(trim = false)
  }

  /** Makes what is resident and subscribed match what is wanted. Threads on screen go first. */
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

  private fun level(entry: Entry): DemandLevel = if (entry.owner.isLeased) DemandLevel.Foreground else DemandLevel.Retained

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
        expiryAtMs = NO_EXPIRY
        reconcile(trim = false)
      }
  }

  private fun fromOwner(message: EngineMessage) {
    when (message) {
      is EngineMessage.Write -> {
        mirror.submitted(message.change, message.seq)
        config.storage.cache.submit(message.change)
      }
      is EngineMessage.ModelBytes -> {
        val entry = residents[message.thread] ?: return
        val grew = message.bytes > entry.bytes
        entry.bytes = message.bytes
        reconcile(trim = grew)
      }
      is EngineMessage.BaseUnreadable -> mirror.forget(message.thread)
    }
  }

  private fun fromCache(event: CacheEvent) {
    if (event == CacheEvent.Lagged) {
      scope.launch { loadMirror() }
      return
    }
    for (thread in mirror.event(event)) residents[thread]?.owner?.writeFailed()
    if (event is CacheEvent.WriteFailed && event.keys.any { it.owner == config.owner && it.resource == CacheResource.Shell }) shellOwner.writeFailed()
  }

  private suspend fun loadMirror() {
    try {
      mirror.load(config.storage.cache.manifests(config.owner))
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      config.onError(failure)
      mirror.load(emptyMap())
    }
    reconcile(trim = false)
  }

  private suspend fun runLink() {
    var failures = 0
    while (true) {
      linkState.value = LinkState.Connecting
      var reason = "unreachable"
      val opened =
        try {
          config.connector.connect(ackWindow)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: ConnectFailure) {
          if (failure.kind == ConnectFailureKind.Unauthorized) {
            linkState.value = LinkState.Unauthorized
            return
          }
          null
        } catch (failure: Exception) {
          reason = failure.message ?: reason
          null
        }
      if (opened == null) {
        failures++
      } else {
        val upAtMs = config.nowMs()
        sessionUp(opened)
        try {
          reason = opened.ended.await().reason
        } finally {
          opened.close()
          sessionDown(opened)
        }
        failures = if (config.nowMs() - upAtMs >= bounds.healthyMs) 0 else failures + 1
      }
      val waitMs = if (reconnectAtOnce || failures == 0) 0 else minOf(bounds.connectBaseMs shl minOf(failures - 1, 16), bounds.connectMaxMs)
      reconnectAtOnce = false
      linkState.value = LinkState.Offline(reason, waitMs)
      delay(waitMs)
    }
  }

  private fun sessionUp(opened: SessionPort) {
    epoch++
    session = opened
    info = null
    linkState.value = LinkState.Online
    outbox.connect(opened.commands, config.owner.gen)
    shellOwner.attach(opened, epoch, null)
    reconcile(trim = false)
    val asked = epoch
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
      if (asked != epoch) return@launch
      info = known
      ackWindow = known.ackWindow ?: 1
      forms.host(known.build)
      shellOwner.serverInfo(asked, known)
      for (entry in residents.values) if (entry.attachedEpoch == asked) entry.owner.serverInfo(asked, known)
    }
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
    grace =
      scope.launch {
        delay(bounds.backgroundGraceMs)
        grace = null
        pauseLink()
      }
  }

  private fun cameToFront() {
    if (inFront || closing) return
    inFront = true
    grace?.cancel()
    grace = null
    val held = session
    if (linkJob?.isActive != true) {
      linkJob = scope.launch { runLink() }
    } else if (held != null) {
      scope.launch {
        if (!held.probe(bounds.probeMs) && session === held) {
          reconnectAtOnce = true
          held.close()
        }
      }
    }
    reconcile(trim = false)
  }

  private fun pauseLink() {
    linkJob?.cancel()
    linkJob = null
    linkState.value = LinkState.Offline("paused in the background", null)
  }

  private fun close(done: CompletableDeferred<Unit>) {
    closing = true
    config.cacheFeed.leave(config.owner)
    grace?.cancel()
    expiry?.cancel()
    pauseLink()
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
      mailbox.trySend(Closed(done))
    }
  }
}
