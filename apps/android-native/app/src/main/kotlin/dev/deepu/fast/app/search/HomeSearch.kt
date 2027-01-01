package dev.deepu.fast.app.search

import dev.deepu.fast.app.ui.floatingControl
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.selected
import dev.deepu.fast.app.home.HomePrefs
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.core.present.HomeOrganization
import dev.deepu.fast.core.present.LogicalProjectScope
import dev.deepu.fast.core.present.ProjectGroupingMode
import dev.deepu.fast.core.present.ProjectRef
import dev.deepu.fast.core.present.withGroupingMode
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.search.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@Stable
class HomeSearch(host: EnvironmentId? = null, project: String? = null) {
  internal var homeScope: RecomposeScope? = null
  var computer by mutableStateOf(host)
  var projectKey by mutableStateOf(project)

  fun reset() {
    computer = null
    projectKey = null
  }

  var open by mutableStateOf(false)
  var filters by mutableStateOf(false)
  var query by mutableStateOf("")
  var recent by mutableStateOf(emptyList<String>())
  val results = LazyListState()

  fun rememberQuery() {
    recent = recentSearches(recent, query)
  }

  fun close() {
    open = false
    query = ""
  }
}

@Composable
fun rememberHomeSearch() = rememberSaveable(
  saver = listSaver<HomeSearch, String>(
    save = { listOf(it.computer?.value.orEmpty(), it.projectKey.orEmpty()) },
    restore = { HomeSearch(it[0].takeIf(String::isNotEmpty)?.let(::EnvironmentId), it[1].takeIf(String::isNotEmpty)) },
  ),
) { HomeSearch() }.also { it.homeScope = currentRecomposeScope }

@Composable
fun FilterButton(search: HomeSearch) {
  Box {
    IconButton(Glyphs.Filters, "Filter chats", onClick = { search.filters = true })
    if (search.computer != null || search.projectKey != null) Dot(Fast.colors.primaryText, Fast.space.unit * 2, Modifier.align(Alignment.TopEnd).padding(Fast.space.unit))
  }
}

@Composable
fun SearchHeader(search: HomeSearch, shown: Boolean) {
  val focus = remember { FocusRequester() }
  val manager = LocalFocusManager.current
  val theme = Fast.theme
  BackHandler(enabled = shown) { search.close() }
  Row(
    Modifier.fillMaxWidth().padding(
      top = maxOf(WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), theme.size.appBarMinTopPad),
      bottom = theme.size.appBarBottomPad, start = theme.space.gutter, end = theme.space.unit,
    ).height(theme.size.appBarHeight),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    BasicTextField(
      value = search.query,
      onValueChange = { search.results.requestScrollToItem(0); search.query = it.take(200) },
      singleLine = true,
      textStyle = theme.type.body.copy(color = theme.colors.foreground),
      cursorBrush = SolidColor(theme.colors.primaryText),
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
      keyboardActions = KeyboardActions(onSearch = { search.rememberQuery(); manager.clearFocus() }),
      modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search chats" },
      decorationBox = { inner ->
        Box(Modifier.fillMaxWidth().background(theme.colors.groupedCard, theme.radius.fieldShape).padding(theme.space.unit * 3)) {
          if (search.query.isEmpty()) Txt("Search chats", theme.type.body, theme.colors.foregroundMuted, maxLines = 1)
          inner()
        }
      },
    )
    FilterButton(search)
    IconButton(Glyphs.Close, if (search.query.isEmpty()) "Close search" else "Clear search", onClick = {
      if (search.query.isEmpty()) search.close() else { search.query = ""; focus.requestFocus() }
    })
  }
  LaunchedEffect(search) { if (shown) focus.requestFocus() }
}

@Composable
fun ActiveFilters(search: HomeSearch, hosts: List<EnvironmentModel>, home: HomeOrganization) {
  val id = search.computer
  val project = search.projectKey
  if (id == null && project == null) return
  Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    hosts.firstOrNull { it.id == id }?.let { Pill(it.label) { search.computer = null } }
    if (project != null) Pill(home.selectedScope?.displayName(home.mode) ?: "Loading project") { search.projectKey = null }
  }
}

@Composable
private fun Pill(label: String, clear: () -> Unit) {
  Pressable(clear, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).floatingControl(), label = "Remove $label filter") {
    Row(Modifier.padding(horizontal = Fast.space.cardPad), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Fast.space.unit)) {
      Txt(label, Fast.type.labelMedium, Fast.colors.secondaryForeground, maxLines = 1)
      Icon(Glyphs.Close, Fast.colors.icon, Fast.size.iconTiny)
    }
  }
}

internal fun LogicalProjectScope.displayName(mode: ProjectGroupingMode): String {
  if (representative.isScratch) return title
  val detail = when (mode) {
    ProjectGroupingMode.Repository -> null
    ProjectGroupingMode.RepositoryPath -> representative.relativeFolder
    ProjectGroupingMode.Separate -> representative.workspacePath ?: representative.ref.projectId.value
  }
  return if (detail.isNullOrBlank() || detail == title) title else "$title · $detail"
}

