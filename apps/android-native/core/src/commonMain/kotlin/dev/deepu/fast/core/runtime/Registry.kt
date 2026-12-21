package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionHost
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.ActionsModel
import dev.deepu.fast.core.actions.ArchivedHandle
import dev.deepu.fast.core.actions.ArchivedState
import dev.deepu.fast.core.actions.ClosedArchived
import dev.deepu.fast.core.actions.LiveArchived
import dev.deepu.fast.core.actions.ThreadActions
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.EnvironmentHttp
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.auth.PairedVault
import dev.deepu.fast.core.auth.PairingFailed
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.engine.CacheFeed
import dev.deepu.fast.core.engine.ConfigMemory
import dev.deepu.fast.core.engine.DemandStateFlow
import dev.deepu.fast.core.engine.EngineConfig
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.HostRoutes
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.StreamFault
import dev.deepu.fast.core.engine.StreamKey
import dev.deepu.fast.core.engine.WireConnector
import dev.deepu.fast.core.facts.FactsFeed
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.newthread.EndedNewThread
import dev.deepu.fast.core.newthread.Launcher
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.outbox.Uploader
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.present.HostListOutput
import dev.deepu.fast.core.present.MultiHostMerger
import dev.deepu.fast.core.present.Revisions
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadPresenter
import dev.deepu.fast.core.present.ThreadStatus
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
  val port: HostPort? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { engine?.let { HostPort(it.sessions, it.link, it::hurry) } }
  @Volatile var savedNickname: String? = nickname.value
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
    val feed: CacheFeed,
    val job: CompletableJob,
    val images: ImageService,
    makeLauncher: () -> Launcher,
  ) {
    private val heldLauncher = lazy(LazyThreadSafetyMode.SYNCHRONIZED, makeLauncher)

    val launcher: Launcher
      get() = heldLauncher.value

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
  private val stores = AtomicReference<Stores?>(null)
  private val warmed = AtomicReference<Job?>(null)
  private val vault = PairedVault(platform.vault, platform.proofKeys)
  private val http by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { EnvironmentHttp(platform.http) }
  internal val residents = Residents(platform.bounds) { owner -> hosts.value.byEnv[owner.env]?.engine?.takeIf { it.owner == owner }?.shed() }
  private val hosts = MutableStateFlow(Hosts(0, emptyMap()))
  private val startups = MutableStateFlow<Startup>(Startup.Loading)
  private val lists = MutableStateFlow(ThreadListModel.empty(Revisions.next()))
  private val listObserved = AtomicBoolean(false)
  private val observedEngines = AtomicReference<Set<EnvironmentEngine>>(emptySet())
  private val mergeJob = AtomicReference<Job?>(null)
  private val mergerRef = AtomicReference<MultiHostMerger?>(MultiHostMerger())
  private val requestedPages = HashMap<EnvironmentId, Int>()
  private val requestedFrontier = HashMap<EnvironmentId, SettledCursor>()
  @Volatile private var settledVisibleCount = 0
  private val models = MutableStateFlow<List<EnvironmentModel>>(emptyList())
  private val factsByEnv = MutableStateFlow<Map<EnvironmentId, HostFacts>>(emptyMap())
  private val actionsState = MutableStateFlow(ActionsModel(emptyList(), emptyList()))
  private val threadActions = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { ThreadActions(scope, ::actionHost, platform.newId, actionsState) }

  override val startup: StateFlow<Startup> = startups.asStateFlow()
  override val environments: StateFlow<List<EnvironmentModel>> = models.asStateFlow()
  override val threads: StateFlow<ThreadListModel> =
    DemandStateFlow(
      inner = lists,
      onDemand = ::onListDemand,
      onRead = ::catchUpMergedList,
    )
  override val facts: StateFlow<Map<EnvironmentId, HostFacts>> = factsByEnv.asStateFlow()
  override val actions: StateFlow<ActionsModel> = actionsState.asStateFlow()

  /** [env]'s plain lane, or null while it has no engine. */
  internal fun port(env: EnvironmentId): HostPort? = hosts.value.byEnv[env]?.port

  internal val engines: List<EnvironmentEngine>
    get() = hosts.value.byEnv.values.mapNotNull { it.engine }

  private fun startObserving() {
    if (observing) return
    observing = true
    if (listObserved.load()) startMergeCollector()
    scope.launch { hosts.flatMapLatest(::linked).collect { (generation, list) -> if (generation == hosts.value.generation) models.value = list } }
  }

  private fun onListDemand(active: Boolean) {
    listObserved.store(active)
    reconcileEngineObservers()
    if (active) {
      catchUpMergedList()
      if (observing) startMergeCollector()
    } else {
      mergeJob.exchange(null)?.cancel()
    }
  }

  private fun startMergeCollector() {
    val next = scope.launch { hosts.flatMapLatest(::merged).collect { (generation, model) -> if (generation == hosts.value.generation) publish(model) } }
    val prev = mergeJob.exchange(next)
    prev?.cancel()
    if (!listObserved.load() && mergeJob.compareAndSet(next, null)) next.cancel()
  }

  private fun reconcileEngineObservers() {
    while (true) {
      val prev = observedEngines.load()
      val want = if (listObserved.load()) hosts.value.byEnv.values.mapNotNull { it.engine }.toSet() else emptySet()
      if (prev == want) return
      if (observedEngines.compareAndSet(prev, want)) {
        for (engine in want) if (engine !in prev) engine.addListObserver()
        for (engine in prev) if (engine !in want) engine.removeListObserver()
        return
      }
    }
  }

  private fun catchUpMergedList() {
    val byEnv = hosts.value.byEnv
    val pairs = ArrayList<Pair<EnvironmentId, HostListOutput>>(byEnv.size)
    for (host in byEnv.values) {
      val engine = host.engine ?: continue
      pairs.add(host.env to engine.currentHostList())
    }
    val model = mergeAndGrow(pairs, byEnv)
    publish(model)
  }

  override fun settledDemand(visibleCount: Int) {
    val wanted = visibleCount.coerceAtLeast(0)
    settledVisibleCount = wanted
    val byEnv = hosts.value.byEnv
    if (wanted == 0) {
      withMerger {
        requestedPages.clear()
        requestedFrontier.clear()
      }
      for (host in byEnv.values) host.engine?.wantedOlderSettledPages(0)
      return
    }
    val pairs = ArrayList<Pair<EnvironmentId, HostListOutput>>(byEnv.size)
    for (host in byEnv.values) {
      val engine = host.engine ?: continue
      pairs.add(host.env to engine.currentHostList())
    }
    val model = mergeAndGrow(pairs, byEnv)
    publish(model)
  }

  override fun retryOlderSettled() {
    for (host in hosts.value.byEnv.values) host.engine?.retryOlderSettled()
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
    for (host in hosts.value.byEnv.values) host.engine?.lifecycleChanged()
    if (event == AppLifecycle.Background) stores.load()?.let { held ->
      held.drafts.flushAll()
      held.launcherOrNull()?.flush()
    }
  }

  override fun network(event: NetworkEvent) {
    networkAvailable.store(event == NetworkEvent.Available)
    for (host in hosts.value.byEnv.values) host.engine?.networkChanged()
  }

  override fun trimMemory(pressure: MemoryPressure) {
    for (host in hosts.value.byEnv.values) host.engine?.trimMemory(pressure)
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

  override fun thread(ref: ThreadRef): ThreadHandle {
    if (startups.value !is Startup.Ready) return ended(ref, ThreadStatus.Unpaired)
    val host = hosts.value.byEnv[ref.environmentId] ?: return ended(ref, ThreadStatus.Unpaired)
    val engine = host.engine ?: return ended(ref, ThreadStatus.Failed)
    val bind = stores.load()?.drafts?.bind(ref) ?: return ended(ref, ThreadStatus.Unpaired)
    val lease = engine.open(ref.threadId)
    if (lease == null) {
      bind.slot.unbind()
      return ended(ref, ThreadStatus.Unpaired)
    }
    return LiveHandle(ref, lease, bind, engine.grantLease, platform.newId, stores.load()?.images) { factsByEnv.value[ref.environmentId]?.abilities?.attachments == true }
  }

  override fun newThread(): NewThreadHandle {
    if (startups.value !is Startup.Ready) return EndedNewThread()
    return stores.load()?.launcher?.open() ?: EndedNewThread()
  }

  override fun prefetch(ref: ThreadRef) {
    if (startups.value !is Startup.Ready) return
    hosts.value.byEnv[ref.environmentId]?.engine?.prefetch(ref.threadId)
  }

  override fun cancelPrefetch(ref: ThreadRef) {
    hosts.value.byEnv[ref.environmentId]?.engine?.cancelPrefetch(ref.threadId)
  }

  override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? {
    val images = stores.load()?.images ?: return null
    return guarded { images.file(environment, ref) }
  }

  private fun originOf(env: EnvironmentId): String? {
    val host = hosts.value.byEnv[env] ?: return null
    val routes = host.routes?.model?.value
    return routes?.activeOrigin ?: routes?.routes?.firstOrNull()?.origin ?: host.origin
  }

  override fun perform(ref: ThreadRef, command: ThreadCommand): ActionId? = threadActions.value.perform(ref, command)

  override fun retryAction(id: ActionId) = threadActions.value.retry(id)

  override fun dismissAction(id: ActionId) = threadActions.value.dismiss(id)

  override fun archived(environment: EnvironmentId): ArchivedHandle {
    if (startups.value !is Startup.Ready) return ClosedArchived(ArchivedState.Loading)
    val host = hosts.value.byEnv[environment] ?: return ClosedArchived(ArchivedState.Failed)
    val port = host.port ?: return ClosedArchived(ArchivedState.Failed)
    return LiveArchived(environment, host.label, port, threadActions.value, scope, platform.nowMs)
  }

  private fun actionHost(env: EnvironmentId): ActionHost? {
    if (startups.value !is Startup.Ready) return null
    val host = hosts.value.byEnv[env] ?: return null
    return ActionHost(host.port ?: return null, host.engine ?: return null) { facts.value[env]?.abilities?.forceStop == true }
  }

  override suspend fun pair(link: String): PairResult = scope.async { lifecycleLock.withLock { paired(link) } }.await()

  override suspend fun forget(environment: EnvironmentId) {
    scope.async { lifecycleLock.withLock { forgotten(environment) } }.await()
  }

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
        Storage.open(platform.driver, platform.paths, platform.files, vault, platform.dispatchers.storage, storesScope, platform.newId)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Throwable) {
        storesJob.cancel()
        platform.onError(failure)
        startups.value = Startup.Failed(StartupFailure.StorageUnopenable)
        return
      }
    val readAtOpen = storage.takeOperationsReadAtOpen()
    val factsAtOpen = storage.takeFactsReadAtOpen()
    val configCachesAtOpen = storage.takeConfigCachesReadAtOpen()
    val read =
      try {
        storage.user.registrations()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Throwable) {
        platform.onError(failure)
        null
      }
    val registrations = read.orEmpty()
    val drafts = Drafts(storage.user, storesScope, platform.bounds.draftSaveMs, ::grantOf, platform.onError)
    val feed = CacheFeed(storage.cacheEvents, storesScope)
    val images = ImageService({ storage.user }, platform.blobs, ::port, ::originOf, storesScope, platform.nowMs, platform.newId, platform.onError)
    stores.store(
      Stores(storage, drafts, feed, storesJob, images) {
        Launcher(
          storesScope, storage.launchDraftAtOpen, read?.mapTo(HashSet()) { it.owner.env }, { draft, claim -> storage.user.saveLaunchDraft(draft, claim) }, ::port, environments, facts, { env -> hosts.value.byEnv[env]?.engine?.shell },
          platform.newId, platform.bounds.draftSaveMs, platform.onError, images.launch,
        ) { env, thread, state -> hosts.value.byEnv[env]?.engine?.seedPaint(thread, state) }
      }
    )
    val installed =
      when (registrations.size) {
        0 -> emptyList()
        1 -> {
          val reg = registrations[0]
          val env = reg.owner.env
          listOf(install(reg, storage, feed, readAtOpen[env], configCachesAtOpen[env], env in factsAtOpen))
        }
        else ->
          registrations.map { registration ->
            val env = registration.owner.env
            scope.async { install(registration, storage, feed, readAtOpen[env], configCachesAtOpen[env], env in factsAtOpen) }
          }.awaitAll()
      }
    for (host in installed) drafts.open(host.env)
    for (host in installed) host.engine?.firstListPaint?.await()
    swap(installed.associateBy { it.env })
    startups.value = Startup.Ready
    startObserving()
    for (host in installed) begin(host, storage, factsAtOpen, firstFrame)
    storesScope.launch {
      warm.join()
      guarded { storage.releaseAbandoned() }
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
            uploader = images?.uploader(env) ?: Uploader.NONE,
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

  private suspend fun paired(link: String): PairResult {
    val held = stores.load() ?: return PairResult.Failed(PairFailure.Unknown, "Storage is not open")
    val target =
      when (val parsed = PairingLinks.parse(link)) {
        is PairingParse.Ok -> parsed.target
        is PairingParse.Invalid -> return PairResult.Failed(PairFailure.InvalidLink, parsed.reason)
      }
    val descriptor: EnvironmentDescriptor
    try {
      descriptor = http.discover(target.origin)
      if (!descriptor.capability("accessTokenRenewal")) {
        return PairResult.Failed(PairFailure.ProtocolMismatch, "Update the host to support renewable sessions")
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: PairingFailed) {
      return PairResult.Failed(failure.reason, failure.message ?: failure.reason.name)
    } catch (failure: Exception) {
      return PairResult.Failed(PairFailure.Unknown, "Could not complete pairing")
    }
    val env = EnvironmentId(descriptor.environmentId)
    var done = false
    try {
      val registration =
        held.storage.register(
          env, descriptor.label, target.origin.value, EnvironmentDescriptor.encodeJson(descriptor),
          platform.nowMs(),
        ) { ref ->
          val proofs = Proofs(platform.proofKeys.create(ref.key), platform.nowMs, platform.newId)
          val credential = http.pair(target, env, ref.key, proofs, platform.nowMs)
          held.drafts.flush(env)
          Credential.encodeJson(credential)
        }
      val host = install(registration, held.storage, held.feed)
      held.drafts.open(env)
      if (threadActions.isInitialized()) threadActions.value.forget(env)
      swap(hosts.value.byEnv + (env to host))
      begin(host, held.storage)
      held.drafts.hostChanged(env)
      done = true
      return PairResult.Paired(env)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: PairingFailed) {
      return PairResult.Failed(failure.reason, failure.message ?: failure.reason.name)
    } catch (failure: Exception) {
      platform.onError(failure)
      return PairResult.Failed(PairFailure.Unknown, "Could not complete pairing")
    } finally {
      if (!done) restore(env, held)
    }
  }

  private suspend fun restore(env: EnvironmentId, held: Stores) {
    if (hosts.value.byEnv[env]?.engine?.grantLease?.isCurrent == true) return
    val registration = guarded { held.storage.user.registration(env) }
    if (registration == null) {
      swap(hosts.value.byEnv - env)
      return
    }
    val host = install(registration, held.storage, held.feed)
    held.drafts.open(env)
    swap(hosts.value.byEnv + (env to host))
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

  private suspend fun forgotten(env: EnvironmentId) {
    val held = stores.load() ?: return
    for (slot in held.drafts.close(env)) slot.end()
    val launcher = held.launcherOrNull() ?: if (held.storage.launchDraftAtOpen?.environment == env.value) held.launcher else null
    val launch = launcher?.hostGone(env)
    hosts.value.byEnv[env]?.engine?.close()
    if (threadActions.isInitialized()) threadActions.value.forget(env)
    swap(hosts.value.byEnv - env)
    held.storage.forgetHost(env, launch)
    guarded { held.images.forget(env) }
  }

  private suspend fun wiped() {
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
          }
          swap(emptyMap())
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

  private fun grantOf(env: EnvironmentId) = hosts.value.byEnv[env]?.engine?.grantLease

  private suspend fun swap(byEnv: Map<EnvironmentId, Host>) {
    val before = hosts.value.byEnv
    val next = Hosts(hosts.value.generation + 1, byEnv)
    for (old in before.values) if (byEnv[old.env] !== old) old.feeding?.cancelAndJoin()
    hosts.value = next
    reconcileEngineObservers()
    withMerger { merger ->
      merger.reset()
      val iterator = requestedPages.keys.iterator()
      while (iterator.hasNext()) {
        val id = iterator.next()
        if (id !in byEnv) {
          iterator.remove()
          requestedFrontier.remove(id)
        }
      }
    }
    if (before.isNotEmpty()) factsByEnv.update { all -> all.filterKeys { byEnv[it] === before[it] } }
    if (listObserved.load()) catchUpMergedList()
    models.value = byEnv.values.map { model(it, it.engine?.link?.value) }
  }

  private fun merged(next: Hosts): Flow<Pair<Long, ThreadListModel>> {
    val active = next.byEnv.values.mapNotNull { host -> host.engine?.let { host.env to it } }
    if (active.isEmpty()) return flowOf(next.generation to ThreadListModel.empty(Revisions.next()))
    return combine(active.map { it.second.hostList }) { each ->
      val pairs = ArrayList<Pair<EnvironmentId, HostListOutput>>(each.size)
      for (i in each.indices) pairs.add(active[i].first to each[i])
      next.generation to mergeAndGrow(pairs, next.byEnv)
    }
  }

  private fun mergeAndGrow(pairs: List<Pair<EnvironmentId, HostListOutput>>, byEnv: Map<EnvironmentId, Host>): ThreadListModel {
    val outputs = ArrayList<HostListOutput>(pairs.size)
    for (i in pairs.indices) outputs.add(pairs[i].second)
    var toGrow: ArrayList<Pair<EnvironmentEngine, Int>>? = null
    val model =
      withMerger { merger ->
        val merged = merger.merge(outputs)
        val wanted = settledVisibleCount
        val frontier = merger.lastFrontier
        if (wanted > 0 && merger.listedSettledCount < wanted && frontier != null) {
          for (i in pairs.indices) {
            val (env, out) = pairs[i]
            if (out.olderSettledFrontier == frontier && !out.olderSettledLoading && !out.olderSettledFailed && requestedFrontier[env] != frontier) {
              val engine = byEnv[env]?.engine ?: continue
              val nextPages = (requestedPages[env] ?: 0) + 1
              requestedPages[env] = nextPages
              requestedFrontier[env] = frontier
              val list = toGrow ?: ArrayList<Pair<EnvironmentEngine, Int>>(2).also { toGrow = it }
              list.add(engine to nextPages)
            }
          }
        }
        merged
      }
    toGrow?.forEach { (engine, pages) -> engine.wantedOlderSettledPages(pages) }
    return model
  }

  private inline fun <R> withMerger(block: (MultiHostMerger) -> R): R {
    while (true) {
      val merger = mergerRef.exchange(null)
      if (merger != null) {
        try {
          return block(merger)
        } finally {
          mergerRef.store(merger)
        }
      }
    }
  }

  private fun linked(next: Hosts): Flow<Pair<Long, List<EnvironmentModel>>> {
    val all = next.byEnv.values.toList()
    val changes = all.flatMap { listOfNotNull(it.engine?.link, it.routes?.model, it.nickname) }
    if (changes.isEmpty()) return flowOf(next.generation to all.map { model(it, null) })
    return combine(changes) { _ -> next.generation to all.map { model(it, it.engine?.link?.value) } }
  }

  private fun publish(model: ThreadListModel) {
    val current = lists.value
    if (model === current || (model.anyTicking == current.anyTicking && model.olderSettled == current.olderSettled && model.sections.sameContentAs(current.sections))) return
    lists.value = model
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

  private companion object {
    fun model(host: Host, link: LinkState?): EnvironmentModel {
      val session = host.auth?.session ?: SessionModel.Renewing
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

    fun ackWindowOf(descriptor: String): Int = EnvironmentDescriptor.ackWindowOf(descriptor)
  }
}
