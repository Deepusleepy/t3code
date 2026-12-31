package dev.deepu.fast.app.pulls

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core

@Composable
fun rememberPullsStore(core: T3Core, diffTransport: PullRequestDiffTransport? = null): PullRequestsStore {
  val scope = rememberCoroutineScope()
  val store = remember(core, diffTransport) { core.pullRequests(scope, diffTransport) }
  DisposableEffect(store) { onDispose(store::close) }
  return store
}

@Composable
fun PullsScreen(
  store: PullRequestsStore,
  computers: List<EnvironmentModel>,
  modifier: Modifier = Modifier,
  links: List<ThreadPullRequestLink> = emptyList(),
  threadTitle: (ThreadRef) -> String? = { null },
  comments: ThreadComments? = null,
  onOpenThread: (EnvironmentId, ThreadId) -> Unit,
) {
  LifecycleStartEffect(store) {
    store.open()
    onStopOrDispose { store.exit() }
  }
  key(store) {
    val state by store.state.collectAsState()
    val labels = remember(computers) { computers.associate { it.id to it.label } }
    var computer by remember { mutableStateOf<EnvironmentId?>(null) }
    val scope = computer?.takeIf { it in labels }
    var filter by remember { mutableStateOf(Filter.Open) }
    var search by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val snapshots = remember(state.sources) { mutableStateMapOf<PullRequestRef, CheckSummary>() }
    val view = state.selected
    Column(modifier.fillMaxSize().background(Fast.colors.screen).imePadding()) {
      if (view != null) {
        key(view.ref) {
          view.detail?.checks?.let { checks ->
            val summary = remember(checks) { checks.summary }
            SideEffect { snapshots[view.ref] = summary }
          }
          PullsDetail(store, view, labels[view.ref.environment], comments, onOpenThread)
        }
        return@Column
      }
      var choosing by remember { mutableStateOf(false) }
      Box {
        AppBar("Pull requests", labels[scope] ?: "All computers", null, onTitle = { choosing = true }) {
          IconButton(Glyphs.Refresh, "Refresh pull requests", store::refresh)
        }
        FastMenu(choosing, { choosing = false }) {
          fun choose(id: EnvironmentId?) {
            computer = id
            choosing = false
            list.requestScrollToItem(0)
          }
          FastMenuItem("All computers", scope == null) { choose(null) }
          computers.forEach { host ->
            FastMenuItem(host.label, scope == host.id, leading = { ProjectChip(host.label) }) { choose(host.id) }
          }
        }
      }
      Search(search) {
        search = it.take(200)
        list.requestScrollToItem(0)
      }
      PillRow {
        Filter.entries.forEach { option ->
          Pill(option.label, option == filter, compact = true) {
            filter = option
            list.requestScrollToItem(0)
          }
        }
      }
      val rows = remember(state.sources, filter, links, scope) {
        state.rows(PullRequestFilter(filter.state, computer = scope), links)
          .filter { filter.exact == null || filter.exact == it.entry.state }
      }
      val matches = remember(rows, search) {
        val query = search.trim()
        if (query.isEmpty()) rows else rows.filter { it.entry.matches(query) }
      }
      val sources = state.sources.filter { scope == null || it.environment == scope }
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
            host.link != LinkStatus.Online -> "Computer offline"
            source?.stale == true -> "Refresh to load the latest changes"
            else -> null
          }
          if (issue != null) item { Banner("${host.label} · $issue") }
          source?.page?.errors?.let { errors ->
            items(errors) { error ->
              Banner("${host.label} · ${source.projects[error.projectId] ?: error.projectId.value} · ${error.message}")
            }
          }
        }
        if (loading) item { SteppedShimmer("Loading pull requests…", Fast.type.footnote) }
        if (matches.isEmpty() && !loading && (hosts.isEmpty() || sources.any { it.online && !it.stale && it.page.errors.isEmpty() })) {
          item {
            when {
              hosts.isEmpty() -> EmptyState("No computers", "Pair a computer to see pull requests.", Modifier.fillMaxWidth())
              search.isNotBlank() || rows.isEmpty() && sources.any { it.page.entries.isNotEmpty() } ->
                EmptyState("No matches", "Try another filter or search.", Modifier.fillMaxWidth())
              else -> EmptyState("No pull requests", "Refresh to check for new pull requests.", Modifier.fillMaxWidth())
            }
          }
        }
        items(matches, key = { "${it.entry.key.repositoryKey}#${it.entry.key.number}" }) { row ->
          val host = row.sources.map { it.environment }.distinct().joinToString(" · ") { labels[it] ?: it.value }
          GroupedCard {
            PullHeader(row.entry, host, snapshots[row.entry.ref], row.stale, Modifier.tap(row.online) { store.select(row.entry.ref) })
            row.linkedThreads.forEach { ref ->
              GroupedDivider()
              ThreadLink(ref, threadTitle(ref), onOpenThread)
            }
          }
        }
        sources.forEach { source ->
          if (source.page.hasMore && source.online && !source.stale) item {
            val label = if (sources.size == 1) "Load more" else "Load more · ${labels[source.environment] ?: source.environment.value}"
            FastButton(label, ButtonTone.Secondary, { store.more(source.environment) }, Modifier.fillMaxWidth(), source.environment !in state.loading)
          } else if (source.page.truncated && !source.page.hasMore) item {
            Banner("${labels[source.environment]} · Some pull requests aren’t shown.")
          }
        }
      }
    }
  }
}

