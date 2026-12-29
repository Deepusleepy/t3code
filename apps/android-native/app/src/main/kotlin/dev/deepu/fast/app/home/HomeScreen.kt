package dev.deepu.fast.app.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.PerfMarksList
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.actions.leadLabel
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.inbox.InboxScreen
import dev.deepu.fast.app.inbox.rememberInboxBatch
import dev.deepu.fast.app.search.*
import dev.deepu.fast.core.search.SearchScope
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.BottomNav
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalHostLabels
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.NavTab
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.ShelfHeader
import dev.deepu.fast.app.ui.ShowMoreFooter
import dev.deepu.fast.app.ui.ThreadCardRow
import dev.deepu.fast.app.ui.ThreadSlimRow
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.rememberBarShrink
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow

@Immutable
sealed interface HomeItem {
  val key: String

  data class Divider(val label: String) : HomeItem {
    override val key = "divider:$label"
  }

  data class Thread(val row: ThreadListRow, val slim: Boolean) : HomeItem {
    override val key: String
      get() = "thread:${row.ref.environmentId.value.length}:${row.ref.environmentId.value}/${row.ref.threadId.value}"
  }

  data class Shelf(val section: ThreadListSection, val count: Int, val expanded: Boolean) : HomeItem {
    override val key = "shelf:$section"
  }

  data class ShowMore(val count: Int, val loading: Boolean = false, val failed: Boolean = false) : HomeItem {
    override val key = "more"
  }
}

private val shelfLabels =
  mapOf(ThreadListSection.Working to "Working", ThreadListSection.Snoozed to "Snoozed", ThreadListSection.Settled to "Settled")

const val SETTLED_FIRST_PAGE = 10
const val SETTLED_PAGE = 25

fun homeItems(list: ThreadListModel, expandedShelves: Set<String>, settledLimit: Int, scope: SearchScope = SearchScope()): List<HomeItem> {
  val items = ArrayList<HomeItem>()
  for (section in ThreadListSection.entries) {
    if (section == ThreadListSection.Active) {
      val waiting = list.waiting.filter { scope.includes(it) }
      if (waiting.isNotEmpty()) {
        items += HomeItem.Divider("Needs you")
        waiting.mapTo(items) { HomeItem.Thread(it, slim = false) }
      }
    }
    val all = list.section(section)
    val rows = if (scope.computer == null && list.waiting.none { it.section == section }) all else all.filter { scope.includes(it) && it.attention !is Attention.Waiting }
    val count = when {
      section != ThreadListSection.Settled -> rows.size
      scope.computer != null -> rows.size + list.shelf.remaining(checkNotNull(scope.computer), scope.project)
      else -> rows.size + (list.shelf.total - all.size).coerceAtLeast(0)
    }
    if (count == 0) continue
    when (section) {
      ThreadListSection.Unsent -> {
        items += HomeItem.Divider("Not confirmed")
        rows.mapTo(items) { HomeItem.Thread(it, slim = false) }
      }
      ThreadListSection.Pinned, ThreadListSection.Active -> {
        if (section == ThreadListSection.Pinned) items += HomeItem.Divider("Pinned")
        else if (items.isNotEmpty()) items += HomeItem.Divider("Recent")
        rows.mapTo(items) { HomeItem.Thread(it, slim = false) }
      }
      ThreadListSection.Working, ThreadListSection.Snoozed, ThreadListSection.Settled -> {
        val expanded = section.name in expandedShelves
        items += HomeItem.Shelf(section, count, expanded)
        if (!expanded) continue
        val shown = if (section == ThreadListSection.Settled) rows.take(settledLimit) else rows
        shown.mapTo(items) { HomeItem.Thread(it, slim = section != ThreadListSection.Working) }
        val short = section == ThreadListSection.Settled && shown.size < settledLimit
        if (shown.size < count) items += HomeItem.ShowMore(minOf(SETTLED_PAGE, count - shown.size), loading = short && list.shelf.loading, failed = short && list.shelf.failed)
      }
    }
  }
  return items
}

private fun HomeItem.ticks(): Boolean =
  this is HomeItem.Thread && !slim && (row.status == RowStatus.Working || row.status == RowStatus.Preparing || row.status == RowStatus.Waiting)

