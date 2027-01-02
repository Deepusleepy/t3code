package dev.deepu.fast.core.runtime

import kotlinx.coroutines.flow.flow
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionHost
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.DoneAction
import dev.deepu.fast.core.actions.ActionShelf
import dev.deepu.fast.core.actions.ActionState
import dev.deepu.fast.core.actions.ActionsModel
import dev.deepu.fast.core.actions.ArchivedHandle
import dev.deepu.fast.core.actions.ArchivedState
import dev.deepu.fast.core.actions.ClosedArchived
import dev.deepu.fast.core.actions.KeptActions
import dev.deepu.fast.core.actions.LiveArchived
import dev.deepu.fast.core.actions.ThreadActions
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.EnvironmentHttp
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.auth.PairedVault
import dev.deepu.fast.core.auth.PairingFailed
import dev.deepu.fast.core.auth.PairingTarget
import dev.deepu.fast.core.auth.PairingTransport
import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.allows
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.ConnectPlan
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.connectMarker
import dev.deepu.fast.core.cloud.ConnectTunnel
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.engine.AheadLane
import dev.deepu.fast.core.engine.CacheFeed
import dev.deepu.fast.core.engine.ConfigMemory
import dev.deepu.fast.core.engine.EngineConfig
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.HostRoutes
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.StreamFault
import dev.deepu.fast.core.engine.StreamKey
import dev.deepu.fast.core.evidence.ItemBodies
import dev.deepu.fast.core.facts.FactsFeed
import dev.deepu.fast.core.facts.FavoriteReceipt
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.files.ClosedFiles
import dev.deepu.fast.core.files.FileService
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.WorkspaceFiles
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.newthread.EndedNewThread
import dev.deepu.fast.core.newthread.LaunchDraft
import dev.deepu.fast.core.newthread.LaunchStore
import dev.deepu.fast.core.newthread.Launcher
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.Shared
import dev.deepu.fast.core.newthread.UnsentThread
import dev.deepu.fast.core.outbox.Uploader
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.LaunchClaim
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.persist.StoredLaunchLast
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.StoredShare
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.persist.connectOnly
import dev.deepu.fast.core.usage.UsageMonitor
import dev.deepu.fast.core.usage.UsageRange
import dev.deepu.fast.core.usage.cachedUsage
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChildAsks
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.present.Inbox
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadPresenter
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.pulls.LivePulls
import dev.deepu.fast.core.pulls.PullRequestDiffTransport
import dev.deepu.fast.core.pulls.PullRequestsStore
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.setup.worktreeSetup
import dev.deepu.fast.core.terminal.TerminalHost
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalAtomicApi::class)
internal class Host(
  val env: EnvironmentId,
  val label: String,
  val origin: String,
  val engine: EnvironmentEngine?,
  val auth: SessionAuthority? = null,
  val routes: HostRoutes? = null,
  val configMemory: ConfigMemory,
  val storedConfigCache: String? = null,
  val nickname: MutableStateFlow<String?> = MutableStateFlow(null),
) {
  var feeding: Job? = null
  val toolGeneration = MutableStateFlow(0L)
  val favoriteReceipt = MutableStateFlow<FavoriteReceipt?>(null)
  val configReads by lazy { ConfigReads() }
  val usage = MutableStateFlow<UsageRead?>(null)
  val resources = MutableStateFlow<SavedResources?>(null)
  val details = MutableStateFlow(emptyMap<dev.deepu.fast.core.ThreadId, SavedDetails>())
  val snapshots = MutableStateFlow<HostSnapshots?>(null)
  val port: HostPort? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { engine?.let { HostPort(it.sessions, it.link, it::hurry) } }
  @Volatile var savedNickname: String? = nickname.value
  private val opened = AtomicReference<ItemBodies?>(null)
  val bodies: ItemBodies?
    get() = opened.load()

  fun bodies(make: () -> ItemBodies): ItemBodies {
    opened.load()?.let { return it }
    val made = make()
    return if (opened.compareAndSet(null, made)) made else opened.load()!!
  }
}

/** A stream fault that means the host sent what this build cannot use, reported through [CorePlatform.onError]. */
class StreamFaultError internal constructor(val environment: EnvironmentId, val stream: StreamKey, val fault: StreamFault) : Exception("${environment.value} $stream: $fault")

private val StreamFault.isDefect: Boolean
  get() = this is StreamFault.Rejected || this is StreamFault.Undecodable || this is StreamFault.Overflow || this is StreamFault.StoreFailed

internal class Hosts(val generation: Long, val byEnv: Map<EnvironmentId, Host>)