@Composable
private fun Search(value: String, update: (String) -> Unit) {
  val label = "Search pull requests"
  Row(
    Modifier.padding(horizontal = Fast.space.gutter, vertical = 8.dp).fillMaxWidth()
      .background(Fast.colors.groupedCard, Fast.radius.fieldShape).heightIn(min = Fast.size.touch).padding(start = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Glyphs.Search, Fast.colors.iconMuted, Fast.size.iconSmall)
    BasicTextField(
      value, update, Modifier.weight(1f).padding(12.dp).semantics { contentDescription = label },
      textStyle = Fast.type.body.copy(color = Fast.colors.foreground), singleLine = true, cursorBrush = SolidColor(Fast.colors.primaryText),
      decorationBox = { inner ->
        Box {
          if (value.isEmpty()) Txt(label, Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
          inner()
        }
      },
    )
    if (value.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", { update("") })
  }
}

@Composable
internal fun PillRow(content: @Composable RowScope.() -> Unit) {
  Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter),
    horizontalArrangement = Arrangement.spacedBy(6.dp), content = content,
  )
}

@Composable
internal fun Pill(text: String, active: Boolean, compact: Boolean = false, press: () -> Unit) {
  Pressable(press, Modifier.heightIn(min = Fast.size.touch).semantics { selected = active }) {
    Txt(text, if (compact) Fast.type.labelMedium else Fast.type.footnoteMedium, if (active) Fast.colors.primaryForeground else Fast.colors.foreground,
      Modifier.background(if (active) Fast.colors.primary else Fast.colors.groupedCard, CircleShape).padding(horizontal = if (compact) 9.dp else 14.dp, vertical = 8.dp))
  }
}

@Composable
internal fun Banner(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.warningForeground,
    Modifier.fillMaxWidth().background(Fast.colors.statusAmber.copy(alpha = 0.12f), Fast.radius.fieldShape).padding(12.dp))
}

@Composable
internal fun ThreadLink(ref: ThreadRef, title: String?, open: (EnvironmentId, ThreadId) -> Unit) {
  GroupedRow(title?.takeIf { it.isNotBlank() } ?: "Linked thread · ${ref.threadId.value}",
    leading = { Icon(Glyphs.Message, Fast.colors.primaryText, Fast.size.iconSmall) },
    onClick = { open(ref.environmentId, ref.threadId) })
}

@Composable
internal fun Badge(text: String, color: Color) {
  Row(Modifier.background(color.copy(alpha = 0.12f), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
    Dot(color, 6.dp)
    Txt(text, Fast.type.captionMedium, Fast.colors.foreground)
  }
}

@Composable
internal fun PullHeader(entry: PullRequestEntry, host: String, summary: CheckSummary?, stale: Boolean, modifier: Modifier = Modifier) {
  val colors = Fast.colors
  val tint = when (entry.state) {
    PullRequestState.Open -> colors.statusEmerald
    PullRequestState.Merged -> colors.statusIndigo
    PullRequestState.Draft -> colors.iconMuted
    PullRequestState.Closed -> colors.statusRose
  }
  Column(modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      ProjectChip(entry.ref.key.repository.substringAfterLast('/'))
      Txt(if (entry.key.host == "github.com") entry.ref.key.repository else entry.key.repositoryKey, Fast.type.labelMedium, colors.foregroundMuted, Modifier.weight(1f), maxLines = 2)
      Txt("#${entry.key.number}", Fast.type.labelTnum, colors.foregroundMuted)
    }
    Txt(entry.title, Fast.type.bodyBold, colors.foreground)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Badge(entry.state.name, tint)
      when (if (summary == null) entry.checksState else summary.state) {
        ChecksState.Passing -> Badge("Passing", colors.statusEmerald)
        ChecksState.Failing -> Badge("Failing", colors.statusRose)
        ChecksState.Pending -> Badge("Pending", colors.statusAmber)
        null -> Unit
      }
      if ((summary?.actionRequired ?: 0) > 0) Badge("Workflow approvals required", colors.statusAmber)
      if (stale) Badge("Out of date", colors.statusAmber)
    }
    Txt(listOfNotNull(host, entry.author?.let { "@${it.login}" }).joinToString(" · "), Fast.type.label, colors.foregroundMuted, maxLines = 2)
  }
}