@Composable
internal fun Filters(search: HomeSearch, hosts: List<EnvironmentModel>, home: HomeOrganization, prefs: HomePrefs) {
  val deadline = home.nextReturnAtMs
  if (deadline != null) LaunchedEffect(deadline) {
    while (true) {
      val remaining = deadline - System.currentTimeMillis()
      if (remaining <= 0) break
      delay(remaining)
    }
    search.homeScope?.invalidate()
  }
  val enabled = remember(hosts, home.visibility.disabledEnvironmentIds) { hosts.filter { home.visibility.includes(it.id) } }
  FastSheet(search.filters, { search.filters = false }) {
    val folders = prefs.options.foldersMode
    Row(Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter), verticalAlignment = Alignment.CenterVertically) {
      Txt("Filter chats", Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
      Pressable({ search.reset(); search.filters = false }, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Txt("Reset", Fast.type.labelMedium, Fast.colors.primaryText)
      }
    }
    LazyColumn(Modifier.weight(1f, fill = false).padding(horizontal = Fast.space.gutter)) {
      item(key = "computer-header", contentType = "computer-header") {
        Row(Modifier.fillMaxWidth().clip(Fast.radius.buttonShape).background(Fast.colors.groupedCard)) {
          Option("Flat", !folders, Modifier.weight(1f)) { prefs.folders(false) }
          Option("Folders", folders, Modifier.weight(1f)) { prefs.folders(true) }
        }
        DividerHeader("Computer")
        Option("All computers", search.computer == null) { search.computer = null }
      }
      items(enabled, key = { "host:${it.id.value}" }, contentType = { "host" }) { host ->
        Option(host.label, search.computer == host.id) { search.computer = host.id }
      }
      item(key = "project-header", contentType = "project-header") {
        DividerHeader("Group projects by")
        Row(Modifier.fillMaxWidth().clip(Fast.radius.buttonShape).background(Fast.colors.groupedCard)) {
          for (mode in ProjectGroupingMode.entries) {
            val label = when (mode) {
              ProjectGroupingMode.Repository -> "Repository"
              ProjectGroupingMode.RepositoryPath -> "Subfolder"
              ProjectGroupingMode.Separate -> "Checkout"
            }
            val checked = home.mode == mode
            Box(
              Modifier.weight(1f).clip(Fast.radius.buttonShape)
                .background(if (checked) Fast.colors.primary else Fast.colors.groupedCard)
                .semantics { selected = checked }.tap {
                  if (!checked) {
                    search.projectKey = null
                    prefs.collapsed(prefs.options.collapsedFolderKeys.withGroupingMode(mode))
                  }
                }.heightIn(min = 48.dp),
              contentAlignment = Alignment.Center,
            ) {
              Txt(label, Fast.type.labelMedium, if (checked) Fast.colors.primaryForeground else Fast.colors.foreground, maxLines = 1)
            }
          }
        }
        DividerHeader("Project")
        Option("All projects", search.projectKey == null) { search.projectKey = null }
      }
      items(home.picker, key = { "project:${it.key}" }, contentType = { "project" }) { project ->
        val computers = project.members.map { it.environmentId }.distinct()
        val single = computers.singleOrNull()
        val label = enabled.firstOrNull { it.id == single }?.label
        val title = project.displayName(home.mode)
        val name = when {
          computers.size > 1 -> "$title · ${computers.size} computers"
          search.computer == null && label != null -> "$title · $label"
          else -> title
        }
        Option(name, home.selectedScope?.key == project.key, project = project.title) {
          if (enabled.size == 1 && project.representative.canonicalKey == null) search.computer = single
          search.projectKey = project.key
          search.filters = false
        }
      }
    }
    FastButton("Done", ButtonTone.Primary, { search.filters = false }, Modifier.fillMaxWidth().padding(Fast.space.gutter))
  }
}

