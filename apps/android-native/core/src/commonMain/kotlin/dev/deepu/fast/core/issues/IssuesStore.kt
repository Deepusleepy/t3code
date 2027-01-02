package dev.deepu.fast.core.issues

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.RefreshWindow
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.pulls.LinkedThread
import dev.deepu.fast.core.pulls.PullRequestCodec
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class IssueSection { Detail, Threads, Comments, Candidates, Write }

data class IssueView(
  val ref: IssueRef,
  val canWrite: Boolean,
  val online: Boolean = true,
  val detail: IssueDetail? = null,
  val threads: List<LinkedThread> = emptyList(),
  val candidates: IssueCandidates? = null,
  val candidateQuery: String = "",
  val loading: Set<IssueSection> = emptySet(),
  val problems: Map<IssueSection, IssueProblem> = emptyMap(),
  val saved: Int = 0,
) {
  val unconfirmed get() = problems[IssueSection.Write] == IssueProblem.Unconfirmed
  val readOnly get() = online && IssueSection.Detail !in loading && IssueSection.Detail !in problems &&
    detail != null && (!canWrite || !detail.writable)
  val busy get() = !online || IssueSection.Write in loading || IssueSection.Detail in loading
  fun allows(action: String) = canWrite && detail?.allows(action) == true
}

data class IssuesState(
  val sources: List<IssueSource> = emptyList(),
  val hostsLoaded: Boolean = false,
  val loading: Set<EnvironmentId> = emptySet(),
  val problems: Map<EnvironmentId, IssueProblem> = emptyMap(),
  val involvement: Involvement = Involvement.All,
  val selected: IssueView? = null,
  val filter: IssueFilter = IssueFilter(involvement = involvement),
) {
  fun rows(filter: IssueFilter = this.filter) = sources.aggregate(filter)
}

private fun Exception.problem() = when (this) {
  is CancellationException -> throw this
  is WireFault -> IssueProblem.Malformed
  is IssueFailure -> problem
  else -> IssueProblem.Failed
}

