package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.*
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntime
import dev.deepu.fast.core.persist.SnapshotKind
import dev.deepu.fast.core.usage.status
import dev.deepu.fast.core.usage.UsageStatus
import dev.deepu.fast.core.usage.UsageCache
import dev.deepu.fast.core.usage.UsageProgress
import dev.deepu.fast.core.usage.cachedUsage
import dev.deepu.fast.core.usage.UsageCodec
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds
import dev.deepu.fast.core.usage.UsageRange
import dev.deepu.fast.core.usage.UsageSnapshot
import dev.deepu.fast.core.usage.UsageSummary
import dev.deepu.fast.core.wire.*
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SavedResources(val identity: SessionIdentity, val value: HostResources) {
  private val saved = TimeSource.Monotonic.markNow()
  val fresh get() = saved.elapsedNow() < 30.seconds
}

internal class SavedDetails(val identity: SessionIdentity, val revision: Seq, val value: ThreadDetails)

internal class UsageRead(val identity: SessionIdentity, val range: UsageRange, val snapshot: UsageSnapshot) {
  private val loaded = TimeSource.Monotonic.markNow()
  val fresh get() = loaded.elapsedNow() < 30.seconds && snapshot.status() == UsageStatus.Online
}

internal class ConfigReads {
  private class Read(val session: SessionPort, val readers: MutableStateFlow<List<() -> Boolean>>, val reply: Deferred<ToolResult<DemandConfig>>)

  private val lock = Mutex()
  private var pending: Read? = null
  private var cached: ToolResult.Ok<DemandConfig>? = null
  private var digest: String? = null
  private var limitsSession: SessionIdentity? = null
  private var limits = mutableMapOf<Pair<String, String>, List<RuntimeLimit>>()

  suspend fun limits(identity: SessionIdentity, query: ModeLimitsQuery, fetch: suspend () -> ToolResult<List<RuntimeLimit>>): ToolResult<List<RuntimeLimit>> {
    val key = query.instanceId to query.cwd
    val current = lock.withLock {
      if (limitsSession !== identity) {
        limitsSession = identity
        limits = mutableMapOf()
      }
      limits[key]?.let { return ToolResult.Ok(it, identity) }
      limits
    }
    return fetch().also { result ->
      if (result is ToolResult.Ok) lock.withLock {
        if (current === limits) {
          if (limits.size >= 64) limits.remove(limits.keys.first())
          limits[key] = result.value
        }
      }
    }
  }

  suspend fun invalidate() = lock.withLock {
    cached = null
    limits = mutableMapOf()
    pending?.reply?.cancel()
    pending = null
  }

