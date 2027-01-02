package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.RefreshWindow
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.CacheStore
import dev.deepu.fast.core.persist.SnapshotKind
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class PullRequestProblem { Offline, Timeout, Denied, Unsupported, Malformed, Failed, Unconfirmed, Stale }
enum class DraftStatus { Editing, CheckDiscussion, AlreadyPosted }
enum class PullTab { Overview, Discussion, Files }
enum class PullRequestSection { Detail, Activity, Threads, Files, Checks, Viewed }

data class PullRequestView(
  val ref: PullRequestRef,
  val tab: PullTab = PullTab.Overview,
  val canWrite: Boolean = false,
  val writing: Boolean = false,
  val draft: PullWrite? = null,
  val draftStatus: DraftStatus = DraftStatus.Editing,
  val body: String = "",
  val writeError: PullRequestProblem? = null,
  val sent: Int = 0,
  val detail: PullRequestDetail? = null,
  val activity: PullRequestActivity? = null,
  val threads: List<LinkedThread> = emptyList(),
  val diff: PullRequestDiff? = null,
  val loading: Set<PullRequestSection> = emptySet(),
  val problems: Map<PullRequestSection, PullRequestProblem> = emptyMap(),
  val viewed: Set<String>? = null,
  val inlineComments: List<InlineComment> = emptyList(),
  val draftTarget: PullTarget? = null,
) {
  val outdatedInlineComments get() = inlineComments.filter { it.anchor.target != target }
  val needsRefresh get() = writeError == PullRequestProblem.Unconfirmed || writeError == PullRequestProblem.Failed ||
    writeError == PullRequestProblem.Malformed || writeError == PullRequestProblem.Stale
  val target: PullTarget? get() {
    val pr = detail ?: return null
    if (pr.entry.ref.key.canonical != ref.key.canonical || pr.entry.ref.projectId != ref.projectId || pr.entry.ref.environment != ref.environment) return null
    if (pr.accountId == null && !pr.routingUnsupported) return null
    return PullTarget(ref, pr.accountId, pr.entry.viewer, pr.headSha ?: return null,
      pr.entry.headBranch, pr.entry.baseBranch, pr.headRepository)
  }
  internal val enabled get() = canWrite && target != null && (draftTarget == null || draftTarget == target) &&
    draftStatus != DraftStatus.CheckDiscussion && PullRequestSection.Detail !in loading && PullRequestSection.Detail !in problems
  val controls get() = if (enabled) detail?.controls ?: PullControls() else PullControls()
  val access: ReviewAccess get() {
    if (!enabled) return ReviewAccess()
    val access = detail?.access ?: return ReviewAccess()
    return if (PullRequestSection.Activity in loading || PullRequestSection.Activity in problems)
      access.copy(reply = false, resolve = false) else access
  }
  val canAnnotate get() = access.inline && diff?.headSha != null && diff.headSha == detail?.headSha &&
    PullRequestSection.Files !in loading && PullRequestSection.Files !in problems
  val linkedThreads get() = PullRequestAggregator.linkedThreads(threads)
}

data class PullRequestsState(
  val sources: List<PullRequestSource> = emptyList(),
  val loading: Set<EnvironmentId> = emptySet(),
  val problems: Map<EnvironmentId, PullRequestProblem> = emptyMap(),
  val selected: PullRequestView? = null,
  val search: PullSearch = PullSearch(),
) {
  fun rows(filter: PullRequestFilter = PullRequestFilter(), links: List<ThreadPullRequestLink> = emptyList()) =
    PullRequestAggregator.rows(sources, filter, links, search.filters)
}

internal data class PullsHost(val owner: Owner, val online: Boolean, val canWrite: Boolean = false, val canRead: Boolean = true)

internal interface PullsClient {
  val hosts: Flow<List<PullsHost>>
  val listTimeoutMs: Long? get() = null
  fun cache(owner: Owner): CacheStore? = null
  fun current(owner: Owner): Boolean
  fun projects(owner: Owner): Map<ProjectId, String>
  suspend fun request(owner: Owner, tag: String, payload: String): String
}

private val writeMethods = setOf(
  "pullRequests.comment", "pullRequests.replyToThread", "pullRequests.submitReview", "pullRequests.setThreadResolution",
  "pullRequests.runAction", "pullRequests.setFilesViewed", "pullRequests.setLabels", "pullRequests.requestReviewers",
)

private class PullFailure(val problem: PullRequestProblem, val fresh: PullRequestDetail? = null) : Exception()

internal fun Outcome.Refused.pullFailure(): Exception = PullFailure(pullProblem())

private fun Outcome.Refused.partialList(): String? {
  if (tag != "PullRequestOperationError" && tag != "PullRequestUnavailableError") return null
  return decodePulls(error ?: return null) {
    var result: String? = null
    fields { if (it == "listResult") result = readRaw() else skipValue() }
    result
  }
}