class IssuesStore(
  private val scope: CoroutineScope,
  private val transport: IssuesTransport,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
) {
  private val registry = (transport as? LiveIssues)?.registry
  private val initial = registry?.snapshots().orEmpty().filter { it.issues.value != null }
  private val model = MutableStateFlow(IssuesState(sources = initial.mapNotNull { it.issues.value }, hostsLoaded = initial.isNotEmpty()))
  private val freshness = RefreshWindow<EnvironmentId>().apply {
    for (snap in initial) {
      val at = snap.issuesAt
      if (at != null && snap.issues.value?.stale == false) loadedAt(snap.owner.env, at)
    }
  }
  val state = model.asStateFlow()
  val projects = transport.projects
  private var hosts = initial.associate { it.owner.env to IssuesHost(it.owner, online = false, canWrite = false) }
  private val lists = mutableMapOf<EnvironmentId, Job>()
  private val sections = mutableMapOf<IssueSection, Job>()
  private var observer: Job? = null

  fun selection(): Pair<Owner, IssueRef>? {
    val ref = state.value.selected?.ref ?: return null
    val owner = hosts[ref.environment]?.owner ?: return null
    return owner to ref
  }

  fun restoreSelection(owner: Owner, ref: IssueRef) {
    require(owner.env == ref.environment && observer == null)
    hosts = hosts + (owner.env to IssuesHost(owner, online = false, canWrite = false))
    model.value = model.value.copy(selected = IssueView(ref, canWrite = false, online = false))
  }

  fun open() {
    if (observer != null) return
    observer = scope.launch {
      transport.hosts.collect { next ->
        val previous = hosts
        hosts = next.associateBy { it.owner.env }
        previous.forEach { (env, old) ->
          val host = hosts[env]
          if (host?.owner != old.owner) purge(env)
          else if (host != old) {
            if (host != old.copy(online = true)) freshness.invalidate(env)
            if (!host.online) suspendHost(env)
            else if (state.value.selected?.ref?.environment == env) {
              pauseDetail()
              change { copy(online = true) }
              refreshDetail()
            }
          }
        }
        hosts.forEach { (env, host) ->
          if (host.online && host != previous[env]) {
            if (freshness.fresh(env)) source(env) { it.copy(online = true, stale = false) }
            else load(host)
          }
        }
        model.value = state.value.copy(hostsLoaded = true)
      }
    }
  }

  private fun pauseDetail() {
    stopSections()
    change {
      val interrupted = IssueSection.Write in loading
      copy(online = false, canWrite = false, loading = emptySet(),
        problems = if (interrupted) problems + (IssueSection.Write to IssueProblem.Unconfirmed) else problems)
    }
  }

  private fun suspendHost(env: EnvironmentId) {
    stopList(env)
    source(env) { it.copy(online = false, stale = true) }
    if (state.value.selected?.ref?.environment == env) pauseDetail()
  }

  fun pause() {
    observer?.cancel()
    observer = null
    hosts = hosts.mapValues { (env, host) ->
      suspendHost(env)
      host.copy(online = false)
    }
  }

  fun exit() {
    pause()
    hosts = emptyMap()
    freshness.clear()
    dismiss()
    model.value = IssuesState(involvement = state.value.involvement, filter = state.value.filter)
  }

  fun involvement(value: Involvement) = filter(state.value.filter.copy(involvement = value))

  fun filter(value: IssueFilter) {
    val current = state.value
    if (value == current.filter) return
    if (value.listing() == current.filter.listing()) {
      model.value = current.copy(filter = value)
      return
    }
    dismiss()
    lists.values.forEach { it.cancel() }
    lists.clear()
    freshness.clear()
    model.value = IssuesState(involvement = value.involvement, hostsLoaded = current.hostsLoaded, filter = value)
    hosts.values.filter { it.online }.forEach { load(it) }
  }

  fun refresh() {
    if (state.value.selected != null) return refreshDetail()
    hosts.values.filter { it.online }.forEach { load(it, refresh = true) }
  }

  fun more(env: EnvironmentId) {
    val host = hosts[env] ?: return
    val source = state.value.sources.find { it.environment == env } ?: return
    if (host.online && env !in state.value.loading && source.page.hasMore && !source.stale) load(host, more = true)
  }

  private fun stopList(env: EnvironmentId) {
    lists.remove(env)?.cancel()
    model.value = state.value.copy(loading = state.value.loading - env)
  }

  private fun purge(env: EnvironmentId) {
    hosts[env]?.let { registry?.snapshots(it.owner)?.issues?.value = null }
    freshness.invalidate(env)
    stopList(env)
    if (state.value.selected?.ref?.environment == env) dismiss()
    model.value = state.value.copy(sources = state.value.sources.filterNot { it.environment == env }, problems = state.value.problems - env)
  }

  private fun source(env: EnvironmentId, update: (IssueSource) -> IssueSource) {
    model.value = state.value.copy(sources = state.value.sources.map { if (it.environment == env) update(it) else it })
  }

  private fun load(host: IssuesHost, refresh: Boolean = false, more: Boolean = false) {
    val env = host.owner.env
    freshness.invalidate(env)
    stopList(env)
    val previous = state.value.sources.find { it.environment == env }?.page
    val payload = listPayload(state.value.filter, if (more) previous?.nextCursors else null, refresh)
    model.value = state.value.copy(loading = state.value.loading + env, problems = state.value.problems - env)
    lists[env] = scope.launch {
      try {
        val page = withContext(decode) {
          IssueCodec.list(env, transport.request(host.owner, "issues.list", payload)).merge(previous, more)
        }
        ensureActive()
        if (!transport.current(host.owner)) return@launch purge(env)
        if (page.errors.isEmpty()) freshness.loaded(env)
        val others = state.value.sources.filterNot { it.environment == env }
        val source = IssueSource(env, page)
        if (state.value.filter.listing() == IssueFilter().listing()) {
          registry?.snapshots(host.owner)?.let { snap ->
            snap.issues.value = source
            if (page.errors.isEmpty()) snap.issuesAt = kotlin.time.TimeSource.Monotonic.markNow()
          }
        }
        model.value = state.value.copy(sources = (others + source).sortedBy { it.environment.value })
      } catch (error: Exception) {
        val problem = error.problem()
        ensureActive()
        if (!transport.current(host.owner)) return@launch purge(env)
        if (problem == IssueProblem.Denied) purge(env)
        else if (!more) source(env) { it.copy(stale = true) }
        model.value = state.value.copy(problems = state.value.problems + (env to problem))
      } finally {
        if (isActive) model.value = state.value.copy(loading = state.value.loading - env)
      }
    }
  }

  private fun stopSections() {
    sections.values.forEach { it.cancel() }
    sections.clear()
  }

  fun dismiss() {
    stopSections()
    model.value = state.value.copy(selected = null)
  }

  fun select(ref: IssueRef) {
    val host = hosts[ref.environment]?.takeIf { it.online } ?: return
    dismiss()
    model.value = state.value.copy(selected = IssueView(ref, host.canWrite))
    details(ref, false)
    threads(ref)
  }

  fun refreshDetail() {
    val view = state.value.selected ?: return
    if (view.busy) return
    details(view.ref, true)
    threads(view.ref)
  }

  private fun details(ref: IssueRef, refresh: Boolean) {
    cancel(IssueSection.Comments)
    val payload = ref.payload(if (refresh) """"refresh":true""" else "")
    run(IssueSection.Detail, "issues.detail", payload, { IssueCodec.detail(ref, it) }) { result ->
      reconcile(result.entry)
      copy(detail = result, canWrite = hosts[ref.environment]?.canWrite == true, problems = problems - IssueSection.Write)
    }
  }

  private fun threads(ref: IssueRef) {
    run(IssueSection.Threads, "issues.linkedThreads", ref.payload(thread = true), {
      PullRequestCodec.linkedThreads(ref.environment, it).filterNot { thread -> thread.archivedAt.isPresent }.distinctBy { thread -> thread.ref }
    }) { copy(threads = it) }
  }

  fun moreComments() {
    val view = state.value.selected ?: return
    val detail = view.detail ?: return
    val cursor = detail.commentsCursor ?: return
    if (view.busy || IssueSection.Comments in view.loading || !detail.canLoadComments) return
    run(IssueSection.Comments, "issues.comments", view.ref.payload(""""cursor":${quote(cursor)}"""), IssueCodec::comments) { page ->
      val combined = (detail.comments + page.comments).distinctBy { it.id }
      copy(detail = detail.copy(comments = combined.take(COMMENT_LIMIT), commentsCursor = page.nextCursor?.takeUnless { it == cursor }))
    }
  }

  fun candidates(query: String = "") {
    val view = state.value.selected ?: return
    if (!view.allows("labels") && !view.allows("assignees")) return
    val field = if (query.isBlank()) "" else """"query":${quote(query.take(320))}"""
    run(IssueSection.Candidates, "issues.candidates", view.ref.payload(field, candidates = true), IssueCodec::candidates) {
      copy(candidates = it, candidateQuery = query)
    }
  }

  fun clearCandidates() {
    cancel(IssueSection.Candidates)
    change { copy(candidates = null, candidateQuery = "") }
  }

  fun submit(change: IssueChange) {
    val view = state.value.selected ?: return
    val detail = view.detail ?: return
    if (!view.canWrite || view.busy || view.unconfirmed) return
    val (method, payload) = try {
      change.request(view.ref, detail)
    } catch (_: IllegalArgumentException) {
      change { copy(problems = problems + (IssueSection.Write to IssueProblem.Denied)) }
      return
    }
    cancel(IssueSection.Comments)
    stopList(view.ref.environment)
    val pending = detail.copy(entry = detail.entry.preview(change), body = (change as? IssueChange.Edit)?.body ?: detail.body)
    change { copy(detail = pending) }
    run(IssueSection.Write, method, payload, {}, rollback = detail) {
      reconcile(pending.entry, change)
      copy(saved = saved + 1)
    }
  }

  private fun reconcile(entry: IssueEntry, mutation: IssueChange? = null) {
    val ref = entry.ref
    val filter = state.value.filter
    val sources = state.value.sources
    for (held in sources) {
      if (mutation == null && held.environment != ref.environment) continue
      if (held.page.entries.none { it.ref.identity == ref.identity }) continue
      val entries = held.page.entries.mapNotNull { old ->
        when {
          old.ref.identity != ref.identity -> old
          mutation is IssueChange.Assign && mutation.people.isEmpty() && filter.involvement == Involvement.Assigned -> null
          old.ref.environment == ref.environment && old.ref.projectId == ref.projectId -> entry
          mutation != null -> old.preview(mutation)
          else -> old
        }
      }
      source(held.environment) { it.copy(page = it.page.copy(entries = entries)) }
    }
    if (mutation != null && (filter.labels.isNotEmpty() || filter.assignee != null || filter.involvement != Involvement.All)) {
      for ((env, host) in hosts) {
        if (!host.online) continue
        val page = sources.find { it.environment == env }?.page
        val affected = page?.covers(ref.scope.canonical) ?: (env in state.value.loading)
        if (env == ref.environment || affected) load(host, refresh = true)
      }
    }
  }

  private fun change(transform: IssueView.() -> IssueView) {
    val current = state.value.selected ?: return
    val next = current.transform()
    model.value = state.value.copy(selected = next)
  }

  private fun cancel(section: IssueSection) {
    sections.remove(section)?.cancel()
    change { copy(loading = loading - section, problems = problems - section) }
  }

  private fun <T> run(
    section: IssueSection, method: String, payload: String, read: (String) -> T,
    rollback: IssueDetail? = null, apply: IssueView.(T) -> IssueView,
  ) {
    val ref = state.value.selected?.ref ?: return
    val host = hosts[ref.environment]?.takeIf { it.online } ?: return
    cancel(section)
    change { copy(loading = loading + section) }
    sections[section] = scope.launch {
      try {
        val result = withContext(decode) { read(transport.request(host.owner, method, payload)) }
        ensureActive()
        if (!transport.current(host.owner)) return@launch purge(host.owner.env)
        change { apply(result) }
        if (section == IssueSection.Write) {
          clearCandidates()
          details(ref, true)
        }
      } catch (error: Exception) {
        val problem = error.problem()
        ensureActive()
        if (!transport.current(host.owner)) return@launch purge(host.owner.env)
        if (problem == IssueProblem.Denied && section == IssueSection.Detail) {
          purge(host.owner.env)
          model.value = state.value.copy(problems = state.value.problems + (host.owner.env to problem))
          return@launch
        }
        change { copy(detail = rollback ?: detail, problems = problems + (section to problem)) }
      } finally {
        if (isActive) change { copy(loading = loading - section) }
      }
    }
  }
}

