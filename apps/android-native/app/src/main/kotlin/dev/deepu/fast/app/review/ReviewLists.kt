package dev.deepu.fast.app.review

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.issues.*
import dev.deepu.fast.app.pulls.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PullList(
  hub: ReviewState, store: PullRequestsStore, core: T3Core, computers: List<EnvironmentModel>, open: (ThreadRef) -> Unit,
) {
  val state by store.state.collectAsState()
  val labels = remember(computers) { computers.associate { it.id to it.label } }
  val control = hub.current
  val list = control.scroll
  val scope = control.computer
  val repository = hub.repository
  val filter = hub.pullFilter
  val search = control.query
  var observed by remember(state.sources) { mutableStateOf(emptyMap<PullRequestKey, PullRequestDetail>()) }
  val view = state.selected
  if (view != null) {
    val comments = remember(store) {
      ThreadComments { ref, id, cursor ->
        val (page, next) = store.comments(ref, id, cursor)
        CommentPage(page, next)
      }
    }
    view.detail?.let { detail ->
      if (observed[detail.entry.key] != detail) SideEffect { observed = observed + (detail.entry.key to detail) }
    }
    key(view.ref) { PullsDetail(store, view, labels[view.ref.environment], comments) { env, id -> open(ThreadRef(env, id)) } }
    return
  }
  ReviewHeader(hub, store::refresh)
  val sources = remember(state.sources, scope, observed) {
    state.sources.filter { scope == null || it.environment == scope }.map { source ->
      if (observed.isEmpty()) source else source.copy(page = source.page.copy(entries = source.page.entries.map { entry ->
        val updated = observed[entry.key]?.entry
        if (entry.open && updated != null && !updated.open) entry.copy(state = updated.state) else entry
      }))
    }
  }
  PillRow {
    ReviewMenu(if (hub.authored) "Yours" else "Views") { close ->
      FastMenuItem("All authors", !hub.authored) { control.update { hub.authored = false }; close() }
      FastMenuItem("Created by you", hub.authored) { control.update { hub.authored = true }; close() }
    }
    ReviewMenu(filter.label) { close ->
      Filter.entries.forEach { option ->
        FastMenuItem(option.label, option == filter) { control.update { hub.pullFilter = option }; close() }
      }
    }
    val count = listOf(scope != null, repository != null, hub.sort != PullsSort.Updated).count { it }
    ReviewMenu(if (count > 0) "Filters · $count" else "Filters") { close ->
      ComputerOptions(control, labels, close)
      GroupedDivider()
      FastMenuItem("All repositories", repository == null) { control.update { hub.repository = null }; close() }
      sources.flatMap { it.page.entries }.map { it.key.repositoryKey }.distinct().sorted().forEach { name ->
        FastMenuItem(name, repository == name) { control.update { hub.repository = name }; close() }
      }
      GroupedDivider()
      PullsSort.entries.forEach { option ->
        FastMenuItem(option.name, option == hub.sort) { control.update { hub.sort = option }; close() }
      }
    }
  }
  val links = computers.flatMap { computer ->
    key(computer.id) {
      val shell = core.shell(computer.id)?.collectAsStateWithLifecycle()?.value?.state
      val rows = shell?.threads
      val local by produceState(emptyList<ThreadPullRequestLink>(), rows) {
        value = withContext(Dispatchers.Default) {
          buildList {
            rows?.forEach { row ->
              val raw = row.pullRequests
              if (raw != null && !row.archivedAt.isPresent && !row.deletedAt.isPresent && row.lineage.listed) {
                try {
                  addAll(PullRequestCodec.threadLinks(ThreadRef(computer.id, row.id), raw))
                } catch (_: WireFault) {
                  return@forEach
                }
              }
            }
          }
        }
      }
      local
    }
  }
  val selection = PullRequestFilter(filter.state, repository, scope, hub.sort, hub.authored)
  val matches = remember(sources, selection, links, search, filter) {
    val scoped = if (scope == null) links else links.filter { it.thread.environmentId == scope }
    PullRequestAggregator.rows(sources, selection, scoped).filter {
      (filter.exact == null || it.entry.state == filter.exact) && it.entry.matches(search.trim())
    }
  }
  val hosts = computers.filter { scope == null || it.id == scope }
  val loading = state.loading.any { scope == null || scope == it }
  LazyColumn(
    Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(Fast.space.gutter),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    hosts.forEach { host ->
      val source = sources.find { it.environment == host.id }
      val problem = state.problems[host.id]
      val issue = when {
        problem != null -> problem.words()
        host.link == LinkStatus.NeedsPairing -> "Pair this computer again"
        host.link == LinkStatus.Connecting -> "Connecting…"
        host.link == LinkStatus.Failed -> "Connection failed"
        host.link == LinkStatus.Offline -> "Computer offline"
        source?.stale == true -> "Refresh to load the latest changes"
        else -> null
      }
      if (issue != null) item("host:${host.id.value}", "notice") { Banner("${host.label} · $issue") }
      source?.page?.providers?.forEach { provider ->
        if (!provider.configured) item("provider:${host.id.value}:${provider.host}", "notice") {
          Banner("${host.label} · ${provider.host} unavailable")
        }
      }
      source?.page?.errors?.let { errors ->
        itemsIndexed(errors, key = { index, error -> "error:${host.id.value}:${error.projectId.value}:$index" },
          contentType = { _, _ -> "notice" }) { _, error ->
          Banner("${host.label} · ${source.projects[error.projectId] ?: error.projectId.value} · ${error.message}")
        }
      }
    }
    if (loading) item("loading", "loading") { SteppedShimmer("Loading pull requests…", Fast.type.footnote) }
    val complete = sources.isNotEmpty() && sources.all { source ->
      source.online && !source.stale && source.page.errors.isEmpty() && source.page.providers.all { it.configured } &&
        !source.page.truncated && !source.page.hasMore
    }
    if (matches.isEmpty() && !loading && (hosts.isEmpty() || complete)) {
      item("empty", "empty") {
        when {
          hosts.isEmpty() -> EmptyState("No computers", "Pair a computer to see pull requests.", Modifier.fillMaxWidth())
          repository != null || search.isNotBlank() || sources.any { it.page.entries.isNotEmpty() } ->
            EmptyState("No matches", "Try another filter or search.", Modifier.fillMaxWidth())
          else -> EmptyState("No pull requests", "Refresh to check for new pull requests.", Modifier.fillMaxWidth())
        }
      }
    }
    items(matches, key = { "pull:${it.entry.key.repositoryKey}#${it.entry.key.number}" }, contentType = { "pull" }) { row ->
      val host = row.sources.map { it.environment }.distinct().joinToString(" · ") { labels[it] ?: it.value }
      GroupedCard {
        PullHeader(row.entry, host, observed[row.entry.key]?.checks?.summary, row.stale, Modifier.tap(row.online) { store.select(row.entry.ref) })
        row.linkedThreads.forEach { ref ->
          GroupedDivider()
          val computer = if (scope == null) labels[ref.environmentId] ?: ref.environmentId.value else null
          ThreadLink(ref, core.threadTitle(ref), { env, id -> open(ThreadRef(env, id)) }, computer)
        }
      }
    }
    sources.forEach { source ->
      if (source.page.hasMore && source.online && !source.stale) item("more:${source.environment.value}", "more") {
        val label = if (sources.size == 1) "Load more" else "Load more · ${labels[source.environment] ?: source.environment.value}"
        FastButton(label, ButtonTone.Secondary, { store.more(source.environment) }, Modifier.fillMaxWidth(), source.environment !in state.loading)
      } else if (source.page.truncated && !source.page.hasMore) item("limit:${source.environment.value}", "notice") {
        Banner("${labels[source.environment] ?: source.environment.value} · Some pull requests aren’t shown.")
      }
    }
  }
}

