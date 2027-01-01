package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.settings.DetailSheet
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.app.views.SavedViewsBar
import dev.deepu.fast.app.review.*
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PullsTab(core: T3Core, computers: List<EnvironmentModel>, hub: ReviewState, open: (ThreadRef) -> Unit,
  onStartAgent: StartAgent? = null,
) {
  val store = rememberPullsStore(core)
  val destination = LocalDestination.current
  val pull = destination?.target as? DeepLink.PullRequest
  if (pull != null) LaunchedEffect(pull, store) {
    val key = PullRequestKey(pull.host ?: "github.com", pull.repository, pull.number)
    store.select(PullRequestRef(pull.environment, pull.project, key))
    destination.consume()
  }
  val links = computers.flatMap { computer ->
    key(computer.id) {
      val shell = core.shell(computer.id)?.collectAsStateWithLifecycle()?.value?.state
      val rows = shell?.threads
      val cache = remember(core, computer.id) { ThreadLinkCache() }
      val local by produceState(emptyList<ThreadPullRequestLink>(), rows, cache) {
        value = withContext(Dispatchers.Default) {
          val raw = buildMap {
            rows?.forEach { row ->
              val links = row.pullRequests
              if (links != null && !row.archivedAt.isPresent && !row.deletedAt.isPresent && row.lineage.listed) {
                put(ThreadRef(computer.id, row.id), links)
              }
            }
          }
          cache.links(raw)
        }
      }
      local
    }
  }
  val comments = remember(store) {
    ThreadComments { ref, id, cursor ->
      val (page, next) = store.comments(ref, id, cursor)
      CommentPage(page, next)
    }
  }
  PullsScreen(store, computers, links = links, threadTitle = core::threadTitle, comments = comments, hub = hub, onStartAgent = onStartAgent) { env, id -> open(ThreadRef(env, id)) }
}

private class ThreadLinkCache {
  private var previous = emptyMap<ThreadRef, Pair<String, List<ThreadPullRequestLink>>>()

  @Synchronized
  fun links(rows: Map<ThreadRef, String>): List<ThreadPullRequestLink> {
    previous = rows.mapValues { (ref, raw) ->
      previous[ref]?.takeIf { it.first == raw } ?: (raw to try {
        PullRequestCodec.threadLinks(ref, raw)
      } catch (_: WireFault) {
        emptyList()
      })
    }
    return previous.values.flatMap { it.second }
  }
}

internal class PullsModel : ViewModel() {
  private var core: T3Core? = null
  private var transport: PullRequestDiffTransport? = null
  private var current: PullRequestsStore? = null

  fun store(client: T3Core, diff: PullRequestDiffTransport?): PullRequestsStore {
    if (client !== core || diff !== transport) {
      current?.close()
      core = client
      transport = diff
      current = client.pullRequests(viewModelScope, diff)
    }
    return checkNotNull(current)
  }

  override fun onCleared() { current?.close() }
}

@Composable
fun rememberPullsStore(
  core: T3Core,
  diffTransport: PullRequestDiffTransport? = null,
  storeKey: String? = null,
): PullRequestsStore {
  val owner = LocalView.current.findViewTreeViewModelStoreOwner()
  if (owner == null) {
    val scope = rememberCoroutineScope()
    val store = remember(core, diffTransport, storeKey) { core.pullRequests(scope, diffTransport) }
    DisposableEffect(store) { onDispose { store.close() } }
    return store
  }
  return remember(owner, core, diffTransport, storeKey) {
    val models = ViewModelProvider(owner)
    val model = if (storeKey == null) models[PullsModel::class.java] else models[storeKey, PullsModel::class.java]
    model.store(core, diffTransport)
  }
}

private data class Observation(val state: PullRequestState, val checks: CheckSummary)

private fun PullRequestSource.reconcile(observations: Map<PullRequestKey, Observation>): PullRequestSource {
  if (observations.isEmpty()) return this
  val entries = page.entries.map { entry ->
    val state = observations[entry.key]?.state
    if (entry.open && (state == PullRequestState.Merged || state == PullRequestState.Closed)) entry.copy(state = state) else entry
  }
  return copy(page = page.copy(entries = entries))
}

