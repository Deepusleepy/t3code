package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.*
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntime
import dev.deepu.fast.core.wire.*
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ConfigReads {
  private class Read(val session: SessionPort, val reply: Deferred<ToolResult<DemandConfig>>, var users: Int = 0)

  private val lock = Mutex()
  private var pending: Read? = null

  suspend fun invalidate() = lock.withLock {
    pending?.reply?.cancel()
    pending = null
  }

  suspend fun read(session: SessionPort, scope: CoroutineScope, fetch: suspend () -> ToolResult<DemandConfig>): ToolResult<DemandConfig> {
    val read = lock.withLock {
      val held = pending?.takeIf { it.session === session && it.reply.isActive }
        ?: Read(session, scope.async { fetch() }).also { pending = it }
      held.users++
      held
    }
    return try {
      read.reply.await()
    } finally {
      withContext(NonCancellable) {
        lock.withLock {
          if (--read.users == 0) {
            read.reply.cancel()
            if (pending === read) pending = null
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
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

  private fun confirmedThread(id: ThreadId) = host?.engine?.threadView(id)?.value
    ?.takeIf { it.confirmedSession === identity && identity != null }?.state
    ?.takeUnless { it.meta.deletedAt.isPresent || it.meta.archivedAt.isPresent }

  private fun shell() = host?.engine?.shell?.value?.takeIf { it.confirmedSession === identity && identity != null }?.state

  fun workspace(thread: ThreadId): Workspace? {
    if (!valid() || host?.engine?.mayRead(thread) != true) return null
    val state = shell() ?: return null
    val row = state.threads[thread.value] ?: return null
    val project = state.projects[row.projectId.value] ?: return null
    val meta = confirmedThread(thread)?.meta
    if (meta != null && (meta.worktreePath != row.worktreePath || meta.projectId != row.projectId || meta.deletedAt.isPresent)) return null
    if (row.deletedAt.isPresent || row.archivedAt.isPresent || project.archivedAt.isPresent) return null
    val cwd = row.worktreePath ?: project.workspaceRoot
    return if (cwd.isBlank()) null else Workspace(environment, thread, cwd)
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
    operation: suspend (HostPort, SessionPort) -> ToolResult<T>,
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
          operation(port, session)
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

  private fun <A, B> Outcome<A>.result(map: (A) -> B): ToolResult<B> = when (this) {
    is Outcome.Ok -> ToolResult.Ok(map(value), checkNotNull(identity))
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
  ) = bound(permission, matches, latest) { lane, live ->
    lane.callOn(live, rpc.raw(), payload).result { text -> map(rpc.read(JsonReader(text))) }
  }

  private fun <P> Rpc<P, *>.raw(): Rpc<P, String> = Rpc(tag, write) { reader ->
    if (reader.limit - reader.pos > 8_388_608) reader.fail("tool reply too large")
    reader.readRaw()
  }

  suspend fun config(): ToolResult<DemandConfig> = bound(READ) { lane, live ->
    checkNotNull(host).configReads.read(live, scope + decode) {
      try {
        lane.callOn(live, PlainRpcs.getConfig.raw(), Unit).result { text ->
          val config = demandConfig(text, environment, checkNotNull(identity))
          val projects = facts.value[environment]?.takeIf { it.confirmedSession === identity }?.projects.orEmpty()
          config.copy(facts = config.facts.copy(projects = projects))
        }
      } catch (_: WireFault) {
        ToolResult.Malformed
      } catch (_: IllegalArgumentException) {
        ToolResult.Malformed
      }
    }
  }

  suspend fun runtimeLimits(instanceId: String, cwd: String): ToolResult<List<RuntimeLimit>> =
    read(PlainRpcs.modeLimits, ModeLimitsQuery(instanceId, cwd), latest = restrictions) { reply ->
      reply.limits.map { RuntimeLimit(runtimeMode(it.mode), it.reason) }
    }

  suspend fun setFavorite(model: ModelFavorite, favorite: Boolean, initial: List<ModelFavorite>? = null): ToolResult<List<ModelFavorite>> =
    bound("settings:write") { lane, live ->
      val patch = FavoritesPatch(listOf(FavoriteChange(model.provider, model.model, favorite)), initial?.let { InitialFavorites(it.encodeFavorites()) })
      val reply = try {
        lane.callOn(live, PlainRpcs.updateFavorites.raw(), UpdateFavorites(patch))
      } finally {
        withContext(NonCancellable) { checkNotNull(host).configReads.invalidate() }
      }
      if (reply !is Outcome.Ok) return@bound reply.result { emptyList() }
      val changed = updatedFavorites(reply.value) ?: return@bound ToolResult.Unsupported
      if ((model in changed) != favorite) return@bound ToolResult.Unsupported
      facts.update { all ->
        val prior = all[environment]
        if (!valid() || prior == null || prior.confirmedSession !== identity) all else all + (environment to prior.copy(favorites = changed))
      }
      ToolResult.Ok(changed, checkNotNull(identity))
    }

  private fun canOperate(thread: ThreadId) = valid() && confirmedThread(thread) != null && host?.engine?.permissions?.allows(OPERATE) == true

  suspend fun setModel(thread: ThreadId, selection: ModelSelection): ToolResult<Seq> =
    bound(OPERATE, { confirmedThread(thread) != null }) { lane, live ->
      require(selection.model.isNotBlank() && !selection.instanceId.isNullOrBlank())
      val pick = ModelPick(selection.model, selection.instanceId, selection.options?.encodeOptions())
      lane.commandOn(live, PlainRpcs.setThreadModel, SetThreadModel(newId(), thread, pick), false) { canOperate(thread) }.result { Seq(it.sequence) }
    }

  suspend fun setRuntime(thread: ThreadId, mode: RuntimeMode): ToolResult<Seq> =
    bound(OPERATE, { confirmedThread(thread) != null }) { lane, live ->
      require(mode != RuntimeMode.Unknown)
      val command = SetThreadRuntime(newId(), thread, WireRuntime.valueOf(mode.name))
      lane.commandOn(live, PlainRpcs.setThreadRuntime, command, false) { canOperate(thread) }.result { Seq(it.sequence) }
    }

  suspend fun resources(): ToolResult<HostResources> = read(PlainRpcs.hostResources, Unit) { it.resources() }

  suspend fun details(thread: ThreadId): ToolResult<ThreadDetails> {
    val before = confirmedThread(thread)
    val query = ProjectionQuery(thread, listOf(ProjectionField.ProviderThreads, ProjectionField.Plans))
    return read(PlainRpcs.threadProjection, query, matches = {
      val now = confirmedThread(thread)
      before != null && now != null && before.detailsRevision == now.detailsRevision && before.meta.activeProviderThreadId == now.meta.activeProviderThreadId
    }) { it.details(thread) }
  }

  suspend fun checkpoints(workspace: Workspace): ToolResult<ThreadCheckpoints> {
    val query = ProjectionQuery(workspace.thread, listOf(ProjectionField.Checkpoints, ProjectionField.CheckpointScopes))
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
