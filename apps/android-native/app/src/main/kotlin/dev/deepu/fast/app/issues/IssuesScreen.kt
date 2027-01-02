package dev.deepu.fast.app.issues

import dev.deepu.fast.app.ui.displayConnection
import androidx.compose.foundation.border
import dev.deepu.fast.app.settings.DetailSheet
import dev.deepu.fast.app.pulls.StartAgent
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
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
import dev.deepu.fast.app.review.*
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.pulls.PullsTab
import dev.deepu.fast.app.schedules.WorkflowList
import dev.deepu.fast.core.schedules.workflowRuns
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
    mapSaver(
      save = { store: IssuesStore ->
        val filter = store.state.value.filter
        buildMap {
          put("category", filter.category)
          put("search", filter.search)
          put("computer", filter.computer?.value)
          put("project", filter.projectId?.value)
          put("labels", ArrayList(filter.labels))
          put("assignee", filter.assignee)
          put("involvement", filter.involvement)
          put("sort", filter.sort)
          filter.project?.let { put("scope", arrayOf(it.tracker, it.host, it.scope)) }
          store.selection()?.let { (owner, ref) ->
            put("selection", arrayListOf(owner.env.value, owner.gen, ref.projectId.value, ref.scope.tracker,
              ref.scope.host, ref.scope.scope, ref.key, ref.instance))
          }
        }
      },
      restore = { saved ->
        create().apply {
          val scope = (saved["scope"] as? Array<*>)?.let { IssueScope(it[0] as String, it[1] as String, it[2] as String) }
          filter(IssueFilter(saved["category"] as IssueCategory?, scope, saved["search"] as String,
            (saved["computer"] as String?)?.let(::EnvironmentId), (saved["project"] as String?)?.let(::ProjectId),
            (saved["labels"] as List<*>).filterIsInstance<String>().toSet(), saved["assignee"] as String?,
            saved["involvement"] as Involvement, saved["sort"] as IssueSort))
          (saved["selection"] as? List<*>)?.let { values ->
            val owner = Owner(EnvironmentId(values[0] as String), values[1] as Long)
            val tracker = IssueScope(values[3] as String, values[4] as String, values[5] as String)
            restoreSelection(owner, IssueRef(owner.env, ProjectId(values[2] as String), tracker, values[6] as String, values[7] as String?))
          }
        }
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
  onStartAgent: StartAgent? = null,
) {
  DisposableEffect(store) { onDispose { store.exit() } }
  val core = (LocalContext.current.applicationContext as? FastApp)?.core
  val hub = rememberReviewState(store, ReviewPeer.Issues)
  if (core == null || hub.peer == ReviewPeer.Issues) LifecycleStartEffect(store) {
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
  LaunchedEffect(issue) { if (issue != null) hub.peer = ReviewPeer.Issues }
  when {
    core == null || hub.peer == ReviewPeer.Issues -> IssueList(if (core == null) null else hub, store, computers, onOpenThread, modifier, onOpenPull)
    hub.peer == ReviewPeer.Pulls -> Box(modifier) { PullsTab(core, computers, hub, onOpenThread, onStartAgent) }
    else -> {
      val scope = rememberCoroutineScope()
      val workflows = remember(core) { core.workflowRuns(scope) }
      LifecycleStartEffect(workflows) {
        workflows.open()
        onStopOrDispose { workflows.exit() }
      }
      ReviewSurface(ReviewPeer.Workflows, modifier) { WorkflowList(workflows, hub) }
    }
  }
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
  ReviewSurface(ReviewPeer.Issues, modifier) {
    if (view != null) {
      key(view.ref, store.selection()?.first) {
        val uri = LocalUriHandler.current
        IssueDetailScreen(store, view, labels[view.ref.environment], onOpenPull ?: { _, pull ->
          if (pull.url.startsWith("https://")) runCatching { uri.openUri(pull.url) }
        }, onOpenThread)
      }
      return@ReviewSurface
    }
    key(store) {
      val active = filter.copy(computer = filter.computer?.takeIf { it in labels })
      val sources = state.sources.filter { active.computer == null || it.environment == active.computer }
      val hosts = computers.filter { active.computer == null || it.id == active.computer }.map { it.displayConnection() }
      val rows = remember(state.sources, active) { state.rows(active) }
      val loading = state.loading.any { active.computer == null || it == active.computer }
      fun choose(next: IssueFilter) {
        store.filter(next)
        list.requestScrollToItem(0)
      }
      val review = hub ?: remember(store) { ReviewState(ReviewPeer.Issues) }
      ReviewPage(review, store::refresh, switch = hub != null, query = filter.search,
        onQuery = { choose(filter.copy(search = it)) }, filters = {
          IssueFilters(active, state, store, computers, ::choose)
        }) {
      LazyColumn(
        Modifier.fillMaxSize(), state = if (rows.isEmpty() && (!state.hostsLoaded || loading)) rememberLazyListState() else list,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = LocalDockPadding.current + 16.dp),
      ) {
        hosts.forEach { host ->
          val problem = state.problems[host.id]?.takeUnless { host.link == LinkStatus.Connecting }?.words() ?: when (host.link) {
            LinkStatus.NeedsPairing -> "Pair this computer again"
            LinkStatus.Connecting -> "Connecting…"
            LinkStatus.Failed -> "Connection failed"
            LinkStatus.Offline -> "Computer offline"
            LinkStatus.Online -> null
          }
          if (problem != null) item("host:${host.id.value}", "notice") { Notice("${host.label} · $problem") }
        }
        sources.forEach { source ->
          val host = labels[source.environment] ?: "Computer"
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
        itemsIndexed(rows, key = { _, row ->
          val scope = row.entry.ref.scope.canonical
          "${scope.tracker}\u0000${scope.host}\u0000${scope.scope}\u0000${row.entry.ref.instance.orEmpty()}\u0000${row.entry.ref.key.trim().lowercase()}"
        }, contentType = { _, _ -> "issue" }) { index, row ->
          Box(Modifier.groupRow(index == 0, index == rows.lastIndex)) {
            IssueRowContent(row.entry, row.stale, row.online, if (active.computer == null) labels[row.entry.ref.environment] else null) { store.select(row.entry.ref) }
          }
        }
        sources.forEach { source ->
          val host = labels[source.environment] ?: "Computer"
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
}

@Composable
private fun IssueFilters(
  filter: IssueFilter, state: IssuesState, store: IssuesStore, computers: List<EnvironmentModel>,
  choose: (IssueFilter) -> Unit,
) {
  var projects by remember { mutableStateOf(false) }
  var filters by remember { mutableStateOf(false) }
  var scopeDraft by remember { mutableStateOf<IssueFilter?>(null) }
  val scoped = scopeDraft ?: filter
  val pages = remember(state.sources, scoped.computer) {
    state.sources.filter { scoped.computer == null || it.environment == scoped.computer }.map { it.page }
  }
  val shellProjects by store.projects.collectAsStateWithLifecycle(emptyMap())
  val titles = remember(pages, shellProjects, scoped.computer) {
    val names = buildMap<ProjectId, String> {
      for ((env, projects) in shellProjects) {
        if (scoped.computer == null || scoped.computer == env) projects.forEach { put(it.id, it.title) }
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
  val selection = scoped.projectId?.let { titles[it] ?: it.value } ?: scoped.project?.let { "${it.host}/${it.scope}" }
  val count = filter.labels.size + listOfNotNull(filter.assignee, selection, filter.computer).size +
    (if (filter.sort != IssueSort.Updated) 1 else 0) + (if (filter.involvement != Involvement.All) 1 else 0)
  FilterBar(views = { SavedViewsBar(filter, choose) }) {
    ReviewMenu(filter.category?.name ?: "All") { close ->
      (IssueCategory.entries + null).forEach { category ->
        FastMenuItem(category?.name ?: "All", category == filter.category) {
          choose(filter.copy(category = category))
          close()
        }
      }
    }
    FilterPill(if (count == 0) "Filters" else "Filters · $count", count > 0) { filters = true }
  }
  if (filters) IssueFiltersSheet(filter, pages, {
    filters = false
    scopeDraft = null
    choose(it)
  }, { filters = false; scopeDraft = null }, { draft, update ->
    val title = draft.projectId?.let { titles[it] ?: it.value } ?: draft.project?.let { "${it.host}/${it.scope}" }
    GroupedRow(title ?: "Projects and computers", Modifier.semantics { contentDescription = "Filter by project or computer" },
      subtitle = computers.find { it.id == draft.computer }?.label, onClick = { scopeDraft = draft; projects = true })
    if (title != null) FastMenuItem("Clear project filter") { update(draft.copy(project = null, projectId = null)) }
    fun select(next: IssueFilter) {
      scopeDraft = next
      update(next)
    }
    DetailSheet("Project", { projects = false }, projects) {
      val choices = remember(titles) { titles.entries.sortedBy { it.value.lowercase() } }
      val scopes = remember(pages) {
        pages.flatMap { page ->
          page.scopes.values.flatten() + page.entries.map { it.ref.scope }
        }.distinctBy { it.canonical }.sortedBy { it.scope.lowercase() }
      }
      LazyColumn(Modifier.padding(horizontal = Fast.space.gutter)) {
        item("all-computers", "choice") { FastMenuItem("All computers", draft.computer == null) { select(draft.copy(computer = null)) } }
        items(computers, key = { "computer:${it.id.value}" }, contentType = { "choice" }) { host ->
          FastMenuItem(host.label, host.id == draft.computer) { select(draft.copy(computer = host.id, project = null, projectId = null)) }
        }
        item("all-projects", "all-projects") {
          GroupedDivider()
          FastMenuItem("All projects", title == null) {
            select(draft.copy(project = null, projectId = null))
            projects = false
          }
        }
        items(choices, key = { "project:${it.key.value}" }, contentType = { "choice" }) { (id, title) ->
          FastMenuItem(title, id == draft.projectId, leading = { ProjectChip(title) }) {
            select(draft.copy(projectId = id, project = null))
            projects = false
          }
        }
        if (scopes.isNotEmpty()) item("scopes", "divider") { GroupedDivider() }
        items(scopes, key = {
          val scope = it.canonical
          "scope:${scope.tracker}\u0000${scope.host}\u0000${scope.scope}"
        }, contentType = { "choice" }) { scope ->
          FastMenuItem("${scope.host}/${scope.scope}", draft.project?.canonical == scope.canonical,
            leading = { ProjectChip(scope.scope.substringAfterLast('/')) }) {
            select(draft.copy(project = scope, projectId = null))
            projects = false
          }
        }
      }
    }
  })
}

@Composable
@NonRestartableComposable
internal fun Choice(text: String, active: Boolean, click: () -> Unit) {
  Pressable(click, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { selected = active }) {
    Txt(text, Fast.type.labelMedium, if (active) Fast.colors.primaryForeground else Fast.colors.foreground,
      Modifier.background(if (active) Fast.colors.primary else Fast.colors.choice, CircleShape).padding(horizontal = 10.dp, vertical = 8.dp))
  }
}

@Composable
@NonRestartableComposable
internal fun IssueField(value: String, label: String, modifier: Modifier = Modifier, lines: Int = 1, update: (String) -> Unit) {
  ValueField(
    value, update, modifier.heightIn(min = 48.dp)
      .background(Fast.colors.choice, Fast.radius.fieldShape)
      .border(Fast.size.hairline, Fast.colors.border, Fast.radius.fieldShape)
      .padding(12.dp).semantics { contentDescription = label },
    textStyle = Fast.type.body.copy(color = Fast.colors.foreground), maxLines = lines,
    cursorBrush = SolidColor(Fast.colors.primaryText),
    decorator = { inner ->
      Box {
        if (value.isEmpty()) Txt(label, Fast.type.body, Fast.colors.foregroundMuted)
        inner()
      }
    },
  )
}

@Composable
@NonRestartableComposable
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
@NonRestartableComposable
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
