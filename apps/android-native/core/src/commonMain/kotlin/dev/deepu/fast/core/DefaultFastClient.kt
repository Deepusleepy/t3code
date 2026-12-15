package dev.deepu.fast.core

import dev.deepu.fast.core.auth.BearerAuthorizer
import dev.deepu.fast.core.auth.CredentialStore
import dev.deepu.fast.core.auth.EnvironmentHttp
import dev.deepu.fast.core.auth.PairingFailed
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.auth.RequestAuthorizer
import dev.deepu.fast.core.commands.CommandPayloads
import dev.deepu.fast.core.commands.DISPATCH_KIND
import dev.deepu.fast.core.commands.Ids
import dev.deepu.fast.core.commands.OutboxEntry
import dev.deepu.fast.core.commands.OutboxState
import dev.deepu.fast.core.feed.FeedDeriver
import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.model.ThreadListState
import dev.deepu.fast.core.model.ThreadScreenState
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.CachedThread
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.StoredThreadCursor
import dev.deepu.fast.core.store.ThreadStore
import dev.deepu.fast.core.sync.Backoff
import dev.deepu.fast.core.sync.EnvironmentRuntime
import dev.deepu.fast.core.sync.ThreadSync
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * The client behind [FastClient]. Every public method returns immediately; reads go to the reader
 * connection, all reduction and writes to the writer, and the UI only collects StateFlows.
 */