@Composable
private fun Option(name: String, checked: Boolean, modifier: Modifier = Modifier, project: String? = null, select: () -> Unit) {
  Row(
    modifier.fillMaxWidth().clip(Fast.radius.buttonShape).semantics { selected = checked }.tap(onClick = select)
      .heightIn(min = 48.dp).padding(horizontal = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    if (project != null) ProjectChip(project)
    Txt(name, Fast.type.body, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
    if (checked) Icon(Glyphs.Check, Fast.colors.primaryText, Fast.size.iconStatus)
  }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun T3Core.projectSearch(query: String, hosts: List<EnvironmentModel>, members: Set<ProjectRef>?): Flow<SearchProgress> {
  if (members == null) return search(query, SearchScope(), hosts)
  if (query.length !in 2..200) return flowOf(SearchProgress())
  val ids = members.groupBy({ it.environmentId }, { it.projectId })
  val permits = Semaphore(3)
  val pages = hosts.mapNotNull { host ->
    val projects = ids[host.id] ?: return@mapNotNull null
    val shell = shell(host.id)
    val offline = SearchPage(SearchHost(host.id, host.label, null), null)
    if (shell == null || host.link != LinkStatus.Online) return@mapNotNull flowOf(offline)
    shell.map { it.confirmedSession }.distinctUntilChanged().transformLatest<SessionIdentity?, SearchPage?> { session ->
      if (session == null) {
        emit(offline)
        return@transformLatest
      }
      emit(null)
      delay(240)
      val result = permits.withPermit {
        val tools = tools(host.id)
        try {
          if (tools.identity !== session) return@withPermit null
          val response = tools.searchThreads(query, projectIds = projects, environmentLabel = host.label)
          if (response !is ToolResult.Ok || response.session !== session || shell.value.confirmedSession !== session) return@withPermit null
          response.value.copy(
            matches = response.value.matches.filter { it.projectId in projects },
            threads = response.value.threads.filter { it.projectId in projects },
          )
        } finally {
          tools.close()
        }
      }
      emit(SearchPage(SearchHost(host.id, host.label, session), result))
    }
  }
  if (pages.isEmpty()) return flowOf(SearchProgress())
  return combine(pages) { SearchProgress(it.filterNotNull(), it.count { page -> page == null }) }
}

@Composable
fun SearchResults(
  core: T3Core,
  search: HomeSearch,
  list: ThreadListModel,
  hosts: List<EnvironmentModel>,
  home: HomeOrganization,
  onOpen: (ThreadRef, ThreadAnchor?) -> Unit,
) {
  val query = search.query.trim()
  val members = home.selectedScope?.members
  val theme = Fast.theme
  val eligible = remember(hosts, home) { hosts.filter { home.includes(it.id) } }
  val flow = remember(core, query, members, eligible) { core.projectSearch(query, eligible, members) }
  val progress by key(flow) { flow.collectAsStateWithLifecycle(SearchProgress(pending = if (query.length >= 2) 1 else 0)) }
  val terms = remember(query) { SearchTerms(query) }
  val hits by key(flow) {
    produceState<List<SearchHit>?>(null, home, progress) {
      val pages = progress.pages
      value = withContext(Dispatchers.Default) {
        terms.matches(SearchScope(), list.searchableRows.filter(home::includes), eligible.associate { it.id to it.label }, pages) {
          core.shell(it)?.value?.state
        }.filter { home.visibility.includes(it.ref) }
      }
    }
  }
  val matches = hits.orEmpty()
  val missing = progress.pages.count { it.result == null }
  val status = when {
    query.isEmpty() -> null
    query.length < 2 -> "Local matches · Type another character to search messages"
    progress.pending > 0 -> "Searching computers…"
    missing > 0 && missing == progress.pages.size -> "Local matches only · Message search unavailable"
    missing > 0 -> "Partial results · $missing unavailable"
    else -> null
  }
  LazyColumn(Modifier.fillMaxSize().imePadding().navigationBarsPadding(), state = search.results, contentPadding = PaddingValues(theme.space.gutter), verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    if (query.isEmpty()) {
      if (search.recent.isNotEmpty()) {
        item {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Txt("Recent searches", theme.type.bodyMedium, theme.colors.foreground, Modifier.weight(1f))
            Pressable({ search.recent = emptyList() }, Modifier.heightIn(min = theme.size.touch)) { Txt("Clear", theme.type.labelMedium, theme.colors.primaryText) }
          }
        }
        items(search.recent) { term ->
          Txt(term, theme.type.body, theme.colors.foreground, Modifier.fillMaxWidth().tap { search.query = term }.padding(vertical = theme.space.rowPadV))
        }
      }
    } else {
      if (status != null) item { Txt(status, theme.type.label, theme.colors.foregroundMuted) }
      if (hits != null && matches.isEmpty() && progress.pending == 0) item { Txt("No matches", theme.type.body, theme.colors.foregroundMuted) }
      items(matches, key = { "${it.ref.environmentId.value.length}:${it.ref.environmentId.value}${it.ref.threadId.value}" }) { hit ->
        Column(Modifier.fillMaxWidth().tap {
          search.rememberQuery()
          onOpen(hit.ref, hit.message?.let { ThreadAnchor.Message(it) })
        }.padding(vertical = theme.space.rowPadV), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
          Highlight(hit.title, terms, theme.type.bodyMedium, 2)
          Highlight(listOf(hit.project, hit.computer).filter(String::isNotBlank).joinToString(" · "), terms, theme.type.label, 1)
          hit.snippet?.let { Highlight(it, terms, theme.type.footnoteMedium, 3) }
        }
      }
    }
  }
}

@Composable
private fun Highlight(text: String, terms: SearchTerms, style: TextStyle, lines: Int) {
  val colors = Fast.colors
  val marked = remember(text, terms, colors) {
    buildAnnotatedString {
      append(text)
      for (range in terms.highlights(text)) addStyle(SpanStyle(background = colors.primaryText.copy(alpha = 0.22f)), range.first, range.last + 1)
    }
  }
  BasicText(marked, style = style.copy(color = if (lines == 2) colors.foreground else colors.foregroundMuted), maxLines = lines, overflow = TextOverflow.Ellipsis)
}