/** The thread list. While not [shown] it stays built and takes in nothing, and the frame that shows it again has everything that came meanwhile. */
@Composable
fun HomeScreen(
  core: T3Core,
  shown: Boolean,
  warm: WarmHandles,
  listState: LazyListState,
  onOpen: (ThreadRef) -> Unit,
  tab: RootTab,
  onTab: (RootTab) -> Unit,
  onSearchHit: (ThreadRef, ThreadAnchor?) -> Unit,
  onOpenUnsupported: (title: String) -> Unit,
  onPair: () -> Unit,
  onOpenArchived: () -> Unit,
  unsent: UnsentThreads,
  onTryShareAgain: (() -> Unit)?,
  onNewThread: (full: Boolean) -> Unit,
  onSettings: () -> Unit,
) {
  val theme = Fast.theme
  val shownThreads = remember(core) { ShownThreads(core.threads) }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  remember(shownThreads, shown) { if (shown) shownThreads.catchUp() }
  if (shown) LaunchedEffect(shownThreads, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { shownThreads.follow() } }
  val list = shownThreads.model
  val inbox = tab == RootTab.Inbox
  val inboxList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val batch = rememberInboxBatch()
  val search = rememberHomeSearch()
  val filtering = search.scope
  val notStarted = core.unsent.valueWhile(shown).filter { filtering.project == null && (filtering.computer == null || it.environment == filtering.computer) }
  var menu by remember { mutableStateOf<OpenMenu?>(null) }
  if (!shown) menu = null
  val openMenu: (ThreadRef) -> Unit = remember(core) { { ref -> menu = OpenMenu(ref, core.choices(ref), MenuStep.Choose) } }
  val swipes = remember(core, shownThreads) { RowSwipes(core, shownThreads) { ref, choices, step -> menu = OpenMenu(ref, choices, step) } }
  val act: (ThreadRef, ThreadCommand) -> Boolean =
    remember(core) {
      { ref, command ->
        val choices = core.choices(ref)
        val asksFirst = choices != null && command == choices.lead && choices.leadBlock == null && choices.leadStakes.isNotEmpty()
        if (asksFirst) menu = OpenMenu(ref, choices, MenuStep.ConfirmLead)
        asksFirst || core.perform(ref, command, choices) != null
      }
    }
  val shrink = key(shown, tab) { rememberBarShrink() }
  val environments = core.environments.valueWhile(shown)
  val shelves = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val settledLimit = rememberSaveable { mutableIntStateOf(SETTLED_FIRST_PAGE) }
  val settledExpanded = ThreadListSection.Settled.name in shelves.value
  val showChats = shown && !inbox && !search.open
  LaunchedEffect(core, settledExpanded, settledLimit.intValue, showChats) {
    core.settledDemand(if (showChats && settledExpanded) settledLimit.intValue else 0)
  }
  val items = remember(list, shelves.value, settledLimit.intValue, filtering, inbox, search.open) {
    if (inbox || search.open) emptyList() else homeItems(list, shelves.value, settledLimit.intValue, filtering)
  }
  val anyTicking = remember(items) { items.any { it.ticks() } }
  val currentOpenUnsupported by rememberUpdatedState(onOpenUnsupported)
  val currentOpen by rememberUpdatedState(onOpen)
  val currentTab by rememberUpdatedState(onTab)
  val currentSettings by rememberUpdatedState(onSettings)
  val hostLabels = remember(environments) {
    if (environments.none { it.label != it.hostLabel }) emptyMap() else environments.associate { it.id to it.label }
  }
  val openThread: (ThreadRef) -> Unit = remember { { ref -> currentOpen(ref) } }
  val overBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (environments.isEmpty()) 0.dp else theme.size.navBar + theme.space.unit * 2
  CompositionLocalProvider(LocalHostLabels provides hostLabels, LocalManyHosts provides (environments.size > 1)) {
    ProvideTicker(if (anyTicking) theme.motion.timerTickMs else theme.motion.relativeTimeTickMs, running = shown) {
      Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(theme.colors.screen)) {
          if (search.open) SearchHeader(search, shown)
          else AppBar(
            title = if (inbox) "Inbox" else "Fast",
            subtitle = linkSubtitle(environments),
            subtitleAccent = false,
            onBack = null,
          ) {
            if (inbox && (batch.sending || list.attention.size > list.waiting.size)) {
              FastButton(if (batch.sending) "Marking seen…" else "Mark all seen", ButtonTone.Secondary, {
                batch.markSeen(core, list)
              }, enabled = !batch.sending)
            }
            if (!inbox && environments.isNotEmpty()) {
              IconButton(Glyphs.Archive, "Archived threads", onClick = onOpenArchived)
              FilterButton(search)
              IconButton(Glyphs.Search, "Search chats", onClick = { search.open = true })
            }
            IconButton(Glyphs.Link, "Pair a host", onClick = onPair)
          }
          if (!inbox) ActiveFilters(search, core, environments, list)
          Box(Modifier.weight(1f).fillMaxWidth()) {
            if (inbox) {
              if (shown) InboxScreen(core, list, environments, inboxList, batch, shrink, overBar, openThread) { onTab(RootTab.Chats) }
            } else if (search.open) {
              if (shown) SearchResults(core, search, list, environments, onSearchHit)
            } else if (items.isEmpty() && notStarted.isEmpty()) {
              if (filtering.computer == null) HomeEmpty(environments, onPair, Modifier.align(Alignment.Center))
              else EmptyState("No matching chats", "Try another computer or project.", Modifier.align(Alignment.Center)) {
                FastButton("Reset filters", ButtonTone.Secondary, { search.scope = SearchScope() })
              }
            } else {
              LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().nestedScroll(shrink),
                contentPadding = PaddingValues(bottom = overBar + theme.space.gutter),
              ) {
                item(key = TOP_SCROLL_ANCHOR_KEY, contentType = TYPE_TOP_SCROLL_ANCHOR) { Spacer(Modifier.height(theme.space.listTop)) }
                unsentRows(notStarted, unsent)
                items(
                  items.size,
                  key = { items[it].key },
                  contentType = { index ->
                    when (val item = items[index]) {
                      is HomeItem.Divider -> TYPE_DIVIDER
                      is HomeItem.Thread -> if (item.slim) TYPE_SLIM else TYPE_CARD
                      is HomeItem.Shelf -> TYPE_SHELF
                      is HomeItem.ShowMore -> TYPE_MORE
                    }
                  },
                ) { index ->
                  when (val item = items[index]) {
                    is HomeItem.Divider -> DividerHeader(item.label)
                    is HomeItem.Thread -> {
                      val row = item.row
                      val menuOnPress = if (row.onHost) openMenu else null
                      val first = items.getOrNull(index - 1) !is HomeItem.Thread
                      val last = items.getOrNull(index + 1) !is HomeItem.Thread
                      val touch = remember(row, menuOnPress, act, swipes, first, last, theme) {
                        val top = if (first) theme.radius.card else 0.dp
                        val bottom = if (last) theme.radius.card else 0.dp
                        Modifier.speaks(row, openThread, menuOnPress, act).swipes(row, swipes)
                          .padding(horizontal = theme.space.rowOuterH)
                          .background(theme.colors.card, RoundedCornerShape(top, top, bottom, bottom))
                      }
                      if (item.slim) ThreadSlimRow(row, warm, openThread, touch, menuOnPress) else ThreadCardRow(row, warm, openThread, touch, menuOnPress)
                    }
                    is HomeItem.Shelf ->
                      ShelfHeader(shelfLabels.getValue(item.section), item.count, item.expanded) {
                        if (item.section == ThreadListSection.Settled && item.expanded) settledLimit.intValue = SETTLED_FIRST_PAGE
                        shelves.toggle(item.section.name)
                      }
                    is HomeItem.ShowMore ->
                      ShowMoreFooter(item.count, loading = item.loading, failed = item.failed) {
                        core.retryOlderSettled()
                        if (!item.failed) {
                          val loaded = list.section(ThreadListSection.Settled).size
                          val base = if (filtering.computer == null) settledLimit.intValue else maxOf(loaded, settledLimit.intValue)
                          settledLimit.intValue = base + SETTLED_PAGE
                        }
                      }
                  }
                }
              }
            }
            if (!search.open) Column(
              Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = theme.space.gutter).padding(bottom = theme.space.unit * 2),
              verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              if (shown) HomeBar(core, unsent, onTryShareAgain)
              if (environments.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3), verticalAlignment = Alignment.CenterVertically) {
                  Box(Modifier.weight(1f)) {
                    BottomNav(
                      remember(list.badge) {
                        listOf(
                          NavTab("Chats", Glyphs.Message) { currentTab(RootTab.Chats) },
                          NavTab("Inbox", Glyphs.Inbox, list.badge) { currentTab(RootTab.Inbox) },
                          NavTab("Pulls", Glyphs.PullRequest) { currentOpenUnsupported("Pull requests") },
                          NavTab("Usage", Glyphs.Usage) { currentOpenUnsupported("Usage") },
                          NavTab("Settings", Glyphs.Settings) { currentSettings() },
                        )
                      },
                      selected = if (inbox) 1 else 0,
                      shrink = shrink,
                    )
                  }
                  ComposeButton(onNewThread)
                }
              }
            }
          }
        }
        if (shown && search.filters) Filters(search, core, environments)
        val opened = menu
        val openedRow = opened?.let { list.rowOf(it.ref) }
        if (opened != null && openedRow == null) LaunchedEffect(opened) { menu = null }
        if (opened != null && openedRow != null) {
          RowMenu(
            openedRow.displayTitle(),
            openedRow.title,
            choices = opened.choices,
            onPick = { command ->
              core.perform(opened.ref, command, opened.choices)
              menu = null
            },
            onClose = { menu = null },
            first = opened.first,
          )
        }
        if (BuildConfig.BENCH_BUILD) PerfMarksList(list)
      }
    }
  }
}