@Composable
internal fun PullsScreen(
  store: PullRequestsStore,
  computers: List<EnvironmentModel>,
  modifier: Modifier = Modifier,
  links: List<ThreadPullRequestLink> = emptyList(),
  threadTitle: (ThreadRef) -> String? = { null },
  comments: ThreadComments? = null,
  hub: ReviewState = remember(store) { ReviewState(ReviewPeer.Pulls) },
  onStartAgent: StartAgent? = null,
  onOpenThread: (EnvironmentId, ThreadId) -> Unit,
) {
  LifecycleStartEffect(store) {
    store.open()
    onStopOrDispose { store.pause() }
  }
  key(store) {
    val state by store.state.collectAsStateWithLifecycle()
    val labels = remember(computers) { computers.associate { it.id to it.label } }
    val options = state.search
    val scope = options.computer?.takeIf { it in labels }
    val repository = options.repository
    val filter = options.status
    val search = options.text
    val lookup = remember(search) { pullLookup(search) }
    var filtering by remember { mutableStateOf(false) }
    val list = hub.current.scroll
    val snapshots = remember(state.sources) { mutableStateMapOf<PullRequestKey, Observation>() }
    val view = state.selected
    ReviewSurface(ReviewPeer.Pulls, modifier) {
      if (view != null) {
        key(view.ref) {
          view.detail?.let { detail ->
            val observed = remember(detail) { Observation(detail.entry.state, detail.checks.summary) }
            SideEffect {
              if (snapshots[detail.entry.key] != observed) snapshots[detail.entry.key] = observed
            }
          }
          PullsDetail(store, view, labels[view.ref.environment], comments, onStartAgent, onOpenThread)
        }
        return@ReviewSurface
      }
      val sources = remember(state.sources, scope) { state.sources.filter { scope == null || it.environment == scope } }
      fun chooseRepository(value: String?) {
        store.search(options.copy(repository = value))
        list.requestScrollToItem(0)
      }
      if (filtering) PullFiltersSheet(options, { filtering = false }, scopes = {
        PillRow {
        ReviewMenu(labels[scope] ?: "All computers") { close ->
          fun choose(id: EnvironmentId?) {
            store.search(options.copy(computer = id))
            list.requestScrollToItem(0)
            close()
          }
          FastMenuItem("All computers", scope == null) { choose(null) }
          computers.forEach { host -> FastMenuItem(host.label, scope == host.id) { choose(host.id) } }
        }
        RepositoryScope(sources, repository, ::chooseRepository)
        ReviewMenu(hub.sort.name) { close ->
          PullsSort.entries.forEach { sort ->
            FastMenuItem(sort.name, sort == hub.sort) {
              hub.current.update { hub.sort = sort }
              close()
            }
          }
        }
        }
        if (repository != null) GroupedRow(repository, trailing = {
          IconButton(Glyphs.Close, "Clear repository filter", { chooseRepository(null) })
        })
      }) {
        store.search(options.copy(filters = it, status = if (it.drafts && filter.exact != null) PullStatus.Open else filter))
        filtering = false
        list.requestScrollToItem(0)
      }
      val observations = snapshots.toMap()
      val reconciled = remember(sources, observations) { sources.map { it.reconcile(observations) } }
      val rows = remember(reconciled, filter, links, repository, scope, options.filters, lookup, hub.sort) {
        val scopedLinks = if (scope == null) links else links.filter { it.thread.environmentId == scope }
        PullRequestAggregator.rows(reconciled, PullRequestFilter(if (lookup != null) PullsFilter.All else filter.state, repository = repository, sort = hub.sort), scopedLinks, options.filters)
          .filter { lookup != null || filter.exact == null || filter.exact == it.entry.state }
      }
      val matches = remember(rows, search) {
        val query = search.trim()
        when {
          lookup != null -> rows.filter { lookup.matches(it.entry) }
          query.isEmpty() -> rows
          else -> rows.filter { it.entry.matches(query) }
        }
      }
      val targets = remember(sources, lookup, repository, matches) {
        if (lookup == null) emptyList() else sources.flatMap { it.lookups(lookup, repository) }
          .filterNot { ref -> matches.any { it.entry.key == ref.key.canonical && it.online } }
          .distinctBy { it.key.repositoryKey }
      }
      val hosts = computers.filter { scope == null || it.id == scope }
      val loading = state.loading.any { scope == null || scope == it }
      ReviewPage(hub, store::refresh, query = search, onQuery = { store.search(options.copy(text = it)) }, filters = {
        FilterBar(views = {
          SavedViewsBar(options.copy(sort = hub.sort), { next ->
            hub.current.update {
              hub.sort = next.sort
              store.search(next)
            }
          })
        }) {
          ReviewMenu(filter.label) { close ->
            PullStatus.entries.forEach { option ->
              FastMenuItem(option.label, option == filter) {
                store.search(options.copy(status = option))
                list.requestScrollToItem(0)
                close()
              }
            }
          }
          FilterPill("Filters", options.filters != PullFilters() || scope != null || repository != null || hub.sort != PullsSort.Updated) { filtering = true }
        }
      }) { top ->
      LazyColumn(
        Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = top, bottom = 16.dp),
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
            source == null && host.id !in state.loading -> "Couldn’t load pull requests"
            else -> null
          }
          if (issue != null) item("host:${host.id.value}", contentType = "banner") { Banner("${host.label} · $issue") }
          source?.page?.providers?.forEachIndexed { index, provider ->
            if (!provider.configured) item("provider:${host.id.value}:$index", contentType = "banner") { Banner("${host.label} · ${provider.host} unavailable") }
          }
          source?.page?.errors?.let { errors ->
            itemsIndexed(errors, key = { index, _ -> "error:${host.id.value}:$index" }, contentType = { _, _ -> "banner" }) { _, error ->
              Banner("${host.label} · ${source.projects[error.projectId] ?: "Project"} · ${error.message}")
            }
          }
          if (host.link == LinkStatus.Online && host.id !in state.loading &&
            (issue != null || source?.page?.errors?.isNotEmpty() == true || source?.page?.providers?.any { !it.configured } == true)) {
            item("retry:${host.id.value}", "retry") {
              val context = LocalContext.current
              FastButton("Retry", ButtonTone.Secondary, {
                if (!store.retry(host.id)) {
                  val help = if (problem == PullRequestProblem.Denied) "Pair this computer again with read access." else "Reconnect this computer to retry."
                  Toast.makeText(context, help, Toast.LENGTH_LONG).show()
                }
              }, Modifier.fillMaxWidth())
            }
          }
        }
        if (loading && matches.isEmpty()) item("loading", "loading") { SteppedShimmer("Loading pull requests…", Fast.type.footnote) }
        val complete = sources.isNotEmpty() && hosts.none { it.id in state.problems } && sources.all { source ->
          source.online && !source.stale && source.page.errors.isEmpty() && source.page.providers.all { it.configured } &&
            !source.page.truncated && !source.page.hasMore
        }
        items(targets, key = { "lookup:" + it.key.repositoryKey }, contentType = { "lookup" }) { ref ->
          GroupedCard {
            GroupedRow("Open #${ref.key.number}", subtitle = ref.key.repositoryKey, onClick = { store.select(ref) })
          }
        }
        if (targets.isEmpty() && matches.isEmpty() && !loading && (hosts.isEmpty() || complete)) {
          item("empty", "empty") {
            when {
              hosts.isEmpty() -> EmptyState("No computers", "Pair a computer to see pull requests.", Modifier.fillMaxWidth())
              options.filters != PullFilters() || repository != null || search.isNotBlank() || rows.isEmpty() && sources.any { it.page.entries.isNotEmpty() } ->
                EmptyState("No matches", "Try another filter or search.", Modifier.fillMaxWidth())
              else -> EmptyState("No pull requests", "Refresh to check for new pull requests.", Modifier.fillMaxWidth()) {
                FastButton("Retry", ButtonTone.Secondary, store::refresh)
              }
            }
          }
        }
        itemsIndexed(matches, key = { _, row -> "${row.entry.key.repositoryKey}#${row.entry.key.number}" }, contentType = { _, _ -> "pull" }) { index, row ->
          Column(Modifier.groupRow(index == 0, index == matches.lastIndex)) {
            val checks = observations[row.entry.key]?.checks
            PullRow(row.entry, if (checks == null) row.entry.checksState else checks.state, row.stale, row.online, if (scope == null) labels[row.entry.ref.environment] else null) { store.select(row.entry.ref) }
            if ((checks?.actionRequired ?: 0) > 0) Banner("Workflow approvals required")
            row.linkedThreads.forEach { ref ->
              GroupedDivider()
              val computer = if (scope == null) labels[ref.environmentId] ?: "Computer" else null
              ThreadLink(ref, threadTitle(ref), onOpenThread, computer)
            }
          }
        }
        sources.forEach { source ->
          if (source.page.hasMore && source.online && !source.stale) item("more:${source.environment.value}", "more") {
            val label = if (sources.size == 1) "Load more" else "Load more · ${labels[source.environment] ?: "Computer"}"
            FastButton(label, ButtonTone.Secondary, { store.more(source.environment) }, Modifier.fillMaxWidth(), source.environment !in state.loading)
          } else if (source.page.truncated && !source.page.hasMore) item("limit:${source.environment.value}", "banner") {
            Banner("${labels[source.environment] ?: "Computer"} · Some pull requests aren’t shown.")
          }
        }
      }
      }
    }
  }
}

