package dev.deepu.fast.app.home

import dev.deepu.fast.app.palette.*
import dev.deepu.fast.app.palette.PaletteEntry.Command
import dev.deepu.fast.app.issues.*
import dev.deepu.fast.app.schedules.ScheduledTasksScreen
import dev.deepu.fast.app.groups.*
import dev.deepu.fast.app.handoff.HandoffSheet
import dev.deepu.fast.core.groups.*
import dev.deepu.fast.core.schedules.schedules
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalUriHandler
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
import androidx.compose.ui.draw.shadow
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
import dev.deepu.fast.app.inbox.InboxScreen
import dev.deepu.fast.app.inbox.rememberInboxBatch
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.pulls.PullsTab
import dev.deepu.fast.app.search.*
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
import dev.deepu.fast.app.ui.LocalDrivers
import dev.deepu.fast.app.ui.LocalHostLabels
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.ReportScroll
import dev.deepu.fast.app.ui.ShelfHeader
import dev.deepu.fast.app.ui.ShowMoreFooter
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.ThreadCardRow
import dev.deepu.fast.app.ui.ThreadSlimRow
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.rememberBarShrink
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.app.usage.UsageTab
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.HomeSection
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.toggleGroup
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow

private fun HomeItem.ticks(): Boolean =
  this is HomeItem.Thread && !slim && (row.status == RowStatus.Working || row.status == RowStatus.Preparing || row.status == RowStatus.Waiting)