/** The newest value while [shown], and the last one seen otherwise. */
@Composable
private fun <T> StateFlow<T>.valueWhile(shown: Boolean): T {
  val seen = remember(this) { Seen(value) }
  if (shown) seen.value = collectAsState().value
  return seen.value
}

private class Seen<T>(var value: T)

@Immutable
private class OpenMenu(val ref: ThreadRef, val choices: ThreadChoices?, val first: MenuStep)

/** What a screen reader says of a row, and the ways to do without swiping what a swipe does. */
private fun Modifier.speaks(row: ThreadListRow, onOpen: (ThreadRef) -> Unit, onMenu: ((ThreadRef) -> Unit)?, act: (ThreadRef, ThreadCommand) -> Boolean): Modifier =
  semantics(mergeDescendants = true) {
    role = Role.Button
    onClick {
      onOpen(row.ref)
      true
    }
    if (onMenu == null) return@semantics
    onLongClick("More actions") {
      onMenu(row.ref)
      true
    }
    val lead =
      when (row.section) {
        ThreadListSection.Settled -> ThreadCommand.Unsettle
        ThreadListSection.Snoozed -> ThreadCommand.Wake
        else -> ThreadCommand.Settle
      }
    fun does(label: String, command: ThreadCommand) = CustomAccessibilityAction(label) { act(row.ref, command) }
    customActions = listOf(does(leadLabel(lead), lead), if (row.pinned) does("Unpin", ThreadCommand.Unpin) else does("Pin", ThreadCommand.Pin))
  }