@Composable
private fun RepositoryScope(sources: List<PullRequestSource>, selected: String?, choose: (String?) -> Unit) {
  var showing by remember { mutableStateOf(false) }
  IconButton(Glyphs.Filters, "Filter by repository", { showing = true }, enabled = selected != null || sources.any { it.page.entries.isNotEmpty() })
  DetailSheet("Repository", { showing = false }, showing) {
    val repositories = remember(sources) {
      sources.flatMap { source -> source.page.entries.map { it.key.repositoryKey } }.distinct().sorted()
    }
    fun pick(value: String?) {
      choose(value)
      showing = false
    }
    LazyColumn(Modifier.padding(horizontal = Fast.space.gutter)) {
      item("all", "repository") { FastMenuItem("All repositories", selected == null) { pick(null) } }
      items(repositories, key = { it }, contentType = { "repository" }) { name ->
        FastMenuItem(name, selected == name, leading = { ProjectChip(name.substringAfterLast('/')) }) { pick(name) }
      }
    }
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
  Pressable(press, Modifier.sizeIn(minWidth = Fast.size.touch, minHeight = Fast.size.touch).semantics { selected = active }) {
    Txt(text, if (compact) Fast.type.labelMedium else Fast.type.footnoteMedium, if (active) Fast.colors.primaryForeground else Fast.colors.foreground,
      Modifier.background(if (active) Fast.colors.primary else Fast.colors.groupedCard, CircleShape).padding(horizontal = if (compact) 6.dp else 14.dp, vertical = 8.dp))
  }
}

@Composable
internal fun Banner(message: String, modifier: Modifier = Modifier) {
  Txt(message, Fast.type.footnote, if (Fast.colors.isDark) Fast.colors.warningForeground else Fast.colors.foreground,
    modifier.fillMaxWidth().background(Fast.colors.statusAmber.copy(alpha = 0.12f), Fast.radius.fieldShape).padding(12.dp))
}

@Composable
internal fun ThreadLink(ref: ThreadRef, title: String?, open: (EnvironmentId, ThreadId) -> Unit, computer: String? = null) {
  GroupedRow(title?.takeIf { it.isNotBlank() } ?: "Linked thread",
    modifier = Modifier.fastClickable(Press.Row) { open(ref.environmentId, ref.threadId) },
    subtitle = computer,
    leading = { Icon(Glyphs.Message, Fast.colors.primaryText, Fast.size.iconSmall) },
    trailing = { Icon(Glyphs.ChevronRight, Fast.colors.iconMuted, 16.dp) })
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
      if (entry.mergeability == "conflicting") Badge("Conflicts", colors.statusRose)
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
