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
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.CachedThread
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.ThreadStore
import dev.deepu.fast.core.sync.Backoff
import dev.deepu.fast.core.sync.EnvironmentRuntime
import dev.deepu.fast.core.sync.ThreadSync
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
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
  private val cachedRowLimit: Int = 60,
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

  /** Loads cached environments and list rows, then connects. Safe to call from the main thread. */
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

  private suspend fun load() {
    db = openDatabase()
    threadStore = ThreadStore(db)
    opened.complete(db)
    withContext(db.writer) {
      val stored = db.readOnWriter {
        query("SELECT id, label, origin, descriptor FROM environments ORDER BY added_at") {
          StoredEnvironment(EnvironmentId(it.getText(0)), it.getText(1), it.getText(2), readDescriptor(it.getText(3)))
        }
      }
      if (stored.isNotEmpty()) {
        val byEnv = HashMap<String, ArrayList<ThreadListRow>>(stored.size * 2)
        db.readOnWriter {
          prepare("SELECT env, row FROM list_rows") { stmt ->
            while (stmt.step()) {
              val row = readListRow(stmt.getText(1)) ?: continue
              byEnv.getOrPut(stmt.getText(0)) { ArrayList() }.add(row)
            }
          }
        }
        val summaries = ArrayList<EnvironmentSummary>(stored.size)
        val allRows = ArrayList<ThreadListRow>()
        for (environment in stored) {
          val runtime = runtimeFor(environment, startObserve = false)
          val envRows = byEnv[environment.id.value]
          if (envRows != null) {
            envRows.sortWith(LIST_ROW_ORDER)
            runtime.shell.seed(envRows)
            allRows.addAll(envRows)
          } else {
            runtime.shell.seed(emptyList())
          }
          summaries.add(EnvironmentSummary(runtime.environmentId, runtime.label, runtime.origin, runtime.link.status.value))
        }
        if (stored.size > 1) allRows.sortWith(LIST_ROW_ORDER)
        _environments.value = summaries
        _threadList.value = threadListState(allRows, SyncState.Cached)
        observe()
      }
      _startup.value = Startup.Ready
      started.complete(Unit)
      for (runtime in runtimes.value.values) runtime.start()
    }
  }

  private fun threadListState(rows: List<ThreadListRow>, sync: SyncState): ThreadListState {
    val counts = IntArray(ThreadListSection.entries.size)
    for (row in rows) counts[row.section.ordinal]++
    val countMap = HashMap<ThreadListSection, Int>(ThreadListSection.entries.size * 2)
    for (section in ThreadListSection.entries) countMap[section] = counts[section.ordinal]
    return ThreadListState(rows, countMap, sync)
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

  private fun runtimeFor(environment: StoredEnvironment, startObserve: Boolean = true): EnvironmentRuntime {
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
      )
    runtimes.value = runtimes.value + (environment.id to runtime)
    if (startObserve) observe()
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
    val lists = all.map { runtime -> combine(runtime.shell.rows, runtime.shell.sync) { rows, sync -> rows to sync } }
    val listJob =
      combine(lists) { parts ->
          val rows = if (parts.size == 1) parts[0].first else parts.flatMap { it.first }.sortedWith(LIST_ROW_ORDER)
          threadListState(rows, combinedSync(parts.map { it.second }))
        }
        .onEach { _threadList.value = it }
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

  override fun prefetch(ref: ThreadRef) {
    if (prefetched.value.containsKey(ref)) return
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

  @OptIn(ExperimentalCoroutinesApi::class)
  override fun openThread(ref: ThreadRef): ThreadSession {
    var cached: Deferred<CachedThread>? = null
    prefetched.update { current ->
      cached = current[ref]
      current - ref
    }
    val ready = cached?.takeIf { it.isCompleted && !it.isCancelled }?.getCompleted()
    val session = DefaultThreadSession(ref, ready)
    session.opening =
      scope.launch {
        val db = opened.await()
        withContext(db.writer) { openOnWriter(ref, session, cached, ready) }
      }
    return session
  }

  private suspend fun openOnWriter(ref: ThreadRef, session: DefaultThreadSession, cached: Deferred<CachedThread>?, ready: CachedThread?) {
    closing.remove(ref)?.cancelAndJoin()
    val runtime = runtimes.value[ref.environmentId] ?: run {
      started.await()
      runtimes.value[ref.environmentId]
    }
    if (runtime == null) {
      session.fail()
      return
    }
    val initial =
      ready ?: try {
        cached?.await() ?: threadStore.readTail(ref, cachedRowLimit)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        null
      }
    val existing = runtime.threads[ref.threadId.value]
    val sync = existing ?: ThreadSync(ref, runtime).also { runtime.threads[ref.threadId.value] = it }
    sync.viewers++
    sync.start(if (existing == null) initial else null)
    session.attach(sync, runtime)
  }

  private fun releaseOnWriter(ref: ThreadRef, runtime: EnvironmentRuntime, sync: ThreadSync) {
    sync.viewers--
    if (sync.viewers > 0) return
    closing.remove(ref)?.cancel()
    closing[ref] =
      scope.launch(db.writer) {
        delay(closeGraceMs)
        if (sync.viewers > 0 || runtime.threads[ref.threadId.value] !== sync) return@launch
        runtime.threads.remove(ref.threadId.value)
        sync.stop()
        if (closing[ref] === coroutineContext[Job]) closing.remove(ref)
      }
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
    } catch (failure: Exception) {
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

  override fun onForeground() {
    foreground = true
    scope.launch {
      val db = opened.await()
      withContext(db.writer) {
        if (!foreground) return@withContext
        backgroundDrop?.cancel()
        backgroundDrop = null
        for (runtime in runtimes.value.values) {
          runtime.link.resume(maxQuietMs = FOREGROUND_QUIET_MS)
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
        for (runtime in runtimes.value.values) {
          runtime.shell.flushNow()
          for (sync in runtime.threads.values) sync.flushNow()
        }
        if (foreground) return@withContext
        backgroundDrop?.cancel()
        backgroundDrop =
          scope.launch(db.writer) {
            delay(BACKGROUND_GRACE_MS)
            if (!foreground) for (runtime in runtimes.value.values) runtime.link.pause()
          }
      }
    }
  }

  internal fun runtime(environmentId: EnvironmentId): EnvironmentRuntime? = runtimes.value[environmentId]

  private inner class DefaultThreadSession(override val ref: ThreadRef, cached: CachedThread?) : ThreadSession {
    private val _state = MutableStateFlow(initialState(cached))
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
      forward = scope.launch { sync.state.collect { _state.value = it } }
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

    @OptIn(ExperimentalCoroutinesApi::class)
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

private val LIST_ROW_ORDER = compareBy<ThreadListRow>({ it.section.ordinal }, { it.sortKey })

private const val PREFETCH_LIMIT = 4
private const val BACKGROUND_GRACE_MS = 5_000L
private const val FOREGROUND_QUIET_MS = 5_000L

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
