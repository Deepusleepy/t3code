package dev.deepu.fast.app.issues

import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.app.review.ReviewState
import dev.deepu.fast.app.review.ReviewHeader
import androidx.compose.ui.platform.LocalUriHandler
import dev.deepu.fast.app.views.SavedViewsBar
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core

@Composable
fun rememberIssuesStore(core: T3Core): IssuesStore {
  val scope = rememberCoroutineScope()
  fun create() = IssuesStore(scope, core.issuesTransport())
  val saver = remember(core, scope) {
    listSaver<IssuesStore, Any?>(
      save = { store ->
        store.selection()?.let { (owner, ref) ->
          listOf(owner.env.value, owner.gen, ref.projectId.value, ref.scope.tracker, ref.scope.host, ref.scope.scope, ref.key, ref.instance)
        }.orEmpty()
      },
      restore = { values ->
        val owner = Owner(EnvironmentId(values[0] as String), values[1] as Long)
        val tracker = IssueScope(values[3] as String, values[4] as String, values[5] as String)
        val ref = IssueRef(owner.env, ProjectId(values[2] as String), tracker, values[6] as String, values[7] as String?)
        create().apply { restoreSelection(owner, ref) }
      },
    )
  }
  return rememberSaveable(core, saver = saver) { create() }
}

@Composable
fun IssuesScreen(
  store: IssuesStore,
  computers: List<EnvironmentModel>,
  onOpenPull: (IssueRef, IssueReference) -> Unit,
  onOpenThread: (ThreadRef) -> Unit,
  modifier: Modifier = Modifier.navigationBarsPadding(),
) {
  DisposableEffect(store) { onDispose { store.exit() } }
  LifecycleStartEffect(store) {
    store.open()
    onStopOrDispose { store.pause() }
  }
  val destination = LocalDestination.current
  val issue = destination?.target as? DeepLink.Issue
  if (issue != null) {
    val snapshot by store.state.collectAsState()
    val source = snapshot.sources.find { it.environment == issue.environment }
    if (source?.online == true || issue.environment in snapshot.problems) LaunchedEffect(issue, source) {
      val existing = source?.page?.entries?.find {
        val ref = it.ref
        ref.projectId == issue.project && ref.key == issue.key && ref.scope.tracker == issue.tracker &&
          ref.scope.scope == issue.scope && (issue.host == null || ref.scope.host == issue.host)
      }
      val host = issue.host ?: source?.page?.trackers?.singleOrNull { it.tracker == issue.tracker }?.host
        ?: when (issue.tracker) {
          "linear" -> "linear.app"
          "gitlab" -> "gitlab.com"
          else -> "github.com"
        }
      store.select(existing?.ref ?: IssueRef(issue.environment, issue.project, IssueScope(issue.tracker, host, issue.scope), issue.key))
      destination.consume()
    }
  }
  IssueList(null, store, computers, onOpenThread, modifier, onOpenPull)
}