private fun Outcome.Refused.pullProblem(): PullRequestProblem {
  if (tag == "Unsupported") return PullRequestProblem.Unsupported
  if (message?.contains("head is now", ignoreCase = true) == true) return PullRequestProblem.Stale
  val raw = error ?: return PullRequestProblem.Failed
  return try {
    decodePulls(raw) {
      var problem = PullRequestProblem.Failed
      fields {
        when (it) {
          "detail" -> if (readStringOrNull()?.contains("head is now", ignoreCase = true) == true)
            problem = PullRequestProblem.Stale
          "reason" -> if (readStringOrNull() == "provider-unsupported" && tag == "PullRequestUnavailableError")
            problem = PullRequestProblem.Unsupported
          else -> skipValue()
        }
      }
      problem
    }
  } catch (_: WireFault) {
    PullRequestProblem.Failed
  }
}

internal suspend fun HostPort.pullSession(write: Boolean) =
  (if (write) sessions.value else session()) ?: throw PullFailure(PullRequestProblem.Offline)

internal class LivePulls(val registry: Registry) : PullsClient {
  private fun engine(owner: Owner) = registry.engines.firstOrNull { it.owner == owner && it.grantLease.isCurrent }

  override val listTimeoutMs = 30_000L

  override val hosts = registry.environments.map { environments ->
    val engines = registry.engines.associateBy { it.owner.env }
    environments.mapNotNull { env ->
      val engine = engines[env.id] ?: return@mapNotNull null
      if (env.link == LinkStatus.NeedsPairing || !engine.grantLease.isCurrent) null
      else PullsHost(engine.owner, env.link == LinkStatus.Online, engine.permissions.allows("source-control:write"),
        engine.permissions.allows("orchestration:read"))
    }
  }.distinctUntilChanged()

  override fun cache(owner: Owner) = engine(owner)?.cache

  override fun current(owner: Owner) = engine(owner)?.permissions?.allows("orchestration:read") == true

  override fun projects(owner: Owner): Map<ProjectId, String> = buildMap {
    engine(owner)?.shell?.value?.state?.projects?.forEach { project ->
      val identity = project.repositoryIdentity
      if (identity != null && !project.archivedAt.isPresent) {
        try {
          decodePulls(identity.text) {
            fields { if (it == "canonicalKey") readStringOrNull()?.let { key -> put(project.id, key) } else skipValue() }
          }
        } catch (_: WireFault) {
          remove(project.id)
        }
      }
    }
  }

  override suspend fun request(owner: Owner, tag: String, payload: String): String {
    val port = registry.port(owner.env) ?: throw PullFailure(PullRequestProblem.Offline)
    val write = tag in writeMethods
    val session = port.pullSession(write)
    val context = currentCoroutineContext()
    val rpc = Rpc<String, String>(tag, { json, out -> out.append(json) }) { reader ->
      if (reader.limit - reader.pos > MAX_REPLY) reader.fail("pull request response too large")
      reader.readRaw()
    }
    fun valid() = context.isActive && current(owner) && port.sessions.value === session && !session.ended.isCompleted &&
      (!write || engine(owner)?.permissions?.allows("source-control:write") == true)
    return when (val result = port.callOn(session, rpc, payload, ::valid)) {
      is Outcome.Ok -> if (valid()) result.value else throw PullFailure(if (write) PullRequestProblem.Unconfirmed else PullRequestProblem.Offline)
      Outcome.NotPermitted -> throw PullFailure(if (valid()) PullRequestProblem.Denied else PullRequestProblem.Offline)
      Outcome.Offline -> throw PullFailure(PullRequestProblem.Offline)
      Outcome.Unconfirmed -> throw PullFailure(when {
        write -> PullRequestProblem.Unconfirmed
        tag == "pullRequests.list" && valid() -> PullRequestProblem.Timeout
        else -> PullRequestProblem.Offline
      })
      is Outcome.Unreadable -> throw PullFailure(if (write) PullRequestProblem.Unconfirmed else PullRequestProblem.Malformed)
      is Outcome.Refused -> {
        if (tag == "pullRequests.list" && valid()) result.partialList()?.let { return it }
        throw result.pullFailure()
      }
    }
  }
}

private fun Exception.problem() = when (this) {
  is CancellationException -> throw this
  is PullFailure -> problem
  is WireFault -> PullRequestProblem.Malformed
  else -> PullRequestProblem.Failed
}