private fun IssuePage.covers(scope: IssueScope) =
  trackers.any { it.tracker == scope.tracker && it.host.equals(scope.host, true) } ||
    scopes.values.any { bindings -> bindings.any { it.canonical == scope } } ||
    entries.any { it.ref.scope.canonical == scope }

private fun IssuePage.merge(previous: IssuePage?, more: Boolean): IssuePage {
  if (previous == null) return this
  val failed = errors.mapTo(mutableSetOf()) { it.projectId }
  val retained = previous.entries.filter { more || it.ref.projectId in failed }
  val combined = (entries + retained).distinctBy { it.ref.projectId to it.ref.identity }.sortedByDescending { it.updatedAt }
  return copy(
    entries = combined.take(ROW_LIMIT),
    nextCursors = if (more && errors.isEmpty() && nextCursors == previous.nextCursors) emptyMap() else nextCursors,
    viewers = if (more) previous.viewers + viewers else viewers,
    scopes = if (more) previous.scopes + scopes else scopes,
    trackers = if (more) (trackers + previous.trackers).distinctBy { it.tracker to it.host } else trackers,
    firstPageErrors = if (more) previous.firstPageErrors else errors,
    errors = if (more) previous.firstPageErrors + errors else errors,
    truncated = truncated || combined.size > ROW_LIMIT,
  )
}

private fun IssueEntry.preview(change: IssueChange) = when (change) {
  is IssueChange.Move -> copy(state = change.state)
  is IssueChange.Edit -> copy(title = change.title?.trim() ?: title)
  is IssueChange.Assign -> copy(assignees = change.people)
  is IssueChange.Labels -> copy(labels = change.labels)
  is IssueChange.Comment -> copy(commentCount = commentCount + 1)
}
