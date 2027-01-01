package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.settings.DetailSheet
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.app.views.SavedViewsBar
import dev.deepu.fast.app.review.*
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.verticalScroll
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
  ProvideTicker(Fast.motion.relativeTimeTickMs) {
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
      val failures = remember(hosts, sources, state.problems, state.loading) {
        sourceFailures(hosts, sources, state)
      }
      val usable = sources.any { source ->
        source.page.entries.isNotEmpty() || source.online && !source.stale && source.page.errors.isEmpty() &&
          (source.page.providers.isEmpty() || source.page.providers.any { it.configured })
      }
      var showingSources by remember { mutableStateOf(false) }
      DetailSheet("Unavailable sources", { showingSources = false }, showingSources) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp)) {
          for (failure in failures) Column {
            Txt(failure.title, Fast.type.body, Fast.colors.foreground)
            Txt(failure.reason, Fast.type.footnote, Fast.colors.foregroundMuted)
            if (failure.retry) FastButton("Retry", ButtonTone.Secondary, { store.retry(failure.env) }, enabled = failure.env !in state.loading)
          }
        }
      }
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
        if (failures.isNotEmpty()) item("sources", "sources") {
          val recoverable = failures.filter { it.retry }.map { it.env }.distinct()
          val retry = { recoverable.forEach { store.retry(it) } }
          val busy = recoverable.any { it in state.loading }
          if (usable) {
            UnavailableSources(failures.size, busy, retry.takeIf { recoverable.isNotEmpty() }) { showingSources = true }
          } else if (!loading) {
            EmptyState("Pull requests unavailable", failures.first().reason, Modifier.fillMaxWidth()) {
              Column(horizontalAlignment = Alignment.CenterHorizontally) {
                FastButton("Source details", ButtonTone.Secondary, { showingSources = true })
                if (recoverable.isNotEmpty()) FastButton("Retry", ButtonTone.Primary, retry, Modifier.fillMaxWidth())
              }
            }
          }
        }
        if (usable && failures.isNotEmpty() && matches.isEmpty() && targets.isEmpty()) item("partial-empty") {
          Txt("No matches in available sources", Fast.type.body, Fast.colors.foregroundMuted)
        }
        if (loading && !usable) item("loading", "loading") { SteppedShimmer("Loading pull requests…", Fast.type.footnote) }
        val complete = sources.isNotEmpty() && hosts.none { it.id in state.problems } && sources.all { source ->
          source.online && !source.stale && source.page.errors.isEmpty() && source.page.providers.all { it.configured } &&
            !source.page.truncated && !source.page.hasMore
        }
        items(targets, key = { "lookup:" + it.key.repositoryKey }, contentType = { "lookup" }) { ref ->
          GroupedCard {
            GroupedRow("Open #${ref.key.number}", subtitle = ref.key.repositoryKey, onClick = { store.select(ref) })
          }
        }
        if (targets.isEmpty() && matches.isEmpty() && !loading && failures.isEmpty() && (hosts.isEmpty() || complete)) {
          item("empty", "empty") {
            when {
              hosts.isEmpty() -> EmptyState("No computers", "Pair a computer to see pull requests.", Modifier.fillMaxWidth())
              options.filters != PullFilters() || repository != null || search.isNotBlank() || rows.isEmpty() && sources.any { it.page.entries.isNotEmpty() } ->
                EmptyState("No matches", "Try another filter or search.", Modifier.fillMaxWidth())
              else -> EmptyState("No pull requests", "Refresh to check for new pull requests.", Modifier.fillMaxWidth())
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
internal fun UnavailableSources(count: Int, busy: Boolean, retry: (() -> Unit)?, open: () -> Unit) {
  Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).fillMaxHeight().fastClickable(Press.Row, onClick = open),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Icon(Glyphs.AlertCircle, Fast.colors.iconMuted, 15.dp)
      val label = if (count == 1) "1 source unavailable" else "${count} sources unavailable"
      Txt(label, Fast.type.footnote.copy(fontSize = 13.sp), Fast.colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
      Icon(Glyphs.ChevronRight, Fast.colors.iconMuted, 14.dp)
    }
    if (busy) Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { WorkingSpinner() }
    else if (retry != null) IconButton(Glyphs.Refresh, "Retry unavailable sources", retry, Modifier.size(44.dp), Fast.colors.iconMuted)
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

private data class SourceFailure(val env: EnvironmentId, val title: String, val reason: String, val retry: Boolean)

private fun sourceFailures(
  hosts: List<EnvironmentModel>, sources: List<PullRequestSource>, state: PullRequestsState,
): List<SourceFailure> = buildList {
  for (host in hosts) {
    val source = sources.find { it.environment == host.id }
    val problem = state.problems[host.id]
    val issue = when {
      problem != null -> problem.words()
      host.link == LinkStatus.NeedsPairing -> "Pair this computer again."
      host.link == LinkStatus.Connecting -> "Connecting…"
      host.link != LinkStatus.Online -> "Reconnect this computer."
      source?.stale == true && host.id !in state.loading -> "Refresh to load the latest changes."
      source == null && host.id !in state.loading -> "Couldn’t load pull requests."
      else -> null
    }
    if (issue != null) {
      add(SourceFailure(host.id, host.label, issue, host.link == LinkStatus.Online &&
        problem != PullRequestProblem.Denied && problem != PullRequestProblem.Unsupported))
      continue
    }
    if (source == null) continue
    val unavailable = source.page.providers.filterNot { it.configured }
    for (provider in unavailable) {
      val projects = provider.projectIds.map { source.projects[it] ?: it.value }
      val title = (listOf(host.label, provider.host) + projects).joinToString(" · ")
      val reason = listOfNotNull(provider.detail, "Check source control setup and sign in on ${host.label}.").joinToString(" ")
      add(SourceFailure(host.id, title, reason, false))
    }
    for (error in source.page.errors) {
      if (unavailable.any { error.projectId in it.projectIds }) continue
      val title = "${host.label} · ${source.projects[error.projectId] ?: error.projectId.value}"
      val retry = error.reason !in setOf("forbidden", "unauthenticated", "not-found", "provider-unsupported")
      val reason = if (retry) error.message else "${error.message} Check repository access on ${host.label}."
      add(SourceFailure(host.id, title, reason, retry))
    }
  }
}