class PullRequestsStore internal constructor(
  private val scope: CoroutineScope,
  private val client: PullsClient,
  private val diff: PullRequestDiffTransport?,
  private val decode: CoroutineDispatcher,
) {
  private val registry = (client as? LivePulls)?.registry
  private val initialSnapshots = registry?.snapshots().orEmpty()
  private val model = MutableStateFlow(PullRequestsState(sources = initialSnapshots.mapNotNull { it.pulls.value }))
  private val freshness = RefreshWindow<EnvironmentId>().apply {
    for (snap in initialSnapshots) {
      val at = snap.pullsAt
      if (at != null && snap.pulls.value?.stale == false) loadedAt(snap.owner.env, at)
    }
  }
  private val details = RefreshWindow<PullRequestRef>()
  val state = model.asStateFlow()
  private var hosts = emptyMap<EnvironmentId, PullsHost>()
  private data class Listing(val job: Job, val firstPage: Boolean)
  private val lists = mutableMapOf<EnvironmentId, Listing>()
  private val statistics = mutableMapOf<EnvironmentId, Job>()
  private val hydrations = mutableMapOf<EnvironmentId, Job>()
  private val sections = mutableMapOf<PullRequestSection, Job>()
  private var writing: Job? = null
  private var submission: PullSubmission? = null
  private var opened = false
  private var closed = false
  private val observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
    client.hosts.collect { next ->
      val previous = hosts
      hosts = next.filter { it.canRead }.associateBy { it.owner.env }
      val denied = next.filter { !it.canRead && it.online }.associate { it.owner.env to PullRequestProblem.Denied }
      for ((env, host) in previous) {
        val now = hosts[env]
        if (now?.owner != host.owner) purge(env)
        else if (host.online && !now.online) {
          freshness.invalidate(env)
          cancelList(env)
          val view = state.value.selected
          if (view?.ref?.environment == env) {
            stopReads()
            writing?.cancel()
            model.value = state.value.copy(selected = view.copy(
              canWrite = false, writing = false, loading = emptySet(),
              problems = view.problems + (PullRequestSection.Detail to PullRequestProblem.Offline),
              writeError = if (view.writing) PullRequestProblem.Unconfirmed else view.writeError,
            ))
          }
          source(env) { it.copy(online = false, stale = true) }
        }
      }
      model.value = state.value.copy(problems = state.value.problems.filterKeys { it in previous && it in hosts } + denied)
      for ((env, host) in hosts) {
        if (previous[env]?.owner != host.owner) hydrate(host.owner)
        if (host.online && previous[env]?.online != true) source(env) { it.copy(online = true) }
        val selected = state.value.selected?.takeIf { it.ref.environment == env }
        if (selected != null && host.online && selected.canWrite != host.canWrite) {
          model.value = state.value.copy(selected = selected.copy(canWrite = host.canWrite))
        }
        if (opened && host.online && (previous[env]?.online != true || previous[env]?.owner != host.owner)) {
          if (!freshness.fresh(env)) load(host)
          else if (env !in statistics) state.value.sources.find { it.environment == env }?.let { loadStatistics(host.owner, it.page.entries) }
          if (selected != null) loadDetail(selected.ref)
        }
      }
    }
  }

  private fun hydrate(owner: Owner) {
    val cache = client.cache(owner) ?: return
    val env = owner.env
    hydrations[env] = scope.launch {
      val source = withContext(decode) {
        val data = cache.snapshot(owner, SnapshotKind.OpenPulls) ?: return@withContext null
        try {
          val page = PullRequestCodec.list(env, data.shared().decodeToString()).copy(limit = PAGE_SIZE)
          PullRequestSource(env, page, false, client.projects(owner), stale = true)
        } catch (_: WireFault) {
          null
        }
      } ?: return@launch
      val host = hosts[env] ?: return@launch
      if (host.owner != owner || !client.current(owner) || state.value.search != PullSearch() ||
        state.value.sources.any { it.environment == env }) return@launch
      model.value = state.value.copy(sources = state.value.sources + source.copy(online = host.online))
    }
  }

  fun selectionOwner() = state.value.selected?.let { hosts[it.ref.environment]?.owner }

  fun restore(search: PullSearch, owner: Owner?, view: PullRequestView?) {
    if (opened || closed || state.value.selected != null) return
    model.value = state.value.copy(search = search)
    if (owner == null || view == null || view.ref.environment != owner.env) return
    scope.launch(observer, start = CoroutineStart.UNDISPATCHED) {
      val host = hosts[owner.env] ?: withTimeoutOrNull(15_000) {
        client.hosts.mapNotNull { list -> list.find { it.owner.env == owner.env } }.first()
      } ?: return@launch
      if (closed || host.owner != owner || !host.canRead || state.value.selected != null) return@launch
      val selected = PullRequestView(view.ref, view.tab, canWrite = host.canWrite, draft = view.draft, body = view.body,
        draftStatus = view.draftStatus, inlineComments = view.inlineComments, draftTarget = view.draftTarget)
      model.value = state.value.copy(selected = selected)
      if (opened && host.online) loadDetail(selected.ref)
    }
  }

  fun open() {
    if (opened || closed) return
    opened = true
    for (host in hosts.values) if (host.online && host.owner.env !in lists) {
      if (!freshness.fresh(host.owner.env)) load(host)
      else if (host.owner.env !in statistics) state.value.sources.find { it.environment == host.owner.env }?.let { loadStatistics(host.owner, it.page.entries) }
    }
    state.value.selected?.takeUnless { it.writing }?.let {
      if (!details.fresh(it.ref) || it.needsRefresh || it.problems.isNotEmpty()) loadDetail(it.ref)
    }
  }

  fun search(next: PullSearch) {
    if (!opened || next.filters.label.length > 200) return
    val current = state.value.search
    val reload = current.status.wire != next.status.wire ||
      current.filters != next.filters && current.filters.parameters() != next.filters.parameters()
    model.value = state.value.copy(search = next)
    if (reload) {
      freshness.clear()
      model.value = state.value.copy(sources = state.value.sources.map { it.copy(stale = true) }, problems = state.value.problems.filterKeys { it !in hosts })
      for (host in hosts.values) if (host.online) load(host)
    }
  }

  fun tab(tab: PullTab) {
    val view = state.value.selected ?: return
    model.value = state.value.copy(selected = view.copy(tab = tab))
  }

  fun refresh() {
    if (!opened) return
    for (host in hosts.values) if (host.online) load(host, refresh = true)
  }

  fun retry(environment: EnvironmentId): Boolean {
    val host = hosts[environment] ?: return false
    if (!opened || !host.online || !client.current(host.owner)) return false
    if (environment !in lists) load(host, refresh = true)
    return true
  }

  fun more(environment: EnvironmentId) {
    val host = hosts[environment] ?: return
    if (!opened || !host.online || environment in state.value.loading) return
    val source = state.value.sources.find { it.environment == environment } ?: return
    if (!source.stale && source.page.hasMore) load(host, previous = source.page)
  }

  fun exit() = pause()

  fun pause() {
    opened = false
    lists.filterValues { !it.firstPage || client.listTimeoutMs == null }.keys.forEach(::cancelList)
    stopReads()
    val view = state.value.selected
    if (view?.loading?.isNotEmpty() == true) details.invalidate(view.ref)
    model.value = state.value.copy(selected = view?.copy(loading = emptySet()))
  }

  fun close() {
    closed = true
    observer.cancel()
    hydrations.values.forEach { it.cancel() }
    hydrations.clear()
    statistics.values.forEach { it.cancel() }
    statistics.clear()
    dismiss()
    opened = false
    lists.keys.toList().forEach(::cancelList)
    hosts = emptyMap()
    freshness.clear()
    model.value = PullRequestsState()
  }

  private fun source(env: EnvironmentId, update: (PullRequestSource) -> PullRequestSource) {
    model.value = state.value.copy(sources = state.value.sources.map { if (it.environment == env) update(it) else it })
  }

  private fun cancelList(env: EnvironmentId) {
    statistics.remove(env)?.cancel()
    lists.remove(env)?.job?.cancel()
    model.value = state.value.copy(loading = state.value.loading - env)
  }

  private fun purge(env: EnvironmentId) {
    hydrations.remove(env)?.cancel()
    freshness.invalidate(env)
    cancelList(env)
    if (state.value.selected?.ref?.environment == env) dismiss()
    model.value = state.value.copy(sources = state.value.sources.filterNot { it.environment == env }, problems = state.value.problems - env)
  }

  private fun accessLost(owner: Owner, problem: PullRequestProblem): Boolean {
    val current = client.current(owner)
    if (current && problem != PullRequestProblem.Denied) return false
    registry?.snapshots(owner)?.pulls?.value = null
    client.cache(owner)?.save(owner, SnapshotKind.OpenPulls, null)
    purge(owner.env)
    if (current) model.value = state.value.copy(problems = state.value.problems + (owner.env to problem))
    return true
  }

  private suspend fun invalidate(owner: Owner, payload: String): Boolean = try {
    client.request(owner, "pullRequests.invalidate", payload)
    true
  } catch (failure: PullFailure) {
    if (failure.problem != PullRequestProblem.Unsupported) throw failure
    false
  }

  private fun load(host: PullsHost, refresh: Boolean = false, previous: PullRequestList? = null) {
    val env = host.owner.env
    freshness.invalidate(env)
    statistics.remove(env)?.cancel()
    lists.remove(env)?.job?.cancel()
    val search = state.value.search
    val filters = search.filters.parameters()
    model.value = state.value.copy(loading = state.value.loading + env)
    val job = scope.launch(start = CoroutineStart.LAZY) {
      try {
        val fresh = withContext(decode) {
          val limit = when {
            previous == null || previous.nextCursors.isNotEmpty() -> PAGE_SIZE
            else -> minOf(MAX_ROWS, previous.limit + PAGE_SIZE)
          }
          val cursors = previous?.takeIf { it.nextCursors.isNotEmpty() }?.let { ",\"cursors\":" + JsonWriter.encodeStringMap(it.nextCursors) }.orEmpty()
          val payload = "{\"state\":\"${search.status.wire}\",\"limit\":$limit$filters$cursors}"
          suspend fun fetch(): String {
            if (refresh) invalidate(host.owner, "{}")
            return client.request(host.owner, "pullRequests.list", payload)
          }
          val timeout = client.listTimeoutMs
          val result = if (timeout == null) fetch() else withTimeoutOrNull(timeout) { fetch() }
            ?: throw PullFailure(PullRequestProblem.Timeout)
          val page = PullRequestCodec.list(env, result).copy(limit = limit)
          if (client.current(host.owner) && isActive) {
            val cache = client.cache(host.owner)
            if (page.errors.any { !it.mayRetain }) cache?.save(host.owner, SnapshotKind.OpenPulls, null)
            else if (previous == null && search.status.wire == "open" && filters.isEmpty() && page.errors.isEmpty()) {
              cache?.save(host.owner, SnapshotKind.OpenPulls, Blob.adopt(result.encodeToByteArray()))
            }
          }
          PullRequestSource(env, page, true, client.projects(host.owner))
        }
        ensureActive()
        if (lists[env]?.job !== coroutineContext.job) return@launch
        if (!client.current(host.owner)) return@launch purge(env)
        val selected = state.value.selected?.ref
        if (selected?.environment == env && fresh.page.errors.any { it.projectId == selected.projectId && !it.mayRetain }) dismiss()
        val old = state.value.sources.find { it.environment == env }
        val page = when {
          previous != null -> previous.append(fresh.page)
          old != null && fresh.page.errors.isNotEmpty() -> fresh.page.retainFailed(old.page)
          else -> fresh.page
        }
        if (page.errors.isEmpty()) freshness.loaded(env)
        val others = state.value.sources.filterNot { it.environment == env }
        val known = old?.page?.entries.orEmpty().filter { it.statsLoaded }.associateBy { it.ref }
        val entries = page.entries.map { entry ->
          val prior = known[entry.ref]
          if (!entry.statsLoaded && prior != null && prior.updatedAt == entry.updatedAt && entry.updatedAt.isPresent)
            entry.copy(additions = prior.additions, deletions = prior.deletions, statsLoaded = true)
          else entry
        }
        model.value = state.value.copy(
          sources = (others + fresh.copy(page = page.copy(entries = entries))).sortedBy { it.environment.value },
          problems = state.value.problems - env,
        )
        if (search.status.wire == "open" && filters.isEmpty()) {
          registry?.snapshots(host.owner)?.let { snap ->
            snap.pulls.value = state.value.sources.find { it.environment == env }
            if (page.errors.isEmpty()) snap.pullsAt = kotlin.time.TimeSource.Monotonic.markNow()
          }
        }
        loadStatistics(host.owner, entries)
      } catch (failure: Exception) {
        if (lists[env]?.job !== coroutineContext.job) return@launch
        val problem = if (failure is CancellationException) PullRequestProblem.Failed else failure.problem()
        if (accessLost(host.owner, problem)) return@launch
        source(env) { it.copy(stale = true) }
        model.value = state.value.copy(problems = state.value.problems + (env to problem))
      } finally {
        if (lists[env]?.job === coroutineContext.job) {
          lists.remove(env)
          model.value = state.value.copy(loading = state.value.loading - env)
        }
      }
    }
    lists[env] = Listing(job, previous == null)
    job.start()
  }

  private fun loadStatistics(owner: Owner, entries: List<PullRequestEntry>) {
    val unresolved = entries.filterNot { it.statsLoaded }.associate { it.ref to it.updatedAt }
    if (unresolved.isEmpty()) return
    statistics[owner.env] = scope.launch {
      for (refs in unresolved.keys.chunked(100)) {
        val stats = try {
          withContext(decode) {
            val payload = refs.joinToString(",", """{"refs":[""", "]}") { it.payload() }
            PullRequestCodec.stats(client.request(owner, "pullRequests.listStats", payload), refs)
          }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          continue
        }
        ensureActive()
        if (!client.current(owner) || hosts[owner.env]?.owner != owner) return@launch
        val saved = registry?.snapshots(owner)?.pulls
        val before = state.value.sources.find { it.environment == owner.env }
        source(owner.env) { source ->
          source.copy(page = source.page.copy(entries = source.page.entries.map { entry ->
            val stat = stats[entry.ref]
            if (stat == null || entry.statsLoaded || unresolved[entry.ref] != entry.updatedAt) entry
            else entry.copy(additions = stat.additions, deletions = stat.deletions, statsLoaded = true)
          }))
        }
        if (before != null) saved?.compareAndSet(before, state.value.sources.find { it.environment == owner.env })
      }
    }
  }

  private fun stopReads() {
    sections.values.forEach { it.cancel() }
    sections.clear()
  }

  fun dismiss() {
    details.clear()
    stopReads()
    writing?.cancel()
    writing = null
    submission = null
    model.value = state.value.copy(selected = null)
  }

  fun select(ref: PullRequestRef) {
    if (!opened || state.value.problems[ref.environment] == PullRequestProblem.Denied) return
    val current = state.value.selected?.ref
    if (current != null && current.environment == ref.environment && current.projectId == ref.projectId &&
      current.key.canonical == ref.key.canonical) return
    dismiss()
    model.value = state.value.copy(selected = PullRequestView(ref, canWrite = hosts[ref.environment]?.canWrite == true))
    loadDetail(ref)
  }

  private fun PullRequestView.withDetail(next: PullRequestDetail): PullRequestView {
    val updated = copy(detail = next)
    if (detail == null && updated.target == null || detail?.headSha == next.headSha &&
      (target == updated.target || updated.target == null || target == null && (draftTarget ?: inlineComments.firstOrNull()?.anchor?.target) == updated.target)) return updated
    val reset = setOf(PullRequestSection.Files, PullRequestSection.Viewed)
    reset.forEach { sections.remove(it)?.cancel() }
    return updated.copy(diff = null, viewed = null, loading = loading - reset, problems = problems - reset)
  }

  private fun PullRequestView.withActivity(next: PullRequestActivity, refreshed: Boolean = false): PullRequestView {
    val updated = copy(activity = next, writeError = if (refreshed) null else writeError)
    val pending = submission ?: return updated
    if (writing) return updated
    val unchanged = draft == pending.action && body.trim() == pending.body.trim()
    if (pending.posted(next, detail?.entry?.viewer)) {
      submission = null
      return updated.copy(
        draft = if (unchanged) null else draft, draftTarget = if (unchanged) null else draftTarget, body = if (unchanged) "" else body,
        draftStatus = DraftStatus.AlreadyPosted, writeError = null, sent = sent + 1,
      )
    }
    return if (refreshed && (unchanged || draft != null && writeError == PullRequestProblem.Unconfirmed))
      updated.copy(tab = PullTab.Discussion, draftStatus = DraftStatus.CheckDiscussion)
      else updated
  }

  private suspend fun detail(owner: Owner, ref: PullRequestRef, writable: Boolean, refresh: Boolean = false): PullRequestDetail = coroutineScope {
    val payload = ref.payload()
    if (refresh) invalidate(owner, "{\"reference\":$payload}")
    val detail = async { PullRequestCodec.detail(ref, client.request(owner, "pullRequests.detail", payload)) }
    var unsupported = false
    val account = if (!writable) null else try {
      PullRequestCodec.account(ref, client.request(owner, "pullRequests.routing", ref.payload()))
    } catch (failure: Exception) {
      unsupported = failure.problem() == PullRequestProblem.Unsupported && state.value.selected?.detail?.accountId == null
      null
    }
    val pr = detail.await()
    if (account == null) {
      val provider = pr.entry.provider
      return@coroutineScope if (unsupported && !provider.isNullOrBlank() && !provider.equals("github", ignoreCase = true))
        pr.copy(routingUnsupported = true) else pr
    }
    if (pr.entry.viewer != null && !account.viewer.equals(pr.entry.viewer, true)) return@coroutineScope pr
    pr.copy(entry = pr.entry.copy(viewer = account.viewer), accountId = account.id)
  }

  private fun loadDetail(ref: PullRequestRef, refresh: Boolean = false) {
    val writable = hosts[ref.environment]?.canWrite == true
    read(PullRequestSection.Detail, { owner -> detail(owner, ref, writable, refresh) }) { withDetail(it) }
    read(PullRequestSection.Activity, { owner -> PullRequestCodec.activity(client.request(owner, "pullRequests.activity", ref.payload())) }) { withActivity(it) }
    read(PullRequestSection.Threads, { owner -> PullRequestCodec.linkedThreads(ref.environment, client.request(owner, "pullRequests.linkedThreads", ref.payload())) }) { copy(threads = it) }
  }

  fun refreshDetail() {
    val view = state.value.selected ?: return
    if (!opened || view.writing) return
    if (!view.needsRefresh && view.draft == null && view.inlineComments.isEmpty()) {
      model.value = state.value.copy(selected = view.copy(writeError = null))
      return loadDetail(view.ref, refresh = true)
    }
    val ref = view.ref
    sections.remove(PullRequestSection.Activity)?.cancel()
    model.value = state.value.copy(selected = view.copy(loading = view.loading - PullRequestSection.Activity))
    read(PullRequestSection.Detail, { owner ->
      val detail = detail(owner, ref, view.canWrite, refresh = true)
      val payload = ref.payload(accountId = detail.accountId)
      val activity = PullRequestCodec.activity(client.request(owner, "pullRequests.activity", payload))
      detail to activity
    }) { (detail, activity) ->
      copy(problems = problems - PullRequestSection.Activity).withDetail(detail).withActivity(activity, refreshed = true)
    }
  }

  fun resumeDraft() {
    val view = state.value.selected ?: return
    if (view.draftStatus != DraftStatus.CheckDiscussion) return
    model.value = state.value.copy(selected = view.copy(draftStatus = DraftStatus.Editing))
  }

  fun compose(action: PullWrite?) {
    val view = state.value.selected ?: return
    if (view.writing || view.draftStatus == DraftStatus.CheckDiscussion || action != null && !action.allowed(view)) return
    if (action == null && view.draft != null && view.writeError == PullRequestProblem.Unconfirmed) {
      model.value = state.value.copy(selected = view.copy(tab = PullTab.Discussion, draftStatus = DraftStatus.CheckDiscussion))
      return
    }
    if (action == null) submission = null
    val body = if (view.draft is PullWrite.Review && action is PullWrite.Review) view.body else ""
    model.value = state.value.copy(selected = view.copy(
      draft = action, draftTarget = if (action == null) null else view.target, body = body, draftStatus = DraftStatus.Editing, writeError = view.writeError.takeIf { view.needsRefresh },
    ))
  }

  fun edit(body: String) {
    val view = state.value.selected ?: return
    if (!view.writing && view.draft != null && view.draftStatus != DraftStatus.CheckDiscussion && body.length <= 65536) {
      model.value = state.value.copy(selected = view.copy(body = body, writeError = view.writeError.takeIf { view.needsRefresh }))
    }
  }

  fun inline(anchor: InlineAnchor, body: String?) {
    val view = state.value.selected ?: return
    if (!opened || view.writing || view.draft != null) return
    if (body == null && view.target != anchor.target) {
      model.value = state.value.copy(selected = view.copy(inlineComments = view.inlineComments.filterNot { it.anchor == anchor }))
      return
    }
    if (!view.canAnnotate || view.target != anchor.target) return
    if (body != null && (body.isBlank() || body.length > 65536)) return
    val patch = view.diff?.files?.find { it.info.path == anchor.path }?.patch ?: return
    if (patch.previous != anchor.oldPath || patch.hunks.none { h -> h.lines.any { it.old == anchor.oldLine && it.new == anchor.newLine } }) return
    val remaining = view.inlineComments.filterNot {
      it.anchor == anchor || it.anchor.target != anchor.target && it.anchor.path == anchor.path &&
        it.anchor.side == anchor.side && it.anchor.line == anchor.line
    }
    if (body != null && remaining.size >= MAX_INLINE_COMMENTS) return
    val comments = if (body == null) remaining else remaining + InlineComment(anchor, body)
    model.value = state.value.copy(selected = view.copy(inlineComments = comments))
  }

  suspend fun candidates(target: PullTarget, reviewers: Boolean): PullCandidates {
    val host = checkNotNull(hosts[target.ref.environment])
    val view = checkNotNull(state.value.selected)
    check(opened && host.online && view.target == target && if (reviewers) view.controls.reviewers else view.controls.labels)
    val result = withContext(decode) {
      val method = if (reviewers) "pullRequests.reviewerCandidates" else "pullRequests.labelCandidates"
      PullRequestCodec.candidates(client.request(host.owner, method, target.ref.payload(accountId = target.accountId)), reviewers)
    }
    check(opened && client.current(host.owner) && state.value.selected?.target == target)
    return result
  }

  fun loadViewed() {
    val view = state.value.selected ?: return
    val target = view.target ?: return
    if (!opened || !view.controls.viewed || view.writing) return
    read(PullRequestSection.Viewed, { owner ->
      PullRequestCodec.viewed(client.request(owner, "pullRequests.filesViewed", view.ref.payload(accountId = target.accountId)))
    }) { copy(viewed = it) }
  }

  fun write(ref: PullRequestRef, action: PullWrite, body: String = "") {
    val view = state.value.selected ?: return
    val host = hosts[ref.environment] ?: return
    val target = view.target ?: return
    if (!opened || view.ref != ref || view.writing || !host.online || !host.canWrite || !client.current(host.owner)) return
    if (action is PullWrite.Review && view.outdatedInlineComments.isNotEmpty()) return
    if (view.needsRefresh || !action.validBody(body) || !action.allowed(view)) return
    if (view.draft != null && view.draft != action) return
    if (view.draftStatus == DraftStatus.AlreadyPosted && view.draft == null && action.message) return
    submission = if (action.message) PullSubmission(action, body, target.viewer, view.activity) else null
    val loading = if (action is PullWrite.Viewed) {
      sections.remove(PullRequestSection.Viewed)?.cancel()
      view.loading - PullRequestSection.Viewed
    } else view.loading
    model.value = state.value.copy(selected = view.copy(writing = true, loading = loading, writeError = null, draftStatus = DraftStatus.Editing))
    writing = scope.launch {
      try {
        withContext(decode) {
          val fresh = detail(host.owner, ref, true, refresh = true)
          val checked = view.copy(detail = fresh)
          if (checked.target != target || fresh.entry.state != view.detail?.entry?.state)
            throw PullFailure(PullRequestProblem.Stale, fresh)
          if (!action.allowed(checked)) throw PullFailure(PullRequestProblem.Denied, fresh)
          ensureActive()
          val current = state.value.selected
          if (current?.target != target || !current.writing || !client.current(host.owner) || !action.allowed(current))
            throw PullFailure(PullRequestProblem.Stale)
          client.request(host.owner, action.method, action.payload(ref, body, target.accountId))
        }
        ensureActive()
        if (!client.current(host.owner)) return@launch purge(ref.environment)
        val current = state.value.selected ?: return@launch
        submission = null
        if (action is PullWrite.Viewed) {
          val paths = current.viewed.orEmpty()
          model.value = state.value.copy(selected = current.copy(writing = false,
            viewed = if (action.viewed) paths + action.path else paths - action.path))
          return@launch
        }
        model.value = state.value.copy(selected = current.copy(
          writing = false, draft = null, draftTarget = null, body = "", sent = current.sent + 1,
          inlineComments = if (action is PullWrite.Review) emptyList() else current.inlineComments,
        ))
        freshness.invalidate(ref.environment)
        cancelList(ref.environment)
        details.invalidate(ref)
        if (opened) {
          loadDetail(ref)
          load(host)
        }
      } catch (failure: Exception) {
        val problem = failure.problem()
        ensureActive()
        if (!client.current(host.owner)) return@launch purge(ref.environment)
        val current = state.value.selected ?: return@launch
        val fresh = (failure as? PullFailure)?.fresh
        if (problem == PullRequestProblem.Stale || fresh != null) submission = null
        val updated = if (fresh == null) current else current.withDetail(fresh)
        model.value = state.value.copy(selected = updated.copy(writing = false, writeError = problem))
      }
    }
  }

  fun refreshChecks() {
    val ref = state.value.selected?.ref ?: return
    if (state.value.selected?.detail == null) return
    read(PullRequestSection.Checks, { owner -> PullRequestCodec.checks(client.request(owner, "pullRequests.checks", ref.payload())) }) { checks ->
      if (checks == null) this else copy(detail = detail?.withChecks(checks))
    }
  }

  suspend fun comments(ref: PullRequestRef, thread: String, cursor: String): Pair<List<PullRequestComment>, String?> {
    val owner = checkNotNull(hosts[ref.environment]).owner
    check(opened && state.value.selected?.ref == ref)
    val result = withContext(decode) {
      val payload = buildString {
        append(ref.payload(cursor).dropLast(1))
        append(",\"threadId\":")
        JsonWriter.quote(this, thread)
        append('}')
      }
      PullRequestCodec.replies(client.request(owner, "pullRequests.threadComments", payload))
    }
    check(opened && client.current(owner) && state.value.selected?.ref == ref)
    return result
  }

  fun files(cursor: String? = null, path: String? = null) {
    val view = state.value.selected ?: return
    val ref = view.ref
    val head = view.detail?.headSha
    val request = PullRequestDiffRequest(ref, cursor, path, view.detail?.accountId)
    read(PullRequestSection.Files, { owner ->
      val transport = diff ?: throw PullFailure(PullRequestProblem.Unsupported)
      val payload = ref.payload(accountId = request.accountId)
      val verify = view.target != null && view.detail?.access?.inline == true &&
        invalidate(owner, """{"reference":$payload}""")
      val page = PullRequestCodec.diff(transport.fetch(request))
      val revision = if (verify && page.headSha == null) {
        PullRequestCodec.detail(ref, client.request(owner, "pullRequests.detail", payload)).headSha
      } else page.headSha
      if ((verify || revision != null) && revision != head) throw PullFailure(PullRequestProblem.Stale)
      page.copy(headSha = revision)
    }) { page ->
      val readable = page.withheldFilesReadable || ((cursor != null || path != null) && diff?.withheldFilesReadable == true)
      copy(diff = page.copy(withheldFilesReadable = readable))
    }
  }

  private fun <T> read(section: PullRequestSection, fetch: suspend (Owner) -> T, apply: PullRequestView.(T) -> PullRequestView) {
    val selected = state.value.selected ?: return
    val host = hosts[selected.ref.environment]
    if (host?.online != true) {
      model.value = state.value.copy(selected = selected.copy(problems = selected.problems + (section to PullRequestProblem.Offline)))
      return
    }
    if (section == PullRequestSection.Detail) details.invalidate(selected.ref)
    sections.remove(section)?.cancel()
    model.value = state.value.copy(selected = selected.copy(loading = selected.loading + section, problems = selected.problems - section))
    sections[section] = scope.launch {
      try {
        val answer = withContext(decode) { fetch(host.owner) }
        ensureActive()
        if (!client.current(host.owner)) return@launch purge(host.owner.env)
        if (section == PullRequestSection.Detail) details.loaded(selected.ref)
        model.value = state.value.copy(selected = state.value.selected?.apply(answer))
      } catch (failure: Exception) {
        val problem = failure.problem()
        ensureActive()
        if (!client.current(host.owner)) return@launch purge(host.owner.env)
        val current = state.value.selected ?: return@launch
        model.value = state.value.copy(selected = current.copy(problems = current.problems + (section to problem)))
      } finally {
        if (isActive) {
          val current = state.value.selected
          model.value = state.value.copy(selected = current?.copy(loading = current.loading - section))
        }
      }
    }
  }
}