fun linkSubtitle(environments: List<EnvironmentModel>): String? =
  when {
    environments.isEmpty() -> null
    environments.any { it.link == LinkStatus.Connecting } -> "Connecting…"
    environments.all { it.link == LinkStatus.Offline } -> "You are offline"
    else -> {
      val unpaired = environments.firstOrNull { it.link == LinkStatus.NeedsPairing }
      val failed = environments.firstOrNull { it.link == LinkStatus.Failed }
      when {
        unpaired != null -> "${unpaired.label} needs pairing again"
        failed != null -> "${failed.label} is not connected"
        else -> null
      }
    }
  }

@Composable
private fun HomeEmpty(environments: List<EnvironmentModel>, onPair: () -> Unit, modifier: Modifier) {
  when {
    environments.isEmpty() ->
      EmptyState("No environments connected", "Add an environment to load projects and start coding sessions.", modifier) {
        FastButton("Add environment", ButtonTone.Primary, onClick = onPair)
      }
    environments.all { it.link == LinkStatus.NeedsPairing } ->
      EmptyState("Sign-in expired", "Pair this environment again to load its threads.", modifier) {
        FastButton("Pair again", ButtonTone.Primary, onClick = onPair)
      }
    environments.any { it.link == LinkStatus.Connecting } ->
      EmptyState("Loading threads", "Loading projects and threads from the saved environment.", modifier)
    environments.none { it.link == LinkStatus.Online } ->
      EmptyState("Environment unavailable", "The saved environment is offline. Check that it is running and reachable.", modifier)
    else -> EmptyState("No threads yet", "Create a task to start a new coding runtime in one of your connected projects.", modifier)
  }
}

@Composable
private fun ComposeButton(onOpen: (full: Boolean) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  Pressable(
    onClick = { onOpen(false) },
    onLongClick = { onOpen(true) },
    longClickLabel = "Open the whole page",
    modifier = Modifier.size(theme.size.navBar).background(colors.primary, CircleShape),
    label = "New thread",
  ) {
    Icon(Glyphs.Pencil, colors.primaryForeground, theme.size.icon)
  }
}

private const val TYPE_DIVIDER = 1
private const val TYPE_CARD = 2
private const val TYPE_SLIM = 3
private const val TYPE_SHELF = 4
private const val TYPE_MORE = 5
private const val TYPE_TOP_SCROLL_ANCHOR = 6
private const val TOP_SCROLL_ANCHOR_KEY = "top-scroll-anchor"
