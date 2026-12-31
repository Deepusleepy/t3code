package dev.deepu.fast.app.search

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
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.search.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Stable
class HomeSearch(initial: SearchScope) {
  var scope by mutableStateOf(initial)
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
    save = { listOfNotNull(it.scope.computer?.value, it.scope.project?.value) },
    restore = { HomeSearch(SearchScope(it.getOrNull(0)?.let(::EnvironmentId), it.getOrNull(1)?.let(::ProjectId))) },
  ),
) { HomeSearch(SearchScope()) }

@Composable
fun FilterButton(search: HomeSearch) {
  Box {
    IconButton(Glyphs.Filters, "Filter chats", onClick = { search.filters = true })
    if (search.scope.computer != null) Dot(Fast.colors.primaryText, Fast.space.unit * 2, Modifier.align(Alignment.TopEnd).padding(Fast.space.unit))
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
fun ActiveFilters(search: HomeSearch, core: T3Core, environments: List<EnvironmentModel>, list: ThreadListModel) {
  val id = search.scope.computer ?: return
  val host = environments.firstOrNull { it.id == id }
  val project = search.scope.project
  val name = remember(list, id, project) { project?.let { core.shell(id)?.value?.state?.projects?.get(it.value)?.title } }
  Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter, vertical = Fast.space.unit), horizontalArrangement = Arrangement.spacedBy(Fast.space.unit * 2)) {
    Pill(host?.label ?: "Unavailable computer") { search.scope = SearchScope() }
    if (project != null) Pill(name ?: "Unavailable project") { search.scope = SearchScope(id) }
  }
}

@Composable
private fun Pill(label: String, clear: () -> Unit) {
  Pressable(clear, Modifier.clip(CircleShape).background(Fast.colors.secondary).heightIn(min = Fast.size.touch), label = "Remove $label filter") {
    Row(Modifier.padding(horizontal = Fast.space.cardPad), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Fast.space.unit)) {
      Txt(label, Fast.type.labelMedium, Fast.colors.secondaryForeground, maxLines = 1)
      Icon(Glyphs.Close, Fast.colors.icon, Fast.size.iconTiny)
    }
  }
}

@Composable
fun Filters(search: HomeSearch, core: T3Core, environments: List<EnvironmentModel>) {
  val scope = search.scope
  Sheet(onClose = { search.filters = false }) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Txt("Computer", Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
      Pressable({ search.scope = SearchScope(); search.filters = false }, Modifier.heightIn(min = Fast.size.touch)) {
        Txt("Reset", Fast.type.labelMedium, Fast.colors.primaryText)
      }
    }
    for (host in environments) {
      Option(host.label, scope.computer == host.id) { search.scope = SearchScope(host.id) }
    }
    Txt("Project", Fast.type.bodyMedium, Fast.colors.foreground)
    for (host in environments.filter { scope.includes(it.id) }) key(host.id) {
      val catalog = core.shell(host.id)?.let { shell ->
        remember(shell) { shell.map { it.state?.projects }.distinctUntilChanged() }
          .collectAsStateWithLifecycle(shell.value.state?.projects).value
      }
      val projects = remember(catalog) {
        catalog?.toMap()?.values?.filterNot { it.archivedAt.isPresent }?.sortedBy { it.title.lowercase() }.orEmpty()
      }
      for (project in projects) {
        val name = if (scope.computer == null) "${project.title} · ${host.label}" else project.title
        Option(name, scope.project == project.id && scope.computer == host.id) {
          search.scope = SearchScope(host.id, project.id)
          search.filters = false
        }
      }
    }
    FastButton("Done", ButtonTone.Primary, { search.filters = false }, Modifier.fillMaxWidth())
  }
}

@Composable
private fun Option(name: String, selected: Boolean, select: () -> Unit) {
  Row(Modifier.fillMaxWidth().tap(onClick = select).heightIn(min = Fast.size.touch), verticalAlignment = Alignment.CenterVertically) {
    Txt(name, Fast.type.body, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
    if (selected) Icon(Glyphs.Check, Fast.colors.primaryText, Fast.size.iconStatus)
  }
}

@Composable
fun SearchResults(
  core: T3Core,
  search: HomeSearch,
  list: ThreadListModel,
  hosts: List<EnvironmentModel>,
  onOpen: (ThreadRef, ThreadAnchor?) -> Unit,
) {
  val query = search.query.trim()
  val scope = search.scope
  val theme = Fast.theme
  val flow = remember(core, query, scope, hosts) { core.search(query, scope, hosts) }
  val progress by key(flow) { flow.collectAsStateWithLifecycle(SearchProgress(pending = if (query.length >= 2) 1 else 0)) }
  val terms = remember(query) { SearchTerms(query) }
  val hits by key(flow) {
    produceState<List<SearchHit>?>(null, list, progress) {
      val pages = progress.pages
      value = withContext(Dispatchers.Default) {
        terms.matches(scope, list.searchableRows, hosts.associate { it.id to it.label }, pages) { core.shell(it)?.value?.state }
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