class DefaultFastClient(
  private val openDatabase: () -> Database,
  private val credentials: CredentialStore,
  private val http: HttpTransport,
  private val sockets: WireSocketFactory,
  private val deriver: FeedDeriver,
  private val scope: CoroutineScope,
  private val monotonicMs: () -> Long,
  private val wallClockMs: () -> Long,
  private val authorizer: RequestAuthorizer = BearerAuthorizer,
  private val liveness: Liveness = Liveness(),
  private val backoff: Backoff = Backoff(),
  private val closeGraceMs: Long = 10_000,
  private val backgroundGraceMs: Long = DEFAULT_BACKGROUND_GRACE_MS,
  private val foregroundQuietMs: Long = DEFAULT_FOREGROUND_QUIET_MS,
  private val cachedRowLimit: Int = 60,
  private val idlePrefetchDelayMs: Long = 150L,
  private val idlePrefetchLimit: Int = 3,
  private val reportError: (String, Throwable) -> Unit = { _, _ -> },
) : FastClient {
  private val opened = CompletableDeferred<Database>()
  private lateinit var db: Database
  private lateinit var threadStore: ThreadStore
  private var backgroundDrop: Job? = null
  @Volatile private var foreground = true
  private val runtimes = MutableStateFlow<Map<EnvironmentId, EnvironmentRuntime>>(emptyMap())
  private val _environments = MutableStateFlow<List<EnvironmentSummary>>(emptyList())
  override val environments: StateFlow<List<EnvironmentSummary>> = _environments.asStateFlow()
  private val _threadList = MutableStateFlow(ThreadListState(emptyList(), emptyMap(), SyncState.Cached))
  override val threadList: StateFlow<ThreadListState> = _threadList.asStateFlow()
  private val prefetched = MutableStateFlow<Map<ThreadRef, Deferred<CachedThread>>>(emptyMap())
  private val closing = HashMap<ThreadRef, Job>()
  private val started = CompletableDeferred<Unit>()
  private val _startup = MutableStateFlow<Startup>(Startup.Loading)
  override val startup: StateFlow<Startup> = _startup.asStateFlow()
  private val listPublished = MutableStateFlow(false)

  /** Loads cached environments, starts sockets immediately in parallel with cached rows, then syncs. */
  fun start() {
    scope.launch(Dispatchers.IO) {
      try {
        load()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Throwable) {
        opened.completeExceptionally(failure)
        _startup.value = Startup.Failed(failure.message ?: failure::class.simpleName ?: "Unknown error")
        throw failure
      }
    }
  }

  private data class StartupCache(
    val listRows: List<Pair<String, ThreadListRow>>,
    val shellSequences: Map<String, Long>,
    val threadCursors: Map<ThreadRef, StoredThreadCursor>,
  )

  private suspend fun load() {
    db = openDatabase()
    threadStore = ThreadStore(db)
    opened.complete(db)
    val stored =
      db.read {
        query("SELECT id, label, origin, descriptor FROM environments ORDER BY added_at") {
          StoredEnvironment(EnvironmentId(it.getText(0)), it.getText(1), it.getText(2), readDescriptor(it.getText(3)))
        }
      }
    val created =
      if (stored.isNotEmpty()) {
        withContext(db.writer) {
          stored.map { environment ->
            runtimeFor(environment).also { it.startLink() }
          }
        }
      } else emptyList()

    val cache =
      if (stored.isNotEmpty()) {
        db.readTransaction {
          val rows =
            query("SELECT env, row FROM list_rows") { it.getText(0) to readListRow(it.getText(1)) }
              .mapNotNull { (env, row) -> row?.let { env to it } }
          val seqs = HashMap<String, Long>()
          query("SELECT env, sequence FROM shell_state") { seqs[it.getText(0)] = it.getLong(1) }
          val cursors = threadStore.loadCursorIndex(this)
          StartupCache(rows, seqs, cursors)
        }
      } else StartupCache(emptyList(), emptyMap(), emptyMap())

    if (created.isNotEmpty()) {
      val rowsByEnv = cache.listRows.groupBy({ it.first }, { it.second })
      withContext(db.writer) {
        for (runtime in created) {
          val envId = runtime.environmentId.value
          runtime.seedCursors(cache.threadCursors)
          val sorted = rowsByEnv[envId].orEmpty().sortedWith(compareBy({ it.section.ordinal }, { it.sortKey }))
          runtime.shell.seed(sorted, cache.shellSequences[envId])
          runtime.startSync()
        }
      }
      _environments.first { it.size == stored.size }
      listPublished.first { it }
    }
    _startup.value = Startup.Ready
    started.complete(Unit)
  }

  private fun readDescriptor(text: String): JsonObject =
    try {
      WireJson.parseToJsonElement(text) as? JsonObject
    } catch (unreadable: IllegalArgumentException) {
      null
    } ?: JsonObject(emptyMap())

  private fun readListRow(text: String): ThreadListRow? =
    try {
      WireJson.decodeFromString(ThreadListRow.serializer(), text)
    } catch (unreadable: IllegalArgumentException) {
      null
    }

  private data class StoredEnvironment(val id: EnvironmentId, val label: String, val origin: String, val descriptor: JsonObject)

  private fun runtimeFor(environment: StoredEnvironment): EnvironmentRuntime {
    runtimes.value[environment.id]?.let { return it }
    val runtime =
      EnvironmentRuntime(
        environmentId = environment.id,
        label = environment.label,
        origin = environment.origin,
        capabilities = capabilitiesOf(environment.descriptor),
        scope = scope,
        db = db,
        threadStore = threadStore,
        deriver = deriver,
        http = http,
        sockets = sockets,
        credentials = credentials,
        authorizer = authorizer,
        monotonicMs = monotonicMs,
        wallClockMs = wallClockMs,
        backoff = backoff,
        liveness = liveness,
        reportError = reportError,
        idlePrefetchDelayMs = idlePrefetchDelayMs,
        idlePrefetchLimit = idlePrefetchLimit,
      )
    runtimes.value = runtimes.value + (environment.id to runtime)
    observe()
    return runtime
  }

  private var observers: List<Job> = emptyList()

  private fun observe() {
    for (job in observers) job.cancel()
    val all = runtimes.value.values.toList()
    if (all.isEmpty()) return
    val summaries = all.map { runtime -> runtime.link.status }
    val environmentsJob =
      combine(summaries) { statuses ->
          all.mapIndexed { index, runtime -> EnvironmentSummary(runtime.environmentId, runtime.label, runtime.origin, statuses[index]) }
        }
        .onEach { _environments.value = it }
        .launchIn(scope)
    val lists =
      all.map { runtime ->
        combine(runtime.shell.rows, runtime.shell.sync, runtime.shell.omittedOlderSettled) { rows, sync, omitted -> Triple(rows, sync, omitted) }
      }
    val listJob =
      combine(lists) { parts ->
          val rows = if (parts.size == 1) parts[0].first else parts.flatMap { it.first }.sortedWith(compareBy({ it.section.ordinal }, { it.sortKey }))
          val counts = rows.groupingBy { it.section }.eachCount()
          val omitted = parts.sumOf { it.third }
          ThreadListState(rows, ThreadListSection.entries.associateWith { counts[it] ?: 0 }, combinedSync(parts.map { it.second }), omitted)
        }
        .onEach {
          _threadList.value = it
          listPublished.value = true
        }
        .launchIn(scope)
    observers = listOf(environmentsJob, listJob)
  }

  private fun combinedSync(states: List<SyncState>): SyncState =
    when {
      states.isEmpty() -> SyncState.Cached
      states.all { it == SyncState.Live } -> SyncState.Live
      SyncState.CatchingUp in states -> SyncState.CatchingUp
      SyncState.Connecting in states -> SyncState.Connecting
      SyncState.Failed in states -> SyncState.Failed
      else -> states.first()
    }

  override suspend fun pair(input: String): PairResult {
    val target =
      when (val parsed = PairingLinks.parse(input)) {
        is PairingParse.Invalid -> return PairResult.Failed(PairFailure.InvalidLink, parsed.reason)
        is PairingParse.Ok -> parsed.target
      }
    return try {
      val environmentHttp = EnvironmentHttp(http)
      val descriptor = environmentHttp.discover(target.origin)
      val credential = environmentHttp.exchangeBearer(target, descriptor, wallClockMs())
      credentials.save(credential)
      val descriptorJson = WireJson.encodeToJsonElement(dev.deepu.fast.core.auth.EnvironmentDescriptor.serializer(), descriptor) as JsonObject
      val stored = StoredEnvironment(credential.environmentId, descriptor.label, target.origin.value, descriptorJson)
      started.await()
      val runtime =
        withContext(db.writer) {
          db.writeBlocking {
            execute(
              "INSERT INTO environments(id, label, origin, descriptor, added_at) VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET label = excluded.label, origin = excluded.origin, descriptor = excluded.descriptor",
              stored.id.value, stored.label, stored.origin, descriptorJson.toString(), wallClockMs(),
            )
          }
          val existing = runtimes.value[stored.id]
          if (existing != null) {
            existing.repoint(stored.origin, stored.label, capabilitiesOf(descriptorJson))
            observe()
            existing
          } else runtimeFor(stored)
        }
      runtime.start()
      runtime.link.wake()
      PairResult.Paired(EnvironmentSummary(runtime.environmentId, runtime.label, runtime.origin, runtime.link.status.value))
    } catch (failed: PairingFailed) {
      PairResult.Failed(failed.reason, failed.message ?: failed.reason.name)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (unreachable: TransportUnreachable) {
      PairResult.Failed(PairFailure.Unreachable, unreachable.message ?: "Could not reach the host")
    } catch (error: Exception) {
      PairResult.Failed(PairFailure.Unknown, error.message ?: "Pairing failed")
    }
  }

  private fun capabilitiesOf(descriptor: JsonObject): JsonObject = (descriptor["capabilities"] as? JsonObject) ?: JsonObject(emptyMap())

  /**
   * Starts reading the cached tail AND speculatively subscribes on the live socket at touch-down.
   * Strictly read-only: never sends `thread.visit` until a real viewer opens the thread.
   */
  override fun prefetch(ref: ThreadRef) {
    val runtime = runtimes.value[ref.environmentId]
    if (runtime != null) {
      runtime.cancelIdlePrefetch()
      if (runtime.liveLookup[ref.threadId.value] != null) return
    }
    if (!prefetched.value.containsKey(ref)) {
      val read = scope.async(start = CoroutineStart.LAZY) {
        opened.await()
        threadStore.readTail(ref, cachedRowLimit)
      }
      var evicted: List<Deferred<CachedThread>> = emptyList()
      prefetched.update { current ->
        if (current.containsKey(ref)) return@update current
        val next = LinkedHashMap(current)
        next[ref] = read
        val excess = next.size - PREFETCH_LIMIT
        evicted = if (excess > 0) next.keys.take(excess).mapNotNull { next.remove(it) } else emptyList()
        next
      }
      for (stale in evicted) stale.cancel()
      if (prefetched.value[ref] === read) read.start() else read.cancel()
    }
    if (runtime != null && runtime.link.session.value?.isOpen == true) {
      val preopened = preopenThreadStream(ref, runtime)
      scope.launch(db.writer) {
        if (runtime.threads.containsKey(ref.threadId.value)) {
          preopened?.await()?.second?.cancel()
          return@launch
        }
        val handed = preopened?.await()
        val sync = ThreadSync(ref, runtime, runtime.cursorFor(ref.threadId), handed)
        runtime.registerThread(ref.threadId.value, sync)
        sync.start(null)
        scheduleUnpromotedCleanup(ref, runtime, sync, TOUCH_PREFETCH_GRACE_MS)
      }
    }
  }

  private fun preopenThreadStream(ref: ThreadRef, runtime: EnvironmentRuntime): Deferred<Pair<dev.deepu.fast.core.net.RpcSession, dev.deepu.fast.core.net.RpcStream>?>? {
    val liveSession = runtime.link.session.value?.takeIf { it.isOpen } ?: return null
    val cursor = runtime.cursorFor(ref.threadId)
    val afterSeq = cursor?.takeIf { it.canResume }?.sequence
    val payload = ThreadSync.buildSubscribePayload(ref.threadId.value, afterSeq)
    return scope.async(Dispatchers.IO) {
      try {
        liveSession to liveSession.stream(dev.deepu.fast.core.sync.SUBSCRIBE_THREAD, payload)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }
    }
  }

  override fun openThread(ref: ThreadRef): ThreadSession {
    var cached: Deferred<CachedThread>? = null
    prefetched.update { current ->
      cached = current[ref]
      current - ref
    }
    val runtime = runtimes.value[ref.environmentId]
    runtime?.cancelIdlePrefetch()
    val warmSync = runtime?.liveLookup?.get(ref.threadId.value)
    val warmState = warmSync?.state?.value?.takeIf { it.rows.isNotEmpty() || it.sync == SyncState.Live }
    val ready = if (warmState != null) null else cached?.takeIf { it.isCompleted && !it.isCancelled }?.getCompleted()
    val preopened = if (warmSync == null && runtime != null) preopenThreadStream(ref, runtime) else null
    val session = DefaultThreadSession(ref, ready, warmState)
    session.opening =
      scope.launch {
        val db = opened.await()
        withContext(db.writer) { openOnWriter(ref, session, cached, ready, preopened) }
      }
    return session
  }

  private suspend fun openOnWriter(
    ref: ThreadRef,
    session: DefaultThreadSession,
    cached: Deferred<CachedThread>?,
    ready: CachedThread?,
    preopened: Deferred<Pair<dev.deepu.fast.core.net.RpcSession, dev.deepu.fast.core.net.RpcStream>?>?,
  ) {
    closing.remove(ref)?.cancelAndJoin()
    val runtime = runtimes.value[ref.environmentId] ?: run {
      started.await()
      runtimes.value[ref.environmentId]
    }
    if (runtime == null) {
      preopened?.await()?.second?.cancel()
      session.fail()
      return
    }
    runtime.cancelIdlePrefetch()
    val existing = runtime.threads[ref.threadId.value]
    if (existing != null) {
      preopened?.await()?.second?.cancel()
      existing.viewers++
      session.attach(existing, runtime)
      existing.onViewerAttached()
      if (existing.state.value.rows.isEmpty() && !existing.isLive && cached != null) {
        scope.launch(db.writer) {
          val initial = runCatching { cached.await() }.getOrNull()
          if (initial != null && initial.rows.isNotEmpty()) existing.start(initial)
        }
      }
      return
    }
    val handed = runCatching { preopened?.await() }.getOrNull()
    val sync = ThreadSync(ref, runtime, runtime.cursorFor(ref.threadId), handed)
    runtime.registerThread(ref.threadId.value, sync)
    sync.viewers++
    sync.start(ready)
    session.attach(sync, runtime)
    sync.onViewerAttached()
    if (ready == null) {
      val tailDeferred = cached ?: scope.async(db.reader) { threadStore.readTail(ref, cachedRowLimit) }
      scope.launch(db.writer) {
        val initial =
          try {
            tailDeferred.await()
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            null
          }
        if (initial != null && (initial.rows.isNotEmpty() || initial.screen != null)) {
          sync.start(initial)
        }
      }
    }
  }

  private fun scheduleUnpromotedCleanup(ref: ThreadRef, runtime: EnvironmentRuntime, sync: ThreadSync, graceMs: Long) {
    closing.remove(ref)?.cancel()
    closing[ref] =
      scope.launch(db.writer) {
        delay(graceMs)
        if (sync.viewers > 0 || runtime.threads[ref.threadId.value] !== sync) return@launch
        if (runtime.removeThread(ref.threadId.value, sync)) sync.stop()
        if (closing[ref] === coroutineContext[Job]) closing.remove(ref)
      }
  }

  private fun releaseOnWriter(ref: ThreadRef, runtime: EnvironmentRuntime, sync: ThreadSync) {
    sync.viewers--
    if (sync.viewers > 0) return
    runtime.markWarm(ref.threadId.value)
    val evicted = runtime.evictExcessWarm()
    if (evicted.isNotEmpty()) {
      scope.launch(db.writer) { for (old in evicted) old.stop() }
    }
    scheduleUnpromotedCleanup(ref, runtime, sync, closeGraceMs)
  }

  private fun submitDurable(ref: ThreadRef, kind: String, messageId: String?, payload: (commandId: String) -> JsonObject) {
    val commandId = Ids.uuid()
    val entry = OutboxEntry(commandId, ref.threadId, kind, messageId, payload(commandId), OutboxState.Queued, wallClockMs(), 0)
    val runtime = runtimes.value[ref.environmentId]
    if (runtime != null) runtime.outbox.submit(entry)
    else scope.launch {
      started.await()
      runtimes.value[ref.environmentId]?.outbox?.submit(entry)
    }
  }

  override suspend fun webUrl(environmentId: EnvironmentId, path: String): String? {
    val runtime = runtimes.value[environmentId] ?: return null
    return try {
      val stored = runtime.credential() ?: return null
      val body = runtime.authorized(stored, "POST", "/api/auth/pairing-token", """{"label":"Android web view"}""")
      val token = (WireJson.parseToJsonElement(body) as JsonObject).string("credential") ?: return null
      stored.origin + "/pair#token=" + token
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      null
    }
  }

  /** Reconnects every environment now, for network changes. */
  fun wake() {
    for (runtime in runtimes.value.values) {
      runtime.link.wake()
      runtime.shell.refreshTime()
    }
  }

  override fun loadOlderSettled() {
    for (runtime in runtimes.value.values) runtime.shell.loadOlderSettled()
  }

  override fun onForeground() {
    foreground = true
    scope.launch {
      val db = opened.await()
      withContext(db.writer) {
        if (!foreground) return@withContext
        backgroundDrop?.cancel()
        backgroundDrop = null
        for (runtime in runtimes.value.values) {
          runtime.setForeground(true)
          runtime.link.resume(maxQuietMs = foregroundQuietMs)
          runtime.shell.refreshTime()
        }
      }
    }
  }

  override fun onBackground() {
    foreground = false
    scope.launch {
      val db = opened.await()
      withContext(db.writer) {
        for (job in closing.values.toList()) job.cancel()
        closing.clear()
        for (runtime in runtimes.value.values) {
          runtime.setForeground(false)
          val unviewed = runtime.takeAllUnviewedThreads()
          for (sync in unviewed) sync.stop()
          runtime.shell.flushNow()
          for (sync in runtime.threads.values) sync.flushNow()
        }
        if (foreground) return@withContext
        backgroundDrop?.cancel()
        backgroundDrop =
          scope.launch(db.writer) {
            delay(backgroundGraceMs)
            if (!foreground) for (runtime in runtimes.value.values) runtime.link.pause()
          }
      }
    }
  }

  internal fun runtime(environmentId: EnvironmentId): EnvironmentRuntime? = runtimes.value[environmentId]

  private inner class DefaultThreadSession(
    override val ref: ThreadRef,
    cached: CachedThread?,
    warmState: ThreadScreenState?,
  ) : ThreadSession {
    private val _state = MutableStateFlow(warmState ?: initialState(cached))
    override val state: StateFlow<ThreadScreenState> = _state.asStateFlow()
    private val attached = CompletableDeferred<Pair<EnvironmentRuntime, ThreadSync>>()
    private var forward: Job? = null
    @Volatile private var closed = false
    var opening: Job? = null

    private fun initialState(cached: CachedThread?): ThreadScreenState {
      val empty = ThreadScreenState.empty(ref)
      cached ?: return empty
      val screen = cached.screen
      return empty.copy(
        rows = cached.rows,
        header = screen?.header ?: empty.header,
        pending = screen?.pending.orEmpty(),
        history = screen?.history ?: empty.history,
        composer = empty.composer.copy(modelLabel = screen?.modelLabel, canSend = true),
      )
    }

    fun attach(sync: ThreadSync, runtime: EnvironmentRuntime) {
      attached.complete(runtime to sync)
      val current = sync.state.value
      if (current.rows.isNotEmpty() || current.sync == SyncState.Live || _state.value.rows.isEmpty()) {
        _state.value = current
      }
      forward = scope.launch(start = CoroutineStart.UNDISPATCHED) { sync.state.collect { _state.value = it } }
    }

    fun fail() {
      _state.value = _state.value.copy(sync = SyncState.Failed, composer = _state.value.composer.copy(canSend = false))
      attached.cancel()
    }

    private fun onWriter(block: suspend (EnvironmentRuntime, ThreadSync) -> Unit) {
      scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val (runtime, sync) = attached.await()
        withContext(runtime.db.writer) { block(runtime, sync) }
      }
    }

    override fun retry(messageId: MessageId) {
      onWriter { runtime, _ -> runtime.outbox.retry(messageId.value) }
    }

    override fun discard(messageId: MessageId) {
      onWriter { runtime, _ -> runtime.outbox.discard(messageId.value) }
    }

    override fun loadOlder() {
      if (!closed) onWriter { _, sync -> sync.loadOlder() }
    }

    override fun expandDeferredWork(anchorItemId: String, cursor: String) {
      if (!closed) onWriter { _, sync -> sync.expandDeferredWork(anchorItemId, cursor) }
    }

    override fun hydrateItem(itemId: String) {
      if (!closed) onWriter { _, sync -> sync.hydrateItem(itemId) }
    }

    override fun send(text: String) {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return
      val messageId = Ids.uuid()
      submitDurable(ref, DISPATCH_KIND, messageId) { CommandPayloads.send(it, ref.threadId, messageId, trimmed) }
    }

    override fun stop(runId: RunId) {
      if (!closed) onWriter { _, sync -> sync.requestStop(runId) }
    }

    override fun respond(requestId: RuntimeRequestId, decision: ApprovalDecision, feedback: String?) {
      submitDurable(ref, "runtime-request.respond", null) { CommandPayloads.respond(it, ref.threadId, requestId, decision, feedback) }
    }

    override fun answer(requestId: RuntimeRequestId, answers: Map<String, Answer>) {
      submitDurable(ref, "runtime-request.respond", null) { CommandPayloads.answer(it, ref.threadId, requestId, answers) }
    }

    override fun dismissQuestion(requestId: RuntimeRequestId) {
      submitDurable(ref, "thread.user-input.dismiss", null) { CommandPayloads.dismissQuestion(it, ref.threadId, requestId) }
    }

    override fun close() {
      if (closed) return
      closed = true
      val open = opening
      scope.launch {
        open?.join()
        if (!attached.isCompleted || attached.isCancelled) return@launch
        val (runtime, sync) = attached.getCompleted()
        withContext(runtime.db.writer) {
          forward?.cancel()
          forward = null
          releaseOnWriter(ref, runtime, sync)
        }
      }
    }
  }
}

private const val PREFETCH_LIMIT = 4
private const val TOUCH_PREFETCH_GRACE_MS = 2_500L
private const val DEFAULT_BACKGROUND_GRACE_MS = 60_000L
private const val DEFAULT_FOREGROUND_QUIET_MS = 5_000L

internal fun isoInstant(epochMs: Long): String {
  val msOfDay = ((epochMs % 86_400_000L) + 86_400_000L) % 86_400_000L
  val days = (epochMs - msOfDay) / 86_400_000L
  val z = days + 719_468
  val era = (if (z >= 0) z else z - 146_096) / 146_097
  val doe = z - era * 146_097
  val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
  val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
  val mp = (5 * doy + 2) / 153
  val day = doy - (153 * mp + 2) / 5 + 1
  val month = if (mp < 10) mp + 3 else mp - 9
  val year = yoe + era * 400 + if (month <= 2) 1 else 0
  fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
  return "${pad(year, 4)}-${pad(month, 2)}-${pad(day, 2)}T${pad(msOfDay / 3_600_000, 2)}:${pad(msOfDay / 60_000 % 60, 2)}:${pad(msOfDay / 1_000 % 60, 2)}.${pad(msOfDay % 1_000, 3)}Z"
}