@Composable
internal fun IssueList(
  hub: ReviewState?,
  store: IssuesStore,
  computers: List<EnvironmentModel>,
  onOpenThread: (ThreadRef) -> Unit,
  modifier: Modifier = Modifier,
  onOpenPull: ((IssueRef, IssueReference) -> Unit)? = null,
) {
  val state by store.state.collectAsState()
  val filter = state.filter
  val list = hub?.current?.scroll ?: rememberLazyListState()
  val labels = remember(computers) { computers.associate { it.id to it.label } }
  val view = state.selected
  Column(modifier.fillMaxSize().background(Fast.colors.screen).imePadding()) {
    if (view != null) {
      key(view.ref, store.selection()?.first) {
        val uri = LocalUriHandler.current
        IssueDetailScreen(store, view, labels[view.ref.environment], onOpenPull ?: { _, pull ->
          if (pull.url.startsWith("https://")) runCatching { uri.openUri(pull.url) }
        }, onOpenThread)
      }
      return@Column
    }
    key(store) {
      val active = filter.copy(computer = filter.computer?.takeIf { it in labels })
      val sources = state.sources.filter { active.computer == null || it.environment == active.computer }
      val hosts = computers.filter { active.computer == null || it.id == active.computer }
      val rows = remember(state.sources, active) { state.rows(active) }
      val loading = state.loading.any { active.computer == null || it == active.computer }
      fun choose(next: IssueFilter) {
        store.filter(next)
        list.requestScrollToItem(0)
      }
      IssueFilters(active, state, computers, store, hub, ::choose)
      SavedViewsBar(active, ::choose)
      LazyColumn(
        Modifier.fillMaxSize(), state = if (rows.isEmpty() && (!state.hostsLoaded || loading)) rememberLazyListState() else list, contentPadding = PaddingValues(Fast.space.gutter),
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
            active != IssueFilter() || sources.any { it.page.entries.isNotEmpty() } ->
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
  }
}

@Composable
private fun IssueFilters(
  filter: IssueFilter, state: IssuesState, computers: List<EnvironmentModel>, store: IssuesStore,
  hub: ReviewState?,
  choose: (IssueFilter) -> Unit,
) {
  var projects by remember { mutableStateOf(false) }
  var filters by remember { mutableStateOf(false) }
  var people by remember { mutableStateOf(false) }
  val computer = computers.find { it.id == filter.computer }?.label ?: "All computers"
  if (hub != null) {
    ReviewHeader(hub, store::refresh, query = filter.search, onQuery = { choose(filter.copy(search = it)) })
  } else {
    AppBar("Issues", computer, null) {
      IconButton(Glyphs.Filters, "Filter by project or computer", { projects = true })
      IconButton(Glyphs.Refresh, "Refresh issues", store::refresh)
    }
    Row(Modifier.padding(horizontal = Fast.space.gutter, vertical = 6.dp).background(Fast.colors.groupedCard, Fast.radius.fieldShape),
      verticalAlignment = Alignment.CenterVertically) {
      Icon(Glyphs.Search, Fast.colors.iconMuted, Fast.size.iconSmall, Modifier.padding(start = 12.dp))
      IssueField(filter.search, "Search issues", Modifier.weight(1f)) { choose(filter.copy(search = it.take(200))) }
      if (filter.search.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", { choose(filter.copy(search = "")) })
    }
  }
  val pages = remember(state.sources, filter.computer) {
    state.sources.filter { filter.computer == null || it.environment == filter.computer }.map { it.page }
  }
  val shellProjects by store.projects.collectAsStateWithLifecycle(emptyMap())
  val titles = remember(pages, shellProjects, filter.computer) {
    val names = buildMap<ProjectId, String> {
      for ((env, projects) in shellProjects) {
        if (filter.computer == null || filter.computer == env) projects.forEach { put(it.id, it.title) }
      }
      for (page in pages) {
        page.scopes.keys.forEach { putIfAbsent(it, it.value) }
        page.errors.forEach { put(it.projectId, it.projectTitle) }
        page.entries.forEach { put(it.ref.projectId, it.projectTitle) }
      }
    }
    val counts = names.values.groupingBy { it }.eachCount()
    names.mapValues { (id, title) -> if (counts[title] == 1) title else "$title · ${id.value}" }
  }
  val selection = filter.projectId?.let { titles[it] ?: it.value } ?: filter.project?.let { "${it.host}/${it.scope}" }
  selection?.let { title ->
    Row(Modifier.padding(horizontal = Fast.space.gutter), verticalAlignment = Alignment.CenterVertically) {
      ProjectChip(title.substringAfterLast('/'))
      Txt(title, Fast.type.labelMedium, Fast.colors.foreground, Modifier.weight(1f).padding(start = 8.dp))
      IconButton(Glyphs.Close, "Clear project filter", { choose(filter.copy(project = null, projectId = null)) })
    }
  }
  Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter),
    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    if (hub != null) IconButton(Glyphs.Filters, "Filter by project or computer", { projects = true })
    (IssueCategory.entries + null).forEach { category ->
      Choice(category?.name ?: "All", filter.category == category) { choose(filter.copy(category = category)) }
    }
    val count = filter.labels.size + (if (filter.assignee != null) 1 else 0) + (if (filter.sort != IssueSort.Updated) 1 else 0)
    Choice(if (count == 0) "Filters" else "Filters · $count", count > 0) { filters = true }
    val active = state.involvement != Involvement.All
    Choice(if (active) state.involvement.title else "Involvement", active) { people = true }
  }
  if (filters) IssueFiltersSheet(filter, pages, {
    filters = false
    choose(it)
  }, { filters = false })
  FastSheet(people, { people = false }) {
    Involvement.entries.forEach { value ->
      FastMenuItem(if (value == Involvement.All) "Anyone" else value.title, value == state.involvement) {
        people = false
        choose(filter.copy(involvement = value))
      }
    }
  }
  FastSheet(projects, { projects = false }) {
    val choices = remember(titles) { titles.entries.sortedBy { it.value.lowercase() } }
    val scopes = remember(pages) {
      pages.flatMap { page ->
        page.scopes.values.flatten() + page.entries.map { it.ref.scope }
      }.distinctBy { it.canonical }.sortedBy { it.scope.lowercase() }
    }
    LazyColumn(Modifier.padding(horizontal = Fast.space.gutter)) {
      item("all-computers", "choice") { FastMenuItem("All computers", filter.computer == null) { choose(filter.copy(computer = null)) } }
      items(computers, key = { "computer:${it.id.value}" }, contentType = { "choice" }) { host ->
        FastMenuItem(host.label, host.id == filter.computer) { choose(filter.copy(computer = host.id, project = null, projectId = null)) }
      }
      item("all-projects", "all-projects") {
        GroupedDivider()
        FastMenuItem("All projects", selection == null) {
          choose(filter.copy(project = null, projectId = null))
          projects = false
        }
      }
      items(choices, key = { "project:${it.key.value}" }, contentType = { "choice" }) { (id, title) ->
        FastMenuItem(title, id == filter.projectId, leading = { ProjectChip(title) }) {
          choose(filter.copy(projectId = id, project = null))
          projects = false
        }
      }
      if (scopes.isNotEmpty()) item("scopes", "divider") { GroupedDivider() }
      items(scopes, key = { "scope:${it.canonical}" }, contentType = { "choice" }) { scope ->
        FastMenuItem("${scope.host}/${scope.scope}", filter.project?.canonical == scope.canonical,
          leading = { ProjectChip(scope.scope.substringAfterLast('/')) }) {
          choose(filter.copy(project = scope, projectId = null))
          projects = false
        }
      }
    }
  }
}

@Composable
internal fun Choice(text: String, active: Boolean, click: () -> Unit) {
  Pressable(click, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { selected = active }) {
    Txt(text, Fast.type.labelMedium, if (active) Fast.colors.primaryForeground else Fast.colors.foreground,
      Modifier.background(if (active) Fast.colors.primary else Fast.colors.groupedCard, CircleShape).padding(horizontal = 10.dp, vertical = 8.dp))
  }
}

@Composable
internal fun IssueField(value: String, label: String, modifier: Modifier = Modifier, lines: Int = 1, update: (String) -> Unit) {
  BasicTextField(
    value, update, modifier.heightIn(min = 48.dp).padding(12.dp).semantics { contentDescription = label },
    textStyle = Fast.type.body.copy(color = Fast.colors.foreground), singleLine = lines == 1, maxLines = lines,
    cursorBrush = SolidColor(Fast.colors.primaryText),
    decorationBox = { inner ->
      Box {
        if (value.isEmpty()) Txt(label, Fast.type.body, Fast.colors.foregroundMuted)
        inner()
      }
    },
  )
}

@Composable
internal fun IssueHeader(entry: IssueEntry) {
  val scope = entry.ref.scope
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    ProjectChip(scope.scope.substringAfterLast('/'))
    Txt(if (scope.host == "github.com") scope.scope else "${entry.ref.instance ?: scope.host}/${scope.scope}",
      Fast.type.labelMedium, Fast.colors.foregroundMuted, Modifier.weight(1f), maxLines = 2)
    Txt(entry.displayKey, Fast.type.labelTnum, Fast.colors.foregroundMuted)
  }
  Txt(entry.title, Fast.type.bodyBold, Fast.colors.foreground)
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Dot(if (entry.state.category == IssueCategory.Open) Fast.colors.statusEmerald else Fast.colors.statusIndigo, 8.dp)
    Txt(entry.state.name, Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f))
    Icon(Glyphs.Message, Fast.colors.iconMuted, Fast.size.iconSmall)
    Txt(entry.commentCount.toString(), Fast.type.labelTnum, Fast.colors.foregroundMuted, Modifier.clearAndSetSemantics {
      contentDescription = if (entry.commentCount == 1) "1 comment" else "${entry.commentCount} comments"
    })
  }
}

@Composable
internal fun Notice(text: String) {
  Txt(text, Fast.type.footnote, Fast.colors.foreground,
    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.background(Fast.colors.statusAmber.copy(alpha = 0.12f), Fast.radius.fieldShape).padding(12.dp))
}

internal fun IssueProblem.words() = when (this) {
  IssueProblem.Offline -> "Computer offline"
  IssueProblem.Denied -> "Access denied"
  IssueProblem.Unconfirmed -> "Change unconfirmed. Refresh before trying again."
  IssueProblem.Malformed -> "Couldn’t read the response"
  IssueProblem.Unsupported -> "Issues unavailable on this computer"
  IssueProblem.Failed -> "Request failed. Try again."
}