  suspend fun read(
    session: SessionPort,
    identity: SessionIdentity,
    configDigest: String?,
    scope: CoroutineScope,
    allowed: () -> Boolean,
    fetch: suspend (() -> Boolean) -> ToolResult<DemandConfig>,
  ): ToolResult<DemandConfig> {
    val read = lock.withLock {
      cached?.let { if (it.session === identity && digest == configDigest) return it }
      val held = pending?.takeIf { it.session === session && digest == configDigest && it.reply.isActive }
      if (held != null) {
        held.readers.value += allowed
        held
      } else {
        digest = configDigest
        cached = null
        val readers = MutableStateFlow(listOf(allowed))
        val reply = scope.async { fetch { readers.value.any { it() } } }
        Read(session, readers, reply).also { pending = it }
      }
    }
    return try {
      read.reply.await().also { result ->
        if (result is ToolResult.Ok) lock.withLock {
          if (pending === read && allowed()) cached = result
        }
      }
    } finally {
      withContext(NonCancellable) {
        lock.withLock {
          read.readers.value -= allowed
          if (read.readers.value.isEmpty()) {
            read.reply.cancel()
            if (pending === read) pending = null
          }
        }
      }
    }
  }
}

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class HostTools internal constructor(
  val environment: EnvironmentId,
  private val host: Host?,
  private val scope: CoroutineScope,
  private val decode: CoroutineDispatcher,
  private val newId: () -> String,
  private val facts: MutableStateFlow<Map<EnvironmentId, HostFacts>>,
  private val current: () -> Boolean,
) {
  private val port = host?.port
  private val session = port?.sessions?.value
  private val generation = host?.toolGeneration?.value
  private val closed = MutableStateFlow(false)
  private val searches = MutableStateFlow<Job?>(null)
  private val restrictions = MutableStateFlow<Job?>(null)
  val identity: SessionIdentity? = session?.info?.getCompleted()?.identity

  fun close() {
    closed.value = true
  }

  private fun valid() = !closed.value && current() && session != null && port?.sessions?.value === session && !session.ended.isCompleted &&
    host?.toolGeneration?.value == generation && host?.engine?.grantLease?.isCurrent == true

  private fun ThreadView.confirmedState() = if (identity != null && confirmedSession === identity) state else null

  private fun confirmedThread(id: ThreadId) = host?.engine?.threadView(id)?.value?.confirmedState()
    ?.takeUnless { it.meta.deletedAt.isPresent || it.meta.archivedAt.isPresent }

  private fun shell() = host?.engine?.shell?.value?.takeIf { it.confirmedSession === identity && identity != null }?.state

  fun workspace(thread: ThreadId): Workspace? = projectWorkspace(thread)?.first

  fun projectWorkspace(thread: ThreadId): Pair<Workspace, ProjectId>? {
    if (!valid() || host?.engine?.mayRead(thread) != true) return null
    val state = shell() ?: return null
    val row = state.threads[thread.value]
    val detail = host.engine.threadView(thread)?.value
    if (detail?.freshness == Freshness.Deleted || detail?.freshness == Freshness.Forbidden) return null
    val meta = detail?.confirmedState()?.meta
    if (meta != null && (meta.archivedAt.isPresent || meta.deletedAt.isPresent)) return null
    if (row == null) {
      val cut = state.olderSettled?.before ?: return null
      if (!cut.isPresent || meta == null || !meta.lineage.listed || host.engine.leftShell(thread)) return null
      if (meta.settledOverride != SettledOverride.Settled || !meta.settledAt.isPresent || meta.settledAt.epochMs >= cut.epochMs) return null
    } else {
      if (row.deletedAt.isPresent || row.archivedAt.isPresent) return null
      if (meta != null && (meta.worktreePath != row.worktreePath || meta.projectId != row.projectId)) return null
    }
    val projectId = row?.projectId ?: meta?.projectId ?: return null
    val project = state.projects[projectId.value] ?: return null
    if (project.archivedAt.isPresent) return null
    val cwd = row?.worktreePath ?: meta?.worktreePath ?: project.workspaceRoot
    return if (cwd.isBlank()) null else Workspace(environment, thread, cwd) to projectId
  }

  private fun ended(lane: HostPort, owner: Host) =
    combine(lane.sessions, owner.toolGeneration, closed) { active, epoch, done -> active !== session || epoch != generation || done }

  fun detailsRevisions(thread: ThreadId): Flow<Seq> {
    val view = host?.engine?.threadView(thread) ?: return emptyFlow()
    if (port == null || identity == null) return emptyFlow()
    return combine(view, ended(port, host)) { state, done -> if (done) null else state }
      .takeWhile { it != null }
      .mapNotNull { if (it?.confirmedSession === identity) it?.state?.detailsRevision else null }
      .distinctUntilChanged()
  }

  private suspend fun <T> bound(
    permission: String,
    matches: () -> Boolean = { true },
    latest: MutableStateFlow<Job?>? = null,
    operation: suspend (HostPort, SessionPort, () -> Boolean) -> ToolResult<T>,
  ): ToolResult<T> {
    if (session == null || port == null || host?.engine == null) return ToolResult.Disconnected
    fun invalid() = when {
      !valid() || !matches() -> ToolResult.Stale
      !host.engine.permissions.allows(permission) -> ToolResult.Denied
      else -> null
    }
    invalid()?.let { return it }
    return coroutineScope {
      val work = async(decode, start = CoroutineStart.LAZY) {
        invalid() ?: try {
          val job = currentCoroutineContext().job
          operation(port, session) { job.isActive && invalid() == null }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: WireFault) {
          ToolResult.Malformed
        } catch (_: IllegalArgumentException) {
          ToolResult.Malformed
        }
      }
      latest?.getAndUpdate { work }?.cancel()
      val end = session.ended.invokeOnCompletion { work.cancel() }
      val watch = launch(start = CoroutineStart.UNDISPATCHED) {
        ended(port, host).first { it }
        work.cancel()
      }
      try {
        val answer = work.await()
        if (latest != null && latest.value !== work) ToolResult.Stale else invalid() ?: answer
      } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        ToolResult.Stale
      } finally {
        latest?.compareAndSet(work, null)
        end.dispose()
        watch.cancel()
      }
    }
  }

  private inline fun <A, B> Outcome<A>.result(map: (A) -> B): ToolResult<B> =
    resolve { ToolResult.Ok(map(it), checkNotNull(identity)) }

  private inline fun <A, B> Outcome<A>.resolve(map: (A) -> ToolResult<B>): ToolResult<B> = when (this) {
    is Outcome.Ok -> map(value)
    is Outcome.Refused -> if (tag == "Unsupported") ToolResult.Unsupported else ToolResult.Refused(tag, message)
    Outcome.NotPermitted -> ToolResult.Denied
    Outcome.Offline -> ToolResult.Disconnected
    Outcome.Unconfirmed -> ToolResult.Unconfirmed
    is Outcome.Unreadable -> ToolResult.Malformed
  }

  private suspend fun <P, R, T> read(
    rpc: Rpc<P, R>,
    payload: P,
    permission: String = READ,
    matches: () -> Boolean = { true },
    latest: MutableStateFlow<Job?>? = null,
    map: (R) -> T,
  ) = bound(permission, matches, latest) { lane, live, allowed ->
    lane.callOn(live, rpc.raw(), payload, allowed).result { text -> map(rpc.read(JsonReader(text))) }
  }

  private fun <P> Rpc<P, *>.raw(): Rpc<P, String> = Rpc(tag, write) { reader ->
    if (reader.limit - reader.pos > 8_388_608) reader.fail("tool reply too large")
    reader.readRaw()
  }

  val canOperateTerminal get() = valid() && host?.engine?.permissions?.allows("terminal:operate") == true
  val canReadTerminal get() = valid() && host?.engine?.permissions?.allows("terminal:read") == true

  suspend fun usage(range: UsageRange, previous: UsageSummary?): ToolResult<UsageSnapshot> = bound(READ) { lane, live, allowed ->
    val owner = checkNotNull(host)
    val engine = checkNotNull(owner.engine)
    val identity = checkNotNull(identity)
    val progress = currentCoroutineContext()[UsageProgress]
    val held = owner.usage.value?.takeIf { it.identity === identity && it.range == range }
    if (progress?.refresh == false && held?.fresh == true) return@bound ToolResult.Ok(held.snapshot, identity)
    val cached = held?.snapshot ?: if (previous == null && progress != null) engine.cachedUsage(range) else null
    if (!allowed()) return@bound ToolResult.Stale
    if (cached != null) progress?.send(cached, true)
    val prior = (previous ?: cached?.summary)?.takeIf { it.range == range && !it.filtered }
    val raw = lane.callOn(live, PlainRpcs.getConfig.raw(), Unit, allowed)
    val config = raw.result(UsageCodec::quotas)
    if (!allowed()) return@bound ToolResult.Stale
    if (config !is ToolResult.Ok) {
      if (config is ToolResult.Denied) {
        owner.usage.value = null
        engine.cache.save(engine.owner, SnapshotKind.Usage, null)
      }
      return@bound config
    }
    val snapshot = config.value.copy(summary = prior)
    owner.usage.value = UsageRead(identity, range, snapshot)
    engine.cache.save(engine.owner, SnapshotKind.Usage, UsageCache.encode(snapshot))
    if (raw is Outcome.Ok) scope.launch(decode) {
      val cache = owner.snapshots.value?.takeIf { it.session === live } ?: return@launch
      val admin = dev.deepu.fast.core.admin.adminHost(engine, lane, live, owner.nickname.value ?: owner.label)
      val page = dev.deepu.fast.core.admin.AdminPage.Both
      val row = runCatching { dev.deepu.fast.core.admin.AdminCodec.config(admin, raw.value, page) }.getOrNull()
      if (row != null && admin.canRead) cache.admin.update { it + (page to row) }
    }
    ToolResult.Ok(snapshot, identity)
  }

  internal suspend fun history(range: UsageRange, previous: UsageSummary?): ToolResult<UsageSummary> = bound(READ) { lane, live, allowed ->
    val prior = previous?.takeIf { it.range == range && !it.filtered }
    val payload = buildMap {
      put("sinceDay", range.sinceDay)
      put("untilDay", range.untilDay)
      put("timeZone", range.timeZone)
      put("resolution", "day")
      prior?.revision?.let { put("ifRevision", it) }
    }
    val rpc = Rpc<String, String>("server.getUsageSummary", { json, out -> out.append(json) }, JsonReader::readRaw)
    lane.callOn(live, rpc.raw(), JsonWriter.encodeStringMap(payload), allowed).result { UsageCodec.summary(it, prior) }
  }

  suspend fun config(): ToolResult<DemandConfig> = bound(READ) { lane, live, allowed ->
    val owner = checkNotNull(host)
    val result = owner.configReads.read(live, checkNotNull(identity), owner.configMemory.held()?.cache?.digest, scope + decode, allowed) { needed ->
      val before = owner.favoriteReceipt.value
      try {
        lane.callOn(live, PlainRpcs.getConfig.raw(), Unit, needed).result { text ->
          val config = demandConfig(text, environment, checkNotNull(identity))
          val receipt = FavoriteReceipt(checkNotNull(identity), config.facts.favorites)
          if (!needed() || !owner.favoriteReceipt.compareAndSet(before, receipt)) return@read ToolResult.Stale
          publishFavorites(owner)
          config
        }
      } catch (_: WireFault) {
        ToolResult.Malformed
      } catch (_: IllegalArgumentException) {
        ToolResult.Malformed
      }
    }
    if (result !is ToolResult.Ok) return@bound result
    val projects = facts.value[environment]?.takeIf { it.confirmedSession === identity }?.projects.orEmpty()
    val config = result.value
    if (config.facts.projects === projects) result else result.copy(value = config.copy(facts = config.facts.copy(projects = projects)))
  }

  suspend fun runtimeLimits(instanceId: String, cwd: String): ToolResult<List<RuntimeLimit>> =
    bound(READ, latest = restrictions) { lane, live, allowed ->
      val query = ModeLimitsQuery(instanceId, cwd)
      checkNotNull(host).configReads.limits(checkNotNull(identity), query) {
        lane.callOn(live, PlainRpcs.modeLimits.raw(), query, allowed).result { raw ->
          PlainRpcs.modeLimits.read(JsonReader(raw)).limits.map { RuntimeLimit(runtimeMode(it.mode), it.reason) }
        }
      }
    }

  private fun publishFavorites(owner: Host) {
    facts.update { all ->
      val current = all[environment] ?: return@update all
      val next = owner.favoriteReceipt.value?.applyTo(current) ?: return@update all
      if (current === next) all else all + (environment to next)
    }
  }

  suspend fun setFavorite(
    model: ModelFavorite,
    favorite: Boolean,
    initial: List<ModelFavorite>? = null,
    catalog: HostFacts? = null,
  ): ToolResult<List<ModelFavorite>> =
    bound("settings:write") { lane, live, allowed ->
      val owner = checkNotNull(host)
      if (catalog != null && (catalog.environment != environment || catalog.confirmedSession !== identity)) return@bound ToolResult.Stale
      val offered = catalog ?: facts.value[environment]?.takeIf { it.confirmedSession === identity }
      val provider = offered?.providers?.firstOrNull { it.instanceId == model.provider }
      fun slug(name: String) = provider?.modelFor(name)?.slug ?: name
      val canonical = slug(model.model)
      fun sameRow(item: ModelFavorite) = item.provider == model.provider && slug(item.model) == canonical
      val names = linkedSetOf(canonical)
      if (!favorite) {
        for (saved in offered?.favorites ?: initial.orEmpty()) if (sameRow(saved)) names += saved.model
      }
      val changes = names.map { FavoriteChange(model.provider, it, favorite) }
      val patch = FavoritesPatch(changes, initial?.let { InitialFavorites(it.encodeFavorites()) })
      try {
        val reply = lane.callOn(live, PlainRpcs.updateFavorites.raw(), UpdateFavorites(patch), allowed)
        if (reply !is Outcome.Ok) return@bound reply.result { emptyList() }
        val changed = updatedFavorites(reply.value) ?: return@bound ToolResult.Unsupported
        if (changed.any(::sameRow) != favorite) return@bound ToolResult.Unsupported
        if (!allowed()) return@bound ToolResult.Stale
        owner.favoriteReceipt.value = FavoriteReceipt(checkNotNull(identity), changed)
        publishFavorites(owner)
        ToolResult.Ok(changed, checkNotNull(identity))
      } finally {
        withContext(NonCancellable) { owner.configReads.invalidate() }
      }
    }

  suspend fun setModel(thread: ThreadId, selection: ModelSelection): ToolResult<Seq> =
    bound(OPERATE, { confirmedThread(thread) != null }) { lane, live, allowed ->
      require(selection.model.isNotBlank() && !selection.instanceId.isNullOrBlank())
      val pick = ModelPick(selection.model, selection.instanceId, selection.options?.encodeOptions())
      lane.commandOn(live, PlainRpcs.setThreadModel, SetThreadModel(newId(), thread, pick), false, allowed).result { Seq(it.sequence) }
    }

  suspend fun setRuntime(thread: ThreadId, mode: RuntimeMode, beforeSend: () -> Boolean = { true }): ToolResult<Seq> =
    bound(OPERATE, { confirmedThread(thread) != null }) { lane, live, allowed ->
      require(mode != RuntimeMode.Unknown)
      val command = SetThreadRuntime(newId(), thread, WireRuntime.valueOf(mode.name))
      lane.commandOn(live, PlainRpcs.setThreadRuntime, command, false) { allowed() && beforeSend() }.result { Seq(it.sequence) }
    }

  fun cachedResources(): HostResources? = host?.resources?.value?.takeIf {
    it.identity === identity && valid() && host.engine?.permissions?.allows(READ) == true
  }?.value

  suspend fun resources(refresh: Boolean = false): ToolResult<HostResources> {
    val saved = host?.resources?.value
    if (!refresh && saved != null && saved.fresh && saved.value === cachedResources()) return ToolResult.Ok(saved.value, saved.identity)
    val result = read(PlainRpcs.hostResources, Unit) { it.resources() }
    if (result is ToolResult.Ok) host?.resources?.value = SavedResources(result.session, result.value)
    if (result == ToolResult.Denied || result == ToolResult.Unsupported) host?.resources?.compareAndSet(saved, null)
    return result
  }

  suspend fun details(thread: ThreadId, refresh: Boolean = false): ToolResult<ThreadDetails> {
    val before = confirmedThread(thread)
    val cached = host?.details?.value?.get(thread)
    if (!refresh && before != null && cached != null && cached.identity === identity && valid() && host.engine?.permissions?.allows(READ) == true &&
      cached.revision == before.detailsRevision && cached.value.activeProviderThreadId == before.meta.activeProviderThreadId)
      return ToolResult.Ok(cached.value, cached.identity)
    val query = ProjectionQuery(thread, listOf(ProjectionField.ProviderThreads, ProjectionField.Plans))
    return read(PlainRpcs.threadProjection, query, matches = {
      val now = confirmedThread(thread)
      before != null && now != null && before.detailsRevision == now.detailsRevision && before.meta.activeProviderThreadId == now.meta.activeProviderThreadId
    }) { it.details(thread) }.also { result ->
      if (result == ToolResult.Denied || result == ToolResult.Unsupported) host?.details?.update {
        if (it[thread] === cached) it - thread else it
      }
      if (result is ToolResult.Ok && before != null) host?.details?.update { previous ->
        val kept = if (previous.size >= 24) previous - previous.keys.first() else previous
        kept + (thread to SavedDetails(result.session, before.detailsRevision, result.value))
      }
    }
  }

  suspend fun checkpoints(workspace: Workspace): ToolResult<ThreadCheckpoints> {
    val query = ProjectionQuery(workspace.thread, listOf(ProjectionField.Checkpoints, ProjectionField.CheckpointScopes), omitCheckpointFiles = true)
    return read(PlainRpcs.threadProjection, query, matches = { workspace(workspace.thread) == workspace }) { it.changes(workspace.thread) }
  }

  suspend fun turnDiff(workspace: Workspace, turn: Long): ToolResult<TurnDiff> {
    if (turn < 1) return ToolResult.Malformed
    val thread = workspace.thread
    val matches = { workspace(thread) == workspace }
    return if (turn == 1L) read(PlainRpcs.fullThreadDiff, FullDiffQuery(thread, turn), matches = matches) { it.turn(thread, turn) }
    else read(PlainRpcs.turnDiff, TurnDiffQuery(thread, turn - 1, turn), matches = matches) { it.turn(thread, turn) }
  }

  suspend fun preview(workspace: Workspace, kind: DiffKind, file: DiffFile? = null, baseRef: String? = null, mergeBase: String? = null): ToolResult<DiffPreview> {
    val query = DiffQuery(
      workspace.root, kind.wire, baseRef, mergeBase,
      metadataOnly = true.takeIf { file == null },
      includeFileFingerprints = true,
      file = file?.let { DiffFileQuery(it.path, kind.wire, it.previousPath, it.changeType) },
    )
    return read(PlainRpcs.diffPreview, query, "filesystem:read", { workspace(workspace.thread) == workspace }) { it.preview(workspace.root, kind) }
  }

  suspend fun searchThreads(
    query: String,
    limit: Int = 50,
    projectIds: List<ProjectId> = emptyList(),
    environmentLabel: String? = null,
    titlesOnly: Boolean? = null,
  ): ToolResult<ThreadSearch> {
    val text = query.trim()
    if (text.length !in 2..200 || limit !in 1..50) {
      searches.getAndUpdate { null }?.cancel()
      return ToolResult.Malformed
    }
    val known = facts.value[environment]
    val extended = known != null && known.confirmedSession === identity && known.abilities.shellOlderSettled
    val before = shell()?.olderSettled?.before?.takeIf { extended && it.isPresent }?.let { isoInstant(it.epochMs) }
    val request = if (extended) ThreadSearchQuery(text, limit.toLong(), projectIds, before, environmentLabel, titlesOnly) else ThreadSearchQuery(text, limit.toLong())
    return read(PlainRpcs.searchThreads, request, latest = searches) { it.search() }
  }

  private companion object {
    const val READ = "orchestration:read"
    const val OPERATE = "orchestration:operate"
  }
}