private fun PullRequestList.retainFailed(old: PullRequestList): PullRequestList {
  val failed = errors.filter { it.mayRetain }.mapTo(mutableSetOf()) { it.projectId }
  val held = old.entries.filter { it.ref.projectId in failed }.map {
    if (it.viewer != null) it else it.copy(viewer = old.viewers[it.key.host])
  }
  val combined = (entries + held).newestEntries()
  return copy(entries = combined.take(MAX_ROWS), truncated = truncated || combined.size > MAX_ROWS)
}

private fun PullRequestList.append(page: PullRequestList): PullRequestList {
  val denied = page.errors.filterNot { it.mayRetain }.mapTo(mutableSetOf()) { it.projectId }
  val combined = (page.entries + entries.filterNot { it.ref.projectId in denied }).newestEntries()
  val answered = page.entries.mapTo(mutableSetOf()) { it.ref.projectId }
  if (!page.truncated && page.nextCursors.isEmpty() && page.errors.isEmpty()) answered += cursorErrors
  val remaining = if (nextCursors.isEmpty()) emptyList() else errors.filterNot { it.projectId in answered }
  val retry = page.truncated && page.errors.isNotEmpty()
  return page.copy(
    entries = combined.take(MAX_ROWS),
    viewers = viewers + page.viewers,
    providers = (page.providers + providers).distinctBy { it.host.lowercase() },
    errors = (page.errors + remaining).distinctBy { it.projectId },
    cursorErrors = if (nextCursors.isEmpty()) emptySet() else (cursorErrors - answered) + page.errors.map { it.projectId },
    nextCursors = if (!retry && page.nextCursors == nextCursors) emptyMap() else page.nextCursors,
    truncated = page.truncated || combined.size > MAX_ROWS,
  )
}