/** The thread list. While not [shown] it stays built and takes in nothing, and the frame that shows it again has everything that came meanwhile. */
@Composable
internal fun HomeScreen(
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
  folderSendTimes: Map<ThreadRef, Long>? = null,
  selectedThread: ThreadRef? = null,
  layout: TabLayout = TabLayout.Default,
  onCommand: (Command) -> Unit = {},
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
  val prefs = rememberHomePrefs()
  val environments = core.environments.valueWhile(shown)
  val options = remember(prefs.options, prefs.visibilityKnown, environments) {
    if (prefs.visibilityKnown) prefs.options else prefs.options.copy(disabledEnvironmentIds = prefs.disabled(environments))
  }
  val enabled = remember(environments, options.disabledEnvironmentIds) {
    environments.filterNot { it.id.value in options.disabledEnvironmentIds }
  }
  val computer = search.computer?.takeIf { id -> enabled.any { it.id == id } }
  val hosts = remember(enabled, computer) { enabled.filter { computer == null || it.id == computer } }
  val catalog = rememberCatalog(core, environments, hosts, shown)
  val sendTimes = folderSendTimes ?: catalog.folderSendTimes
  val selection = remember(options, computer, search.projectKey, selectedThread, sendTimes) {
    options.copy(
      environmentId = computer,
      selectedProjectKey = search.projectKey,
      selectedThread = selectedThread,
      folderSendTimes = sendTimes,
    )
  }
  val home = shownThreads.organize(catalog, selection)
  val currentHome by rememberUpdatedState(home)
  LaunchedEffect(shown, prefs.visibilityKnown, computer, search.computer, search.projectKey, home.selectedScope, catalog.ready) {
    if (shown && prefs.visibilityKnown && catalog.ready) {
      if (computer == null) search.computer = null
      if (home.selectedScope == null) search.projectKey = null
    }
  }
  val drafts = core.unsent.valueWhile(shown)
  val queue = rememberLaunchQueue()
  val preparing = queue.preparing.toMap()
  val notStarted = remember(drafts, preparing, computer, options.disabledEnvironmentIds, search.projectKey, queue.loaded) {
    if (search.projectKey != null || !queue.loaded) return@remember emptyList()
    val rows = if (preparing.isEmpty()) drafts else (drafts + preparing.values).distinctBy { it.draft }
    rows.filter { it.environment?.value !in options.disabledEnvironmentIds && (computer == null || it.environment == computer) }
  }
  ResumeLaunches(core, queue, prefs)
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
  val shelves = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val settledLimit = rememberSaveable { mutableIntStateOf(SETTLED_FIRST_PAGE) }
  val settledExpanded = ThreadListSection.Settled.name in shelves.value
  var palette by remember(shown) { mutableStateOf(false) }
  var handoff by remember(shown) { mutableStateOf<ThreadRef?>(null) }
  var grouping by remember(shown) { mutableStateOf<ThreadRef?>(null) }
  var managing by remember(shown) { mutableStateOf<GroupTarget?>(null) }
  val secondary = tab != RootTab.Chats && !inbox
  val showChats = shown && tab == RootTab.Chats && !search.open
  if (showChats || shown && inbox) ReportScroll(core, if (inbox) inboxList else listState)
  LaunchedEffect(core, settledExpanded, settledLimit.intValue, showChats) {
    core.settledDemand(if (showChats && settledExpanded) settledLimit.intValue else 0)
  }
  val items = remember(home, hosts, shelves.value, settledLimit.intValue, inbox, search.open) {
    if (inbox || search.open) emptyList() else homeItems(list, shelves.value, settledLimit.intValue, home, list.shelf.remaining(home, hosts.map { it.id }))
  }
  val anyTicking = remember(items) { items.any { it.ticks() } }
  val currentOpen by rememberUpdatedState(onOpen)
  val currentTab by rememberUpdatedState(onTab)
  val hostLabels = remember(environments) {
    if (environments.none { it.label != it.hostLabel }) emptyMap() else environments.associate { it.id to it.label }
  }
  val openThread: (ThreadRef) -> Unit = remember { { ref -> currentOpen(ref) } }
  val overBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (environments.isEmpty()) 0.dp else theme.size.navBar + theme.space.unit * 2
  CompositionLocalProvider(LocalDrivers provides catalog.drivers, LocalHostLabels provides hostLabels, LocalManyHosts provides (environments.size > 1)) {
    ProvideTicker(if (anyTicking) theme.motion.timerTickMs else theme.motion.relativeTimeTickMs, running = shown) {
      Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(theme.colors.screen)) {
          if (!secondary) {
            if (search.open) SearchHeader(search, shown)
            else AppBar(
              title = if (inbox) "Inbox" else "Chats",
              subtitle = linkSubtitle(if (inbox) environments else enabled),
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
              IconButton(Glyphs.Terminal, "Command palette", onClick = { palette = true })
              if (environments.isEmpty()) IconButton(Glyphs.Settings, "Settings", onClick = onSettings)
            }
            if (!inbox) ActiveFilters(search, enabled, home)
          }
          Box(Modifier.weight(1f).fillMaxWidth()) {
            if (secondary) {
              if (shown) {
                val content = Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = theme.size.navBar + theme.space.unit * 2)
                when (tab) {
                  RootTab.Pulls -> PullsTab(core, environments, content, openThread)
                  RootTab.Usage -> UsageTab(core, environments, content)
                  RootTab.Issues -> {
                    val uri = LocalUriHandler.current
                    IssuesScreen(rememberIssuesStore(core), environments, { _, pull ->
                      if (pull.url.startsWith("https://")) runCatching { uri.openUri(pull.url) }
                    }, openThread, content)
                  }
                  RootTab.Schedules -> {
                    val scope = rememberCoroutineScope()
                    ScheduledTasksScreen(remember(core) { core.schedules(scope) }, modifier = content)
                  }
                  else -> Unit
                }
              }
            } else if (!inbox && (!prefs.loaded || search.projectKey != null && home.selectedScope == null && !catalog.ready)) {
              SteppedShimmer("Loading threads", Fast.type.bodyMedium, Modifier.align(Alignment.Center), active = shown)
            } else if (inbox) {
              if (shown) InboxScreen(core, list, environments, inboxList, batch, shrink, overBar, openThread) { onTab(RootTab.Chats) }
            } else if (search.open) {
              if (shown) SearchResults(core, search, list, hosts, home, onSearchHit)
            } else if (items.isEmpty() && notStarted.isEmpty()) {
              if (enabled.isEmpty() && environments.isNotEmpty()) {
                EmptyState("All computers are hidden", "Enable a computer in Settings to see its chats.", Modifier.align(Alignment.Center)) {
                  FastButton("Manage computers", ButtonTone.Secondary, onSettings)
                }
              } else if (computer == null && home.selectedScope == null) HomeEmpty(enabled, shown, onPair, Modifier.align(Alignment.Center))
              else EmptyState("No matching chats", "Try another computer or project.", Modifier.align(Alignment.Center)) {
                FastButton("Reset filters", ButtonTone.Secondary, search::reset)
              }
            } else {
              LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().nestedScroll(shrink),
                contentPadding = PaddingValues(bottom = overBar + theme.space.gutter),
              ) {
                item(key = TOP_SCROLL_ANCHOR_KEY, contentType = TYPE_TOP_SCROLL_ANCHOR) { Spacer(Modifier.height(theme.space.listTop)) }
                unsentRows(notStarted, unsent, queue)
                items(
                  items.size,
                  key = { items[it].key },
                  contentType = { index ->
                    when (val item = items[index]) {
                      is HomeItem.Folder -> "folder"
                      is HomeItem.Group -> "group"
                      is HomeItem.Preview -> "preview"
                      is HomeItem.Divider -> TYPE_DIVIDER
                      is HomeItem.Thread -> if (item.slim) TYPE_SLIM else TYPE_CARD
                      is HomeItem.Shelf -> TYPE_SHELF
                      is HomeItem.ShowMore -> TYPE_MORE
                    }
                  },
                ) { index ->
                  when (val item = items[index]) {
                    is HomeItem.Divider -> DividerHeader(item.label)
                    is HomeItem.Folder -> FolderHeader(item.block) { prefs.collapsed(currentHome.toggleFolderCollapse(item.block.scope.key)) }
                    is HomeItem.Preview -> PreviewToggle(item.block) { prefs.expanded(currentHome.toggleFolderShowAll(item.block.scope.key)) }
                    is HomeItem.Group -> Row(verticalAlignment = Alignment.CenterVertically) {
                      Box(Modifier.weight(1f)) {
                        ShelfHeader(item.block.name, item.block.members.size, !item.block.collapsed) {
                          prefs.groups(options.toggledGroupKeys.toggleGroup(item.block.collapseKey))
                        }
                      }
                      IconButton(Glyphs.Dots, "Manage group ${item.block.name}", {
                        managing = groupTargets(core.groupMembers()).find { it.group.id == item.block.groupId }
                      })
                    }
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
                      ShelfHeader(item.section.name, item.count, item.expanded) {
                        if (item.section == HomeSection.Settled && item.expanded) settledLimit.intValue = SETTLED_FIRST_PAGE
                        shelves.toggle(item.section.name)
                      }
                    is HomeItem.ShowMore ->
                      ShowMoreFooter(item.count, loading = item.loading, failed = item.failed) {
                        core.retryOlderSettled()
                        if (!item.failed) {
                          val loaded = list.section(ThreadListSection.Settled).size
                          val base = if (computer == null && home.selectedScope == null && options.disabledEnvironmentIds.isEmpty()) settledLimit.intValue else maxOf(loaded, settledLimit.intValue)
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
                    BottomNav(layout, tab, list.badge, shrink, currentTab, onSettings)
                  }
                  if (!prefs.loaded || enabled.isNotEmpty()) ComposeButton(onNewThread)
                }
              }
            }
          }
        }
        if (shown && palette) {
          val engine = remember(home, list, enabled) {
            val labels = enabled.associate { it.id to it.label }
            CommandPaletteEngine(home.picker, list.searchableRows.filter { it.ref.environmentId in labels }, labels)
          }
          CommandPaletteSheet(true, engine, { palette = false }, { command ->
            onCommand(command)
            if (command == Command.SwitchHost) search.filters = true
          }, { project ->
            search.projectKey = project.key
            onTab(RootTab.Chats)
          }, openThread)
        }
        handoff?.let { HandoffSheet(core, it, { handoff = null }, { ref -> handoff = null; openThread(ref) }) }
        grouping?.let { GroupDestination(core, it) { grouping = null } }
        managing?.let { ManageGroupSheet(it, remember(core) { core.groupAccess() }) { managing = null } }
        if (shown) Filters(search, enabled, home, prefs)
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
            onGroup = { menu = null; grouping = opened.ref },
            onHandoff = { menu = null; handoff = opened.ref },
          )
        }
        if (BuildConfig.BENCH_BUILD) PerfMarksList(list)
      }
    }
  }
}

/** The newest value while [shown], and the last one seen otherwise. */
@Composable
internal fun <T> StateFlow<T>.valueWhile(shown: Boolean): T {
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
private fun HomeEmpty(environments: List<EnvironmentModel>, shown: Boolean, onPair: () -> Unit, modifier: Modifier) {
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
      SteppedShimmer("Loading threads", Fast.type.bodyMedium, modifier, active = shown)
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
    modifier = Modifier.size(theme.size.navBar).shadow(6.dp, RoundedCornerShape(16.dp)).background(colors.primary),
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