@Composable
internal fun IssueList(
  hub: ReviewState, store: IssuesStore, computers: List<EnvironmentModel>, open: (ThreadRef) -> Unit,
) {
  val state by store.state.collectAsState()
  val labels = remember(computers) { computers.associate { it.id to it.label } }
  val view = state.selected
  if (view != null) {
    val uri = LocalUriHandler.current
    key(view.ref) {
      IssueDetailScreen(store, view, labels[view.ref.environment], { _, pull ->
        if (pull.url.startsWith("https://")) runCatching { uri.openUri(pull.url) }
      }, open)
    }
    return
  }
  val control = hub.current
  val list = control.scroll
  val active = hub.issues.copy(search = control.query, computer = control.computer)
  ReviewHeader(hub, store::refresh)
  val sources = state.sources.filter { active.computer == null || it.environment == active.computer }
  val hosts = computers.filter { active.computer == null || it.id == active.computer }
  val rows = remember(state.sources, active) { state.rows(active) }
  val loading = state.loading.any { active.computer == null || it == active.computer }
  val scroll = if (rows.isEmpty() && (!state.hostsLoaded || loading)) rememberLazyListState() else list
  PillRow {
    ReviewMenu(if (state.involvement == Involvement.All) "Views" else state.involvement.name) { close ->
      Involvement.entries.forEach { value ->
        FastMenuItem(value.name, value == state.involvement) { control.update { store.involvement(value) }; close() }
      }
    }
    ReviewMenu(active.category?.name ?: "All") { close ->
      (IssueCategory.entries + null).forEach { value ->
        FastMenuItem(value?.name ?: "All", active.category == value) {
          control.update { hub.issues = hub.issues.copy(category = value) }
          close()
        }
      }
    }
    val count = listOf(active.computer, active.projectId).count { it != null }
    ReviewMenu(if (count > 0) "Filters · $count" else "Filters") { close ->
      ComputerOptions(control, labels, close)
      GroupedDivider()
      FastMenuItem("All projects", active.projectId == null) {
        control.update { hub.issues = hub.issues.copy(projectId = null) }
        close()
      }
      val projects by store.projects.collectAsState(emptyMap())
      val titles = buildMap {
        projects.filterKeys { active.computer == null || active.computer == it }.values.flatten().forEach { put(it.id, it.title) }
        sources.flatMap { it.page.entries }.forEach { put(it.ref.projectId, it.projectTitle) }
      }
      titles.forEach { (id, name) ->
        FastMenuItem(name, active.projectId == id) {
          control.update { hub.issues = hub.issues.copy(projectId = id) }
          close()
        }
      }
    }
  }
  LazyColumn(
    Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(Fast.space.gutter),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    hosts.forEach { host ->
      val problem = state.problems[host.id]?.words() ?: when (host.link) {
        LinkStatus.NeedsPairing -> "Pair this computer again"
        LinkStatus.Connecting -> "Connecting…"
        LinkStatus.Failed -> "Connection failed"
        LinkStatus.Offline -> "Computer offline"
        LinkStatus.Online -> null
      }
      if (problem != null) item("host:${host.id.value}", "notice") { Notice("${host.label} · $problem") }
    }
    sources.forEach { source ->
      val host = labels[source.environment] ?: source.environment.value
      val id = source.environment.value
      itemsIndexed(source.page.errors, key = { index, error -> "error:$id:${error.projectId.value}:$index" }, contentType = { _, _ -> "notice" }) { _, error ->
        Notice("$host · ${error.projectTitle} · ${error.message}")
      }
      items(source.page.trackers.filterNot { it.configured }, key = { "tracker:$id:${it.tracker}:${it.host}" }, contentType = { "notice" }) {
        Notice("$host · ${it.host} · ${it.detail ?: "Unavailable"}")
      }
    }
    if (loading) item("loading", "loading") { SteppedShimmer("Loading issues…", Fast.type.footnote) }
    val complete = (sources.isNotEmpty() || state.hostsLoaded) && hosts.all { it.link == LinkStatus.Online && it.id !in state.problems } &&
      sources.all { !it.stale && it.page.errors.isEmpty() && it.page.trackers.all { tracker -> tracker.configured } && !it.page.hasMore && !it.page.truncated }
    if (rows.isEmpty() && !loading && complete) item("empty", "empty") {
      when {
        hosts.isEmpty() -> EmptyState("No computers", "Pair a computer to see issues.")
        sources.isEmpty() -> EmptyState("Issues unavailable", "Check access on this computer.")
        active.search.isNotBlank() || active.project != null || active.projectId != null || state.involvement != Involvement.All || sources.any { it.page.entries.isNotEmpty() } ->
          EmptyState("No matches", "Try another filter or search.")
        else -> EmptyState("No issues", "Refresh to check for new issues.")
      }
    }
    items(rows, key = { it.entry.ref.identity.toString() }, contentType = { "issue" }) { row ->
      val host = row.sources.map { labels[it.environment] ?: it.environment.value }.distinct().joinToString(" · ")
      GroupedCard {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).tap(row.online) { store.select(row.entry.ref) }.padding(14.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp)) {
          IssueHeader(row.entry)
          val meta = listOfNotNull(host, row.entry.author?.let { "@${it.login}" }, if (row.stale) "Out of date" else null)
          Txt(meta.joinToString(" · "), Fast.type.label, Fast.colors.foregroundMuted)
        }
      }
    }
    sources.forEach { source ->
      val host = labels[source.environment] ?: source.environment.value
      if (source.online && !source.stale && source.page.hasMore) item("more:${source.environment.value}", "more") {
        FastButton(if (sources.size == 1) "Load more" else "Load more · $host", ButtonTone.Secondary,
          { store.more(source.environment) }, Modifier.fillMaxWidth(), source.environment !in state.loading)
      } else if (source.page.truncated || source.page.nextCursors.isNotEmpty() && !source.page.hasMore) item("limit:${source.environment.value}", "notice") {
        Notice("$host · Some issues aren’t shown.")
      }
    }
  }
}