@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class Registry(private val platform: CorePlatform) : T3Core {
  private val appBuild by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { platform.appBuild() }

  private class Stores(
    val storage: Storage,
    val drafts: Drafts,
    val edits: QueuedEdits,
    val feed: CacheFeed,
    val job: CompletableJob,
    val images: ImageService,
    makeFiles: () -> FileService,
    makeLauncher: () -> Launcher,
  ) {
    /** The hosts forgotten so far, oldest first. */
    @Volatile var forgotten: List<EnvironmentId> = emptyList()

    private val heldLauncher = lazy(LazyThreadSafetyMode.SYNCHRONIZED, makeLauncher)

    val launcher: Launcher
      get() = heldLauncher.value

    private val heldFiles = lazy(LazyThreadSafetyMode.SYNCHRONIZED, makeFiles)

    val files: FileService
      get() = heldFiles.value

    fun filesOrNull(): FileService? = if (heldFiles.isInitialized()) heldFiles.value else null

    fun launcherOrNull(): Launcher? = if (heldLauncher.isInitialized()) heldLauncher.value else null
  }

  private val job = SupervisorJob(platform.scope.coroutineContext[Job])
  private val scope = CoroutineScope(platform.scope.coroutineContext + job + platform.dispatchers.registry)
  private val lifecycleLock = Mutex()
  private val names = Mutex()
  private val started = AtomicBoolean(false)
  private var observing = false
  private val latch = AtomicReference(Front(inFront = true, epoch = 0))
  private val networkAvailable = AtomicBoolean(true)
  private val isMetered = AtomicBoolean(true)
  private val isSlowLink = AtomicBoolean(false)
  private val conserveDataState = MutableStateFlow(false)
  override val conserveData: StateFlow<Boolean> = conserveDataState.asStateFlow()
  private val scrollActive = AtomicBoolean(false)
  private val stores = AtomicReference<Stores?>(null)
  private val warmed = AtomicReference<Job?>(null)
  private val vault = PairedVault(platform.vault, platform.proofKeys)
  private val http by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { EnvironmentHttp(PairingTransport(platform.http)) }
  internal val residents = Residents(platform.bounds) { owner -> hosts.value.byEnv[owner.env]?.engine?.takeIf { it.owner == owner }?.shed() }
  private val ahead = AheadLane(platform.elapsedMs, platform.ahead, platform.receivedBytes)
  private val hosts = MutableStateFlow(Hosts(0, emptyMap()))
  private val startups = MutableStateFlow<Startup>(Startup.Loading)
  private val startupConnectSelections = AtomicReference<Boolean?>(null)
  private var inbox = Inbox.empty()
  private val lists = MutableStateFlow(inbox.model)
  private val listNews = Channel<Unit>(Channel.CONFLATED)
  @Volatile private var nextWakeAtMs = Long.MAX_VALUE
  private val pagingRequested = AtomicBoolean(false)
  @Volatile private var settledWanted = 0
  private val models = MutableStateFlow<List<EnvironmentModel>>(emptyList())
  private val followUps = MutableStateFlow(FollowUp.Steer)
  override val followUp: StateFlow<FollowUp> = followUps.asStateFlow()
  private val factsByEnv = MutableStateFlow<Map<EnvironmentId, HostFacts>>(emptyMap())
  private val actionsState = MutableStateFlow(ActionsModel(emptyList(), emptyList()))
  private val threadActions = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { ThreadActions(scope, ::actionHost, platform.newId, platform.nowMs, ::firstPinKey, Shelf(), actionsState) }

  /** Writes in the order it is told, so an action that ends at once never outlives its own row. */
  private inner class Shelf : ActionShelf {
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
      scope.launch { for (write in writes) write() }
    }

    override fun keep(action: ActionState, owner: Owner) = post { it.keepThreadAction(action.id.value, owner, KeptActions.encode(action)) }

    override fun drop(ids: List<ActionId>) = post(discarded = true) {
      it.dropThreadActions(ids.map(ActionId::value))
      true
    }

    private fun post(discarded: Boolean = false, write: suspend (UserStore) -> Boolean): Deferred<Boolean> {
      val held = stores.load() ?: return CompletableDeferred(discarded)
      val done = CompletableDeferred<Boolean>()
      writes.trySend {
        done.complete(if (stores.load() !== held) discarded else guarded { write(held.storage.user) } == true)
      }
      return done
    }
  }

  private fun firstPinKey(): String? = engines.mapNotNull { it.hostThreads.firstPinKey() }.minOrNull()

  private val unsentThreads = MutableStateFlow<List<UnsentThread>>(emptyList())
  override val unsent: StateFlow<List<UnsentThread>> = unsentThreads.asStateFlow()

  private val answers = ChildAnswers(scope, platform.newId) { env -> hosts.value.byEnv[env]?.engine?.takeIf { startups.value is Startup.Ready } }

  override val startup: StateFlow<Startup> = startups.asStateFlow()
  override val environments: StateFlow<List<EnvironmentModel>> = models.asStateFlow()
  override val threads: StateFlow<ThreadListModel> =
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    object : StateFlow<ThreadListModel> {
      override val value: ThreadListModel
        get() {
          val wakeAt = nextWakeAtMs
          if (wakeAt != Long.MAX_VALUE && platform.nowMs() >= wakeAt) listNews.trySend(Unit)
          return lists.value
        }

      override val replayCache: List<ThreadListModel>
        get() = listOf(value)

      override suspend fun collect(collector: FlowCollector<ThreadListModel>): Nothing {
        lists.collect(collector)
      }
    }
  override val facts: StateFlow<Map<EnvironmentId, HostFacts>> = factsByEnv.asStateFlow()
  override val actions: StateFlow<ActionsModel> = actionsState.asStateFlow()

  override fun shell(environment: EnvironmentId) = hosts.value.byEnv[environment]?.engine?.shell

  private val usage = MutableStateFlow<Pair<UsageRange, UsageMonitor>?>(null)

  internal fun usageMonitor(range: UsageRange): UsageMonitor {
    while (true) {
      val held = usage.value
      if (held?.first == range) return held.second
      val monitor = UsageMonitor(scope) { env, prior ->
        val tools = tools(env)
        try {
          tools.usage(range, prior)
        } finally {
          tools.close()
        }
      }
      monitor.history = { env, prior ->
        val tools = tools(env)
        try {
          tools.history(range, prior)
        } finally {
          tools.close()
        }
      }
      monitor.restore = { env ->
        val engine = hosts.value.byEnv[env]?.engine
        withContext(platform.dispatchers.background) { engine?.cachedUsage(range) }
      }
      if (usage.compareAndSet(held, range to monitor)) {
        monitor.observer = scope.launch {
          monitor.setForeground(latch.load().inFront)
          hosts.flatMapLatest { current ->
            val changes = current.byEnv.values.mapNotNull { host ->
              host.engine?.shell?.map { it.confirmedSession }?.distinctUntilChanged()
            }
            if (changes.isEmpty()) flowOf(emptyMap())
            else combine(changes) {
              current.byEnv.mapValues { (_, host) -> host.engine?.shell?.value?.confirmedSession }
            }.distinctUntilChanged()
          }.collect { monitor.setHosts(it) }
        }
        if (held != null) scope.launch { held.second.close() }
        return monitor
      }
    }
  }

  override fun tools(environment: EnvironmentId): HostTools {
    val host = hosts.value.byEnv[environment]
    return HostTools(environment, host, scope, platform.dispatchers.background, platform.newId, factsByEnv) {
      latch.load().inFront && hosts.value.byEnv[environment] === host
    }
  }

  internal fun snapshots(owner: Owner): HostSnapshots? {
    val host = hosts.value.byEnv[owner.env] ?: return null
    val engine = host.engine ?: return null
    if (engine.owner != owner || !engine.grantLease.isCurrent || !engine.permissions.allows("orchestration:read")) return null
    val session = engine.sessions.value?.takeUnless { it.ended.isCompleted } ?: return null
    while (true) {
      val held = host.snapshots.value
      if (held?.session === session) return held
      val next = HostSnapshots(owner, session, prior = held?.takeIf { it.owner == owner })
      if (host.snapshots.compareAndSet(held, next)) return next
      if (engine.sessions.value !== session) return null
    }
  }

  internal fun snapshots() = engines.mapNotNull { snapshots(it.owner) }

  private val warming = MutableStateFlow(false)

  internal fun warmSnapshots() {
    if (!warming.compareAndSet(false, true)) return
    val permits = kotlinx.coroutines.sync.Semaphore(2)
    scope.launch {
      val warmedAt = HashMap<Owner, Long>()
      val hydrated = HashSet<HostSnapshots>()
      val activeFlow = hosts.flatMapLatest { current ->
        val changes = current.byEnv.values.mapNotNull { host ->
          host.engine?.shell?.map { it.confirmedSession != null }?.distinctUntilChanged()
        }
        if (changes.isEmpty()) flowOf(emptySet())
        else combine(changes) {
          current.byEnv.values.mapNotNull { host ->
            val engine = host.engine ?: return@mapNotNull null
            if (engine.shell.value.confirmedSession != null) snapshots(engine.owner) else null
          }.toSet()
        }.distinctUntilChanged()
      }
      combine(activeFlow, conserveDataState) { active, conserving -> active to conserving }
        .distinctUntilChanged()
        .collect { (active, conserving) ->
          val liveOwners = active.mapTo(HashSet()) { it.owner }
          warmedAt.keys.retainAll(liveOwners)
          hydrated.retainAll(active)
          val worker = CoroutineScope(scope.coroutineContext + platform.dispatchers.background)
          if (conserving) {
            for (snapshot in active) {
              if (hydrated.add(snapshot)) hydrateCachedPulls(snapshot, worker, permits)
            }
          } else {
            val now = platform.elapsedMs()
            for (snapshot in active) {
              val last = warmedAt[snapshot.owner]
              if (last == null || now - last >= WARM_SNAPSHOTS_TTL_MS) {
                warmedAt[snapshot.owner] = now
                hydrated.add(snapshot)
                warm(snapshot, worker, permits)
              }
            }
          }
        }
    }
  }

  /** [env]'s plain lane, or null while it has no engine. */
  internal fun port(env: EnvironmentId): HostPort? = hosts.value.byEnv[env]?.port

  internal fun activeHttp(env: EnvironmentId, session: dev.deepu.fast.core.engine.SessionPort) =
    hosts.value.byEnv[env]?.routes?.activeHttp(session)

  internal val engines: List<EnvironmentEngine>
    get() = hosts.value.byEnv.values.mapNotNull { it.engine }

  private fun startObserving() {
    if (observing) return
    observing = true
    scope.launch { lists.subscriptionCount.map { it > 0 }.distinctUntilChanged().collect { if (it) listNews.trySend(Unit) } }
    scope.launch { keepThreadsCurrent() }
    scope.launch { hosts.flatMapLatest(::linked).collect { (generation, list) -> if (generation == hosts.value.generation) models.value = list } }
  }

  private suspend fun keepThreadsCurrent(): Nothing {
    while (true) {
      lookAtThreads()
      val wakeAt = if (lists.subscriptionCount.value > 0) inbox.nextWakeAtMs else null
      if (wakeAt == null) listNews.receive() else withTimeoutOrNull(wakeAt - platform.nowMs()) { listNews.receive() }
    }
  }

  private fun lookAtThreads() {
    val byEnv = hosts.value.byEnv
    val current = byEnv.values.mapNotNull { it.engine?.hostThreads }
    inbox = inbox.next(current, platform.nowMs())
    nextWakeAtMs = inbox.nextWakeAtMs ?: Long.MAX_VALUE
    lists.value = inbox.model
    if (!pagingRequested.exchange(false) && lists.subscriptionCount.value == 0) return
    for (host in current) if (host.countsUnsure) byEnv[host.env]?.engine?.recountOlderSettled()
    for (host in inbox.hostsToPage(settledWanted)) host.older?.next?.let { byEnv[host.env]?.engine?.readOlderSettled(it) }
  }

  override fun settledDemand(visibleCount: Int) {
    settledWanted = visibleCount
    pagingRequested.store(true)
    listNews.trySend(Unit)
  }

  override fun retryOlderSettled() {
    for (engine in engines) engine.hostThreads.older?.let { older -> if (older.load is LoadState.Failed) older.next?.let(engine::readOlderSettled) }
  }

  override fun start(firstFrame: Deferred<Unit>?) {
    if (started.compareAndSet(false, true)) scope.launch { lifecycleLock.withLock { boot(firstFrame) } }
  }

  override fun lifecycle(event: AppLifecycle) {
    while (true) {
      val now = latch.load()
      val next =
        when (event) {
          AppLifecycle.Foreground -> if (now.inFront) now else Front(inFront = true, epoch = now.epoch + 1)
          AppLifecycle.Background -> if (now.inFront) Front(inFront = false, epoch = now.epoch) else now
        }
      if (next === now || latch.compareAndSet(now, next)) break
    }
    usage.value?.second?.let { monitor -> scope.launch { monitor.setForeground(latch.load().inFront) } }
    for (host in hosts.value.byEnv.values) {
      if (event == AppLifecycle.Background) host.toolGeneration.update { it + 1 }
      host.engine?.lifecycleChanged()
      host.bodies?.front(event == AppLifecycle.Foreground)
    }
    if (event == AppLifecycle.Background) stores.load()?.let { held ->
      held.drafts.flushAll()
      held.edits.flush()
      held.launcherOrNull()?.flush()
      held.storage.cache.flushSoon()
    }
  }

  override fun network(event: NetworkEvent) {
    networkAvailable.store(event == NetworkEvent.Available)
    for (host in hosts.value.byEnv.values) host.engine?.networkChanged()
  }

  override fun metered(metered: Boolean) {
    isMetered.store(metered)
    ahead.metered(metered)
    conserveDataState.value = metered || isSlowLink.load()
    for (host in hosts.value.byEnv.values) host.engine?.networkKnown()
  }

  override fun slowLink(slow: Boolean) {
    isSlowLink.store(slow)
    ahead.slow(slow)
    conserveDataState.value = isMetered.load() || slow
    for (host in hosts.value.byEnv.values) host.engine?.networkKnown()
  }

  /** The screen shows either one host's thread or the list, which holds every host. A lost host is looked for only with its thread open. */
  override fun touched() {
    ahead.touched()
    val known = hosts.value.byEnv.values
    val isThreadOpen = known.any { it.engine?.isWatched == true }
    for (host in known) host.engine?.let { if (!isThreadOpen || it.isWatched) it.touched() }
  }

  override fun setScrollActive(active: Boolean) {
    if (scrollActive.exchange(active) == active) return
    if (!active) for (host in hosts.value.byEnv.values) host.engine?.scrollIdle()
  }

  override fun trimMemory(pressure: MemoryPressure) {
    stores.load()?.filesOrNull()?.trim(folders = pressure == MemoryPressure.Low)
    for (host in hosts.value.byEnv.values) {
      host.engine?.trimMemory(pressure)
      host.bodies?.forgetHeld()
      if (pressure == MemoryPressure.Low) {
        host.details.value = emptyMap()
        host.resources.value = null
        host.usage.value = null
        scope.launch { host.configReads.invalidate() }
      }
    }
  }

  override fun host(environment: EnvironmentId): HostHandle? = hosts.value.byEnv[environment]?.routes

  override fun rename(environment: EnvironmentId, nickname: String?) {
    val host = hosts.value.byEnv[environment] ?: return
    val name = nickname?.let(::nicknameOf)
    if (host.nickname.value == name) return
    host.nickname.value = name
    scope.launch {
      names.withLock {
        val wanted = host.nickname.value
        if (wanted == host.savedNickname) return@withLock
        val storage = stores.load()?.storage
        val saved =
          storage != null &&
            guarded {
              storage.user.saveNickname(environment, wanted)
              true
            } == true
        if (saved) host.savedNickname = wanted else host.nickname.compareAndSet(wanted, host.savedNickname)
      }
    }
  }

  override fun threadConfirmed(ref: ThreadRef): Flow<Boolean> = flow {
    val lease = hosts.value.byEnv[ref.environmentId]?.engine?.open(ref.threadId)
    if (lease == null) {
      emit(false)
      return@flow
    }
    try {
      lease.model.collect { emit(it.confirmedSession != null) }
    } finally {
      lease.release()
    }
  }.distinctUntilChanged()

  override fun thread(ref: ThreadRef): ThreadHandle {
    if (startups.value !is Startup.Ready) return ended(ref, ThreadStatus.Unpaired)
    val host = hosts.value.byEnv[ref.environmentId] ?: return ended(ref, ThreadStatus.Unpaired)
    val engine = host.engine ?: return ended(ref, ThreadStatus.Failed)
    val lease = engine.open(ref.threadId) ?: return ended(ref, ThreadStatus.Unpaired)
    val held = stores.load()
    val bind = held?.drafts?.bind(ref, observing = true)
    if (held == null || bind == null) {
      lease.release()
      return ended(ref, ThreadStatus.Unpaired)
    }
    val env = ref.environmentId
    val bodies =
      host.port?.let { port ->
        host.bodies {
          val streams = factsByEnv.map { it[env]?.takeIf(HostFacts::live)?.abilities?.commandOutputStreaming }
          ItemBodies(port, scope, platform.dispatchers.background, streams)
        }
      }
    return LiveHandle(ref, lease, bind, engine.grantLease, platform.newId, held.images, { factsByEnv.value[env]?.abilities?.attachments == true }, bodies, held.edits, engine.receipts)
  }

  override val childAnswers: StateFlow<List<ChildAnswer>>
    get() = answers.answers

  override fun childRequests(parent: ThreadRef, child: AskingChild): ChildRequests? = answers.open(parent, child)

  override fun retryAnswer(answer: ChildAnswer) = answers.retry(answer)

  override fun dismissAnswer(answer: ChildAnswer) = answers.dismiss(answer)

  private fun launcher(): Launcher? = if (startups.value is Startup.Ready) stores.load()?.launcher else null

  override fun newThread(draft: String?): NewThreadHandle = launcher()?.open(draft) ?: EndedNewThread(draft.orEmpty())

  override suspend fun share(id: String, text: String, images: List<ImageSource>, into: String?): Shared? = launcher()?.share(id, text, images, into)

  override fun startAgain(draft: String): Boolean = launcher()?.startAgain(draft) == true

  override fun throwAway(draft: String): Boolean = launcher()?.throwAway(draft) == true

  override fun bringBack(draft: String) {
    launcher()?.bringBack(draft)
  }

  override fun prefetch(ref: ThreadRef) {
    if (startups.value !is Startup.Ready) return
    hosts.value.byEnv[ref.environmentId]?.engine?.prefetch(ref.threadId)
  }

  override fun cancelPrefetch(ref: ThreadRef) {
    hosts.value.byEnv[ref.environmentId]?.engine?.cancelPrefetch(ref.threadId)
  }

  override fun waitsFor(ref: ThreadRef): Flow<ChildAsk?> =
    hosts.flatMapLatest { all -> all.byEnv[ref.environmentId]?.engine?.waitsFor(ref.threadId) ?: flowOf(null) }.distinctUntilChanged()

  override fun folderOf(ref: ThreadRef): Flow<ThreadFolder?> =
    hosts.flatMapLatest { all -> all.byEnv[ref.environmentId]?.engine?.folderOf(ref.threadId) ?: flowOf(null) }.distinctUntilChanged()

  override fun threadTitle(ref: ThreadRef): String? =
    hosts.value.byEnv[ref.environmentId]?.engine?.shell?.value?.state?.threads?.get(ref.threadId.value)?.let(ChildAsks::titleOf)

  override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? {
    val images = stores.load()?.images ?: return null
    return guarded { images.file(environment, ref) }
  }

  override suspend fun cachedImageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? {
    val images = stores.load()?.images ?: return null
    return guarded { images.cachedFile(environment, ref) }
  }

  override fun files(workspace: Workspace): WorkspaceFiles = stores.load()?.takeIf { hosts.value.byEnv[workspace.environment] != null }?.files?.open(workspace) ?: ClosedFiles(workspace)

  override fun followUp(followUp: FollowUp) {
    val held = stores.load() ?: return
    followUps.value = followUp
    scope.launch { guarded { held.storage.user.queuesFollowUps(followUps.value == FollowUp.Queue) } }
  }

  override fun addToDraft(ref: ThreadRef, text: String): Boolean {
    val bind = stores.load()?.drafts?.bind(ref) ?: return false
    bind.slot.edit(bind.id, text)
    bind.slot.unbind()
    return true
  }

  override suspend fun imageUnreadable(environment: EnvironmentId, ref: ImageRef) {
    val images = stores.load()?.images ?: return
    guarded { images.unreadable(environment, ref) }
  }

  private fun originOf(env: EnvironmentId): String? {
    val host = hosts.value.byEnv[env] ?: return null
    val routes = host.routes?.model?.value
    return routes?.activeOrigin ?: routes?.routes?.firstOrNull()?.origin ?: host.origin
  }

  override fun perform(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices?): ActionId? = threadActions.value.perform(ref, command, choices)

  fun undoBulk(done: DoneAction): ActionId? = threadActions.value.undoBulk(done)

  override fun undo(id: ActionId): ActionId? = threadActions.value.undo(id)

  override fun choices(ref: ThreadRef): ThreadChoices? = threadActions.value.choices(ref)

  override fun retryAction(id: ActionId) = threadActions.value.retry(id)

  override fun dismissAction(id: ActionId) = threadActions.value.dismiss(id)

  override fun worktreeSetup(ref: ThreadRef, setups: Flow<SetupModel?>): Flow<SetupProgress?> {
    val port = port(ref.environmentId) ?: return flowOf(null)
    return worktreeSetup(port.sessions, ref.threadId, setups) { platform.onError(it) }.flowOn(platform.dispatchers.registry)
  }

  override fun archived(environment: EnvironmentId): ArchivedHandle {
    if (startups.value !is Startup.Ready) return ClosedArchived(ArchivedState.Loading)
    val host = hosts.value.byEnv[environment] ?: return ClosedArchived(ArchivedState.Failed)
    val port = host.port ?: return ClosedArchived(ArchivedState.Failed)
    return LiveArchived(environment, host.label, port, threadActions.value, scope, platform.nowMs) { host.engine?.shell?.value?.state?.projects?.get(it.value)?.title }
  }

  private fun actionHost(env: EnvironmentId, generation: Any?): ActionHost? {
    if (startups.value !is Startup.Ready) return null
    val host = hosts.value.byEnv[env] ?: return null
    return ActionHost(generation, host.port ?: return null, host.engine ?: return null) { facts.value[env]?.abilities?.forceStop == true }
  }

  override suspend fun pair(target: PairingTarget): PairResult {
    var result: PairResult? = null
    val pairing = scope.async { paired(target).also { result = it } }
    return try {
      pairing.await()
    } catch (cancelled: CancellationException) {
      pairing.cancel()
      withContext(NonCancellable) { pairing.join() }
      result ?: throw cancelled
    }
  }

  override suspend fun forget(environment: EnvironmentId): ForgetResult = scope.async { lifecycleLock.withLock { forgotten(environment) } }.await()

  override suspend fun finishForgetting(): Boolean =
    scope.async { lifecycleLock.withLock { stores.load()?.storage?.clearForgotten(platform.blobs, platform.onError) == true } }.await()

  override suspend fun reset() {
    scope.async { lifecycleLock.withLock { wiped() } }.await()
  }

  override suspend fun retry() {
    scope.async { lifecycleLock.withLock { if (startups.value == Startup.Failed(StartupFailure.StorageUnopenable)) boot() } }.await()
  }

  private suspend fun boot(firstFrame: Deferred<Unit>? = null) {
    startups.value = Startup.Loading
    if (Storage.resetUnfinished(platform.paths, platform.fileExists)) {
      try {
        wipeUnopened()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Throwable) {
        platform.onError(failure)
        startups.value = Startup.Failed(StartupFailure.ResetIncomplete)
        return
      }
    }
    val warm = scope.launch {
      guarded { platform.vault.warm() }
      guarded { platform.proofKeys.warm() }
    }
    warmed.store(warm)
    val storesJob = SupervisorJob(job)
    val storesScope = CoroutineScope(scope.coroutineContext + storesJob)
    val storage =
      try {
        Storage.open(platform.driver, platform.paths, platform.files, vault, platform.dispatchers.storage, storesScope, platform.newId, platform.cacheBudget)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Throwable) {
        storesJob.cancel()
        platform.onError(failure)
        startups.value = Startup.Failed(StartupFailure.StorageUnopenable)
        return
      }
    val stored = storage.takeStartup()
    startupConnectSelections.store(stored.hasConnectSelections)
    val launches = stored.launchDrafts
    val lastLaunch = stored.launchLast
    val kept = stored.threadActions.mapNotNull { blob -> guarded { KeptActions.decode(blob) } }
    if (kept.isNotEmpty()) threadActions.value.restore(kept)
    val drafts = Drafts(storage.user, storesScope, platform.bounds.draftSaveMs, ::grantOf, platform.onError, platform.bounds.draftMaxWaitMs)
    val feed = CacheFeed(storage.cacheEvents, storesScope)
    val images = ImageService(
      { storage.user },
      platform.blobs,
      ::port,
      ::originOf,
      storesScope,
      platform.nowMs,
      platform.newId,
      platform.onError,
      attachmentLimitsOf = { env ->
        factsByEnv.value[env]?.takeIf { it.live }?.let { live ->
          dev.deepu.fast.core.attach.AttachmentLimits(live.abilities.attachments, live.abilities.fileAttachmentMaxUploadBytes)
        }
      },
      conserveData = { conserveDataState.value },
    )
    followUps.value = if (stored.queuesFollowUps) FollowUp.Queue else FollowUp.Steer
    stores.store(
      Stores(storage, drafts, QueuedEdits(stored.queuedEdits, storage.user::keepQueuedEdit, storesScope, platform.bounds.draftSaveMs, platform.onError, platform.bounds.draftMaxWaitMs), feed, storesJob, images, { FileService(::port, ::originOf, { storage.user.registration(it)?.addedAtMs }, platform.blobs, CoroutineScope(storesScope.coroutineContext + platform.dispatchers.files), platform.dispatchers.files, platform.elapsedMs) }) {
        Launcher(
          storesScope, launches, lastLaunch?.takeIf { last -> stores.load()?.forgotten.orEmpty().none { it.value == last.environment } }, hosts.value.byEnv.keys, launchStore(storage.user), ::port, environments, facts,
          { env -> hosts.value.byEnv[env]?.engine?.shell }, platform.newId, platform.nowMs, platform.bounds.draftSaveMs, platform.onError, unsentThreads, images::launch, platform.bounds.draftMaxWaitMs,
        ) { env, thread, state -> hosts.value.byEnv[env]?.engine?.seedPaint(thread, state) }
      }
    )
    val installed =
      stored.registrations.map { registration ->
        val env = registration.owner.env
        scope.async { install(registration, storage, feed, stored.operations[env], stored.configCaches[env], env in stored.hasFacts) }
      }.awaitAll()
    for (host in installed) drafts.open(host.env)
    for (host in installed) host.engine?.firstListPaint?.await()
    swap(installed.associateBy { it.env })
    lookAtThreads()
    if (launches.isNotEmpty()) stores.load()?.launcher
    startups.value = Startup.Ready
    startObserving()
    for (host in installed) begin(host, storage, firstFrame = firstFrame)
    for (env in kept.mapTo(LinkedHashSet()) { it.ref.environmentId }) threadActions.value.resume(env)
    storesScope.launch {
      warm.join()
      guarded { storage.releaseAbandoned() }
      guarded { storage.releaseForgottenFiles(platform.blobs) }
      guarded { images.sweep() }
    }
  }

  private suspend fun install(
    registration: Registration,
    storage: Storage,
    feed: CacheFeed,
    readAtOpen: List<StoredOperation>? = null,
    storedConfigCache: String? = null,
    hasStoredFacts: Boolean = false,
    tunnel: ConnectTunnel? = null,
  ): Host {
    val env = registration.owner.env
    val images = stores.load()?.images
    return try {
      val origin = checkNotNull(Origin.parse(registration.origin)) { "unreadable origin for ${env.value}" }
      val grant = Grant()
      val auth = SessionAuthority(platform, registration, origin, grant) {
        warmed.load()?.join()
      }
      val configMemory = ConfigMemory.restored(env.value, appBuild, storedConfigCache, hasStoredFacts)
      val routes = HostRoutes(registration, auth, storage.user, platform, scope, configMemory) {
        val active = hosts.value.byEnv[env]?.engine
        if (active?.owner == registration.owner && networkAvailable.load()) active.networkChanged()
      }
      if (tunnel != null) routes.setTunnel(tunnel)
      val engine =
        EnvironmentEngine.open(
          EngineConfig(
            owner = registration.owner,
            storage = storage,
            cacheFeed = feed,
            connector = routes,
            fills = routes,
            scope = scope,
            dispatchers = platform.dispatchers.engine,
            nowMs = platform.nowMs,
            elapsedMs = platform.elapsedMs,
            front = latch::load,
            residents = residents,
            faults = { stream, fault -> if (fault.isDefect) platform.onError(StreamFaultError(env, stream, fault)) },
            onError = platform.onError,
            bounds = platform.bounds,
            ackWindow = lazy { configMemory.held()?.cache?.ackWindow ?: ackWindowOf(registration.descriptor) },
            label = registration.label,
            operationsReadAtOpen = readAtOpen,
            grant = grant,
            network = networkAvailable::load,
            metered = isMetered::load,
            screenOn = platform.screenOn,
            ahead = ahead,
            uploader = images?.uploader(env) ?: Uploader.NONE,
            threadsChanged = { listNews.trySend(Unit) },
            patches = actionsState.value.listPatches(env),
            scrollActive = scrollActive::load,
          )
        )
      Host(env, registration.label, registration.origin, engine, auth, routes, configMemory, storedConfigCache, MutableStateFlow(registration.nickname))
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Throwable) {
      platform.onError(failure)
      Host(env, registration.label, registration.origin, null, configMemory = ConfigMemory(env.value, appBuild), nickname = MutableStateFlow(registration.nickname))
    }
  }

  /** A pairing under way in [held]. It yields to every forget that finishes after it began. */
  private class Attempt(val held: Stores, val origin: Origin) {
    private val before = held.forgotten.size

    fun isForgotten(env: EnvironmentId): Boolean = env in held.forgotten.drop(before)
  }

  /** The network's part comes first and holds no lock, so a host that never answers holds up no other one. Once the host granted the code, the rest cannot be called off. */
  private suspend fun paired(target: PairingTarget): PairResult {
    val attempt = lifecycleLock.withLock { stores.load()?.let { Attempt(it, target.origin) } } ?: return PairResult.Failed(PairFailure.Unknown, "Storage is not open")
    val storage = attempt.held.storage
    return try {
      val descriptor = http.discover(target.origin)
      if (!descriptor.capability("accessTokenRenewal")) return PairResult.Failed(PairFailure.ProtocolMismatch, "Update the host to support renewable sessions")
      val env = EnvironmentId(descriptor.environmentId)
      refusal(attempt, env)?.let { return it }
      val ref = storage.reserve()
      try {
        val proofs = Proofs(platform.proofKeys.create(ref.key), platform.nowMs, platform.newId)
        val credential = http.pair(target, env, ref.key, proofs, platform.nowMs)
        withContext(NonCancellable) {
          storage.store(ref, Credential.encodeJson(credential))
          lifecycleLock.withLock { registered(attempt, descriptor, ref) }
        }
      } finally {
        withContext(NonCancellable) { guarded { storage.unstage(ref) } }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: PairingFailed) {
      PairResult.Failed(failure.reason, failure.message ?: failure.reason.name)
    } catch (failure: Exception) {
      platform.onError(failure)
      PairResult.Failed(PairFailure.Unknown, "Could not complete pairing")
    }
  }

  /** Why the address of [attempt], which says it is [env], may not have a code, or null when it may: a saved host is paired again only at an address it still has. */
  private suspend fun refusal(attempt: Attempt, env: EnvironmentId): PairResult.Failed? {
    if (attempt.isForgotten(env)) return PairResult.Failed(PairFailure.Unknown, "You forgot this host while it was pairing, so it was not saved. If the code no longer works, make a new one on the host.")
    val hosts = guarded { attempt.held.storage.user.registrations() } ?: return PairResult.Failed(PairFailure.Unknown, "Your saved hosts could not be read, so nothing was sent. Try again.")
    val saved = hosts.firstOrNull { it.owner.env == env } ?: return null
    if (saved.connectOnly || saved.routes.any { Origin.parse(it) == attempt.origin }) return null
    val name = saved.nickname ?: saved.label
    val known = saved.preferred
    val advice =
      if (Origin.parse(saved.origin)?.allows(attempt.origin) == true) "Pair at $known, or add this address in that host's settings."
      else "Pair at $known, or forget $name first and pair again here."
    return PairResult.Failed(PairFailure.AlreadySaved, "This address says it is $name, which is saved at another address. $advice")
  }

  private suspend fun registered(attempt: Attempt, descriptor: EnvironmentDescriptor, staged: CredentialRef): PairResult {
    val held = attempt.held
    if (stores.load() !== held) return PairResult.Failed(PairFailure.Unknown, "This app's data was reset while pairing. Make a new code and pair again.")
    val env = EnvironmentId(descriptor.environmentId)
    refusal(attempt, env)?.let { return it }
    var done = false
    try {
      held.drafts.flush(env)
      held.edits.drain(env)
      val tunnel = hosts.value.byEnv[env]?.routes?.tunnel
      val registration =
        held.storage.register(env, descriptor.label, attempt.origin.value, EnvironmentDescriptor.encodeJson(descriptor), platform.nowMs(), staged)
      val host = install(registration, held.storage, held.feed, tunnel = tunnel)
      held.drafts.open(env)
      answers.hostGone(env)
      swap(hosts.value.byEnv + (env to host))
      if (threadActions.isInitialized()) threadActions.value.resume(env)
      begin(host, held.storage)
      held.drafts.hostChanged(env)
      done = true
      return PairResult.Paired(env)
    } finally {
      if (!done) restore(env, held)
    }
  }

  private suspend fun restore(env: EnvironmentId, held: Stores) {
    if (hosts.value.byEnv[env]?.engine?.grantLease?.isCurrent == true) return
    val registration =
      try {
        held.storage.user.registration(env)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        platform.onError(failure)
        return
      }
    if (registration == null) {
      swap(hosts.value.byEnv - env)
      return
    }
    val host = install(registration, held.storage, held.feed)
    held.drafts.open(env)
    swap(hosts.value.byEnv + (env to host))
    if (threadActions.isInitialized()) threadActions.value.resume(env)
    begin(host, held.storage)
    held.drafts.hostChanged(env)
  }

  private fun begin(
    host: Host,
    storage: Storage,
    factsAtOpen: Map<EnvironmentId, String>? = null,
    firstFrame: Deferred<Unit>? = null,
  ) {
    val engine = host.engine ?: return
    engine.networkKnown()
    engine.lifecycleChanged()
    fun feed(text: String?) =
      FactsFeed(
        environment = host.env,
        sessions = engine.sessions,
        shell = engine.shell,
        published = factsByEnv,
        favoriteReceipt = host.favoriteReceipt,
        invalidate = { host.configReads.invalidate() },
        storedText = text,
        savedCache = host.storedConfigCache,
        memory = host.configMemory,
        saveFacts = { facts, cache -> storage.user.saveFactsAndConfigCache(engine.owner, facts, cache) },
        saveCache = { cache -> storage.user.saveConfigCache(engine.owner, cache) },
        onError = platform.onError,
      )
    val restored = factsAtOpen?.let { feed(it[host.env]) }
    host.feeding = scope.launch {
      firstFrame?.await()
      val facts = restored ?: feed(guarded { storage.user.facts(host.env) })
      facts.collect()
    }
  }

  private suspend fun forgotten(env: EnvironmentId, disconnect: Boolean = false): ForgetResult {
    val held = stores.load() ?: return ForgetResult.Failed
    val launcher = held.launcherOrNull()
    var leaving = emptyList<LaunchDraft.Leaving>()
    try {
      if (disconnect) {
        held.edits.drain(env)
        held.drafts.flush(env, requireSaved = true)
      }
      hosts.value.byEnv[env]?.engine?.close()
      leaving = launcher?.leaving(env).orEmpty()
      if (disconnect) {
        val owner = checkNotNull(hosts.value.byEnv[env]?.engine).owner
        held.storage.suspendConnect(owner, leaving.map { it.stored })
      } else {
        held.storage.forgetHost(env, leaving.map { it.stored }) { ImageService.fetchedPrefix(it.owner.env, it.addedAtMs) }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      platform.onError(failure)
      restore(env, held)
      if (env in hosts.value.byEnv) return ForgetResult.Failed
    }
    held.forgotten += env
    for (slot in held.drafts.close(env)) slot.end()
    launcher?.hostGone(env, leaving)
    if (threadActions.isInitialized()) threadActions.value.forget(env)
    answers.hostGone(env)
    held.edits.hostGone(env)
    swap(hosts.value.byEnv - env)
    held.filesOrNull()?.forget(env)
    guarded { held.images.forget(env) }
    return if (held.storage.clearForgotten(platform.blobs, platform.onError)) ForgetResult.Forgotten else ForgetResult.Unfinished
  }

  private suspend fun wiped() {
    startups.value = Startup.Loading
    startupConnectSelections.store(null)
    try {
      val held = stores.exchange(null)
      if (held == null) {
        wipeUnopened()
      } else {
        try {
          for (slot in held.drafts.closeAll()) slot.end()
          for (host in hosts.value.byEnv.values) {
            host.engine?.close()
            if (threadActions.isInitialized()) threadActions.value.forget(host.env)
            guarded { held.images.forget(host.env) }
          }
          answers.clear()
          swap(emptyMap())
          unsentThreads.value = emptyList()
          held.storage.fullReset(platform.fileExists, platform.blobs, platform.onError)
        } finally {
          held.job.cancel()
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Throwable) {
      platform.onError(failure)
      startups.value = Startup.Failed(StartupFailure.ResetIncomplete)
      return
    }
    boot()
  }

  private suspend fun wipeUnopened() = Storage.wipe(platform.driver, platform.paths, platform.files, platform.fileExists, vault, platform.blobs, platform.onError)

  private fun launchStore(user: UserStore): LaunchStore =
    object : LaunchStore {
      override suspend fun save(draft: StoredLaunchDraft, shares: Set<String>) = user.saveLaunchDraft(draft, shares)

      override suspend fun shared(id: String): StoredShare? = user.shared(id)

      override suspend fun saveLast(last: StoredLaunchLast) = user.saveLaunchLast(last)

      override suspend fun markThrown(draft: String, thrown: Boolean) = user.markThrown(draft, thrown)

      override suspend fun drop(draft: String) = user.dropLaunchDraft(draft)

      override suspend fun launched(draft: String, claim: LaunchClaim?, rest: StoredLaunchDraft): Int = user.launched(draft, claim, rest)
    }

  private fun grantOf(env: EnvironmentId) = hosts.value.byEnv[env]?.engine?.grantLease

  private suspend fun swap(byEnv: Map<EnvironmentId, Host>) {
    val before = hosts.value.byEnv
    val next = Hosts(hosts.value.generation + 1, byEnv)
    for (old in before.values) {
      if (byEnv[old.env] === old) continue
      old.toolGeneration.update { it + 1 }
      usage.value?.second?.forget(old.env)
      old.bodies?.close()
      old.feeding?.cancelAndJoin()
    }
    hosts.value = next
    if (before.isNotEmpty()) factsByEnv.update { all -> all.filterKeys { byEnv[it] === before[it] } }
    listNews.trySend(Unit)
    models.value = byEnv.values.map { model(it, it.engine?.link?.value) }
  }

  private fun linked(next: Hosts): Flow<Pair<Long, List<EnvironmentModel>>> {
    val all = next.byEnv.values.toList()
    val changes = all.flatMap { listOfNotNull(it.engine?.link, it.routes?.model, it.nickname) }
    if (changes.isEmpty()) return flowOf(next.generation to all.map { model(it, null) })
    return combine(changes) { _ -> next.generation to all.map { model(it, it.engine?.link?.value) } }
  }

  private fun ended(ref: ThreadRef, status: ThreadStatus): ThreadHandle = EndedHandle(ref, ThreadPresenter.unbound(status))

  private suspend fun <T> guarded(block: suspend () -> T): T? =
    try {
      block()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Throwable) {
      platform.onError(failure)
      null
    }

  internal fun startupHasConnectSelections(): Boolean? = startupConnectSelections.load()

  internal suspend fun selections() = guarded { withUser { it.connectSelections() } }.orEmpty()

  internal suspend fun <T> withUser(block: suspend (UserStore) -> T): T = lifecycleLock.withLock {
    block(checkNotNull(stores.load()).storage.user)
  }

  @Volatile internal var packageName = "dev.deepu.fast"

  override fun cloudAccount(http: CloudHttp, appVersion: String) =
    CloudAccountEngine(http, platform.vault, platform.proofKeys, platform.nowMs, platform.newId, appVersion, packageName)

  override fun connectRoutes() = hosts.value.byEnv.values.flatMap { it.routes?.savedRoutes().orEmpty() }

  override suspend fun attachConnect(account: CloudAccountEngine, access: CloudDial.Connected) {
    val env = access.credential.environmentId
    val original = hosts.value.byEnv[env]
    scope.async {
      lifecycleLock.withLock {
        val held = checkNotNull(stores.load())
        check(hosts.value.byEnv[env] === original && account.isCurrent(access))
        val route = account.plan(connectRoutes()).routes[env].orEmpty().single {
          it.source == Provenance.ManagedTunnel && it.origin.value == access.credential.origin
        }
        val tunnel = ConnectTunnel(route, account, platform.http)
        val marker = CredentialRef(tunnel.marker)
        if (original != null) {
          val routes = checkNotNull(original.routes)
          check(original.engine?.grantLease?.isCurrent == true)
          if (routes.connectOnly) {
            check(held.storage.user.registration(env)?.credential == marker)
            check(UserStore.selected(held.storage.user.connectSelections(), env, marker.key, checkNotNull(route.membership).linkedAtMs))
          }
          if (routes.tunnel?.route != route || routes.model.value.activeOrigin == null) routes.setTunnel(tunnel)
          return@withLock
        }
        check(held.storage.user.registration(env) == null)
        val descriptor = access.descriptor
        val registration = held.storage.register(env, descriptor.label, route.origin.value, EnvironmentDescriptor.encodeJson(descriptor), platform.nowMs(), marker)
        try {
          val host = install(registration, held.storage, held.feed, tunnel = tunnel)
          checkNotNull(host.engine)
          try {
            held.drafts.open(env)
            val edits = held.storage.user.queuedEdits(env)
            check(account.isCurrent(access)) { "Connect access changed" }
            held.edits.restore(edits)
            swap(hosts.value.byEnv + (env to host))
          } finally {
            if (hosts.value.byEnv[env] !== host) {
              held.edits.hostGone(env)
              host.engine.close()
            }
          }
          begin(host, held.storage)
          held.drafts.hostChanged(env)
        } finally {
          if (hosts.value.byEnv[env] == null) held.storage.suspendConnect(registration.owner, emptyList())
        }
      }
    }.await()
  }

  override suspend fun applyConnectPlan(planner: (List<ConnectRoute>) -> ConnectPlan) {
    scope.async {
      lifecycleLock.withLock {
        val held = stores.load() ?: return@withLock
        val plan = planner(connectRoutes())
        for (host in hosts.value.byEnv.values) {
          val routes = host.routes ?: continue
          if (!routes.connectOnly || routes.tunnel != null) continue
          val member = plan.routes[host.env]?.firstOrNull { it.source == Provenance.ManagedTunnel }?.membership
          val user = held.storage.user
          val key = user.registration(host.env)?.credential?.key
          if (member == null || key == null || key != platform.proofKeys.connectMarker(host.env, member.accountId) ||
            !UserStore.selected(user.connectSelections(), host.env, key, member.linkedAtMs)) {
            check(forgotten(host.env, disconnect = true) != ForgetResult.Failed)
          }
        }
        for (removed in plan.removed) {
          val host = hosts.value.byEnv[removed.id] ?: continue
          val routes = host.routes ?: continue
          if (routes.tunnel?.route != removed) continue
          val replacement = plan.routes[removed.id]?.find { it.source == Provenance.ManagedTunnel && it.membership == removed.membership }
          if (replacement != null) {
            routes.setTunnel(checkNotNull(routes.tunnel).moved(replacement))
          } else if (routes.connectOnly) {
            check(forgotten(removed.id, disconnect = true) != ForgetResult.Failed)
          } else {
            routes.setTunnel(null)
          }
        }
        if (plan.deleteCredentials.isNotEmpty()) {
          val kept = held.storage.user.registrations().mapTo(mutableSetOf()) { it.credential }
          for (ref in plan.deleteCredentials - kept) vault.delete(ref)
        }
      }
    }.await()
  }

  override fun pullRequests(scope: CoroutineScope, diff: PullRequestDiffTransport?) =
    PullRequestsStore(scope, LivePulls(this), diff ?: PullRequestDiffTransport { request ->
      val env = request.ref.environment
      val host = checkNotNull(hosts.value.byEnv[env])
      fun valid() = hosts.value.byEnv[env] === host && host.engine?.grantLease?.isCurrent == true &&
        host.engine.permissions.allows("orchestration:read")
      check(valid())
      checkNotNull(host.routes).diff(request).also { check(valid()) }
    }, platform.dispatchers.background)

  override fun terminals(environment: EnvironmentId) = port(environment)?.sessions?.let { TerminalHost(it) }

  private companion object {
    fun model(host: Host, link: LinkState?): EnvironmentModel {
      val session = host.routes?.session ?: SessionModel.Renewing
      val routes = host.routes?.model?.value
      val status = when {
        session is SessionModel.SignedOut || link == LinkState.Unauthorized -> LinkStatus.NeedsPairing
        link == LinkState.Connecting -> LinkStatus.Connecting
        link == LinkState.Online -> if (routes?.activeOrigin != null) LinkStatus.Online else LinkStatus.Connecting
        link is LinkState.Offline -> LinkStatus.Offline
        else -> LinkStatus.Failed
      }
      val origin = routes?.activeOrigin ?: routes?.routes?.firstOrNull()?.origin ?: host.origin
      return EnvironmentModel(host.env, host.nickname.value ?: host.label, origin, status, session, hostLabel = host.label)
    }

    fun nicknameOf(raw: String): String? = raw.replace(WHITESPACE, " ").trim().take(NICKNAME_MAX).trim().ifEmpty { null }

    private val WHITESPACE = Regex("\\s+")
    private const val NICKNAME_MAX = 64
    private const val WARM_SNAPSHOTS_TTL_MS = 180_000L

    fun ackWindowOf(descriptor: String): Int = EnvironmentDescriptor.ackWindowOf(descriptor)
  }
}
