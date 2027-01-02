package dev.deepu.fast.app.home

import dev.deepu.fast.app.settings.Setting
import dev.deepu.fast.app.ui.PageBackdrop
import dev.deepu.fast.app.design.FastPressFeedback
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.DevicePreferences
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.foundation.layout.size
import dev.deepu.fast.app.R
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.heightIn
import dev.deepu.fast.app.pulls.StartAgent
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.glass.Backdrop
import dev.deepu.fast.app.ui.LocalDockPadding
import dev.deepu.fast.app.ui.floatingControl
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.rememberGlassBackdrop
import dev.deepu.fast.app.labs.LocalFastLabs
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.PerfMarksList
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.actions.leadLabel
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import dev.deepu.fast.app.dock.DockHeight
import dev.deepu.fast.app.dock.scrollTabToTop
import dev.deepu.fast.app.dock.tabContent
import androidx.compose.ui.platform.LocalView
import dev.deepu.fast.app.ui.FloatingDock
import dev.deepu.fast.app.inbox.rememberInboxItems
import dev.deepu.fast.app.inbox.InboxScreen
import dev.deepu.fast.app.inbox.inboxDetail
import kotlinx.coroutines.launch
import dev.deepu.fast.app.inbox.rememberInboxBatch
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.review.ReviewHub
import dev.deepu.fast.app.pulls.rememberPullsStore
import dev.deepu.fast.app.search.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.LocalDrivers
import dev.deepu.fast.app.ui.LocalHostLabels
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.ReportScroll
import dev.deepu.fast.app.ui.ShelfHeader
import dev.deepu.fast.app.ui.ShowMoreFooter
import dev.deepu.fast.app.ui.TabTransition
import dev.deepu.fast.app.ui.appBarTop
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.theme.LocalFastTheme
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.core.present.withGroupingMode
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.app.usage.UsageTab
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.HomeSection
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.toggleGroup
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow

internal class HomeControls {
  val palette = mutableStateOf(false)
  var search by mutableStateOf(false)
}

@Composable
@NonRestartableComposable
private fun SelectableThread(row: ThreadListRow, first: Boolean, last: Boolean, checked: Boolean, toggle: (Boolean) -> Unit) {
  Row(Modifier.groupRow(first, last).fillMaxWidth().toggleable(checked, interactionSource = null, indication = FastPressFeedback.Selection, enabled = row.onHost, role = Role.Checkbox, onValueChange = toggle)
    .heightIn(min = 66.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    Icon(if (checked) Glyphs.CheckCircle else Glyphs.Circle, if (checked) Fast.colors.primaryText else Fast.colors.iconMuted, 20.dp)
    Column {
      Txt(row.displayTitle(), LocalChatStyles.current.title, Fast.colors.foreground, maxLines = 1)
      Txt(listOfNotNull(row.projectTitle, row.environmentLabel).joinToString(" · "), LocalChatStyles.current.meta, Fast.colors.foregroundMuted, maxLines = 1)
    }
  }
}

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
  onNewThread: () -> Unit,
  onSettings: () -> Unit,
  onManageComputers: () -> Unit = onSettings,
  folderSendTimes: Map<ThreadRef, Long>? = null,
  selectedThread: ThreadRef? = null,
  layout: TabLayout = TabLayout.Default,
  restoringConnect: Boolean = false,
  onCommand: (Command) -> Unit = {},
  onStartAgent: StartAgent? = null,
  controls: HomeControls = remember { HomeControls() },
  prefs: HomePrefs = rememberHomePrefs(),
  queue: LaunchQueue = rememberLaunchQueue(),
  projectArtwork: (@Composable (ThreadListRow) -> Unit)? = null,
  onPairAgain: (String) -> Unit = { onPair() },
  settings: @Composable (MutableState<Setting?>) -> Unit = {},
) {
  val base = Fast.theme
  val chatsTheme = FastDesign.surfaceTheme(FastSurface.Chats, base.colors.isDark)
  val styles = remember(chatsTheme.type) { ChatStyles(chatsTheme.type) }
  val shownThreads = remember(core) { ShownThreads(core.threads) }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  remember(shownThreads, shown) { if (shown) shownThreads.catchUp() }
  if (shown) LaunchedEffect(shownThreads, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { shownThreads.follow() } }
  val list = shownThreads.model
  val labs = LocalFastLabs.current
  val tab = if (tab == RootTab.Inbox && !labs.inboxEnabled) RootTab.Chats else tab
  val dockLayout = remember(layout, labs.inboxEnabled) { layout.available(labs.inboxEnabled) }
  val inboxEnabled = TabDestination.Inbox in dockLayout.visible
  val inbox = tab == RootTab.Inbox
  val inboxList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val batch = rememberInboxBatch()
  val search = rememberHomeSearch()
  val environments = core.environments.valueWhile(shown)
  val options = remember(prefs.options, prefs.loaded, prefs.visibilityKnown, environments) {
    prefs.displayOptions(environments)
  }
  val enabled = remember(environments, options.disabledEnvironmentIds) {
    environments.filterNot { it.id.value in options.disabledEnvironmentIds }
  }
  val reconnecting = restoringConnect && environments.isEmpty()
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
  val personalization = if (prefs.loaded) DevicePreferences.get(LocalContext.current).appearance.personalization.state.collectAsStateWithLifecycle().value else null
  val preparing by remember(queue) { derivedStateOf { if (queue.preparing.isEmpty()) emptyMap() else queue.preparing.toMap() } }
  val notStarted = remember(drafts, preparing, computer, options.disabledEnvironmentIds, search.projectKey, queue.loaded) {
    if (search.projectKey != null || !queue.loaded) return@remember emptyList()
    val rows = if (preparing.isEmpty()) drafts else (drafts + preparing.values).distinctBy { it.draft }
    rows.filter { it.environment?.value !in options.disabledEnvironmentIds && (computer == null || it.environment == computer) }
  }
  var menu by remember { mutableStateOf<OpenMenu?>(null) }
  if (!shown) menu = null
  val openMenu: (ThreadRef) -> Unit = remember(core) { { ref -> menu = OpenMenu(ref, core.choices(ref), MenuStep.Choose) } }
  val firstSwipe = personalization?.fullSwipe ?: "Settle"
  val secondSwipe = personalization?.secondSwipe ?: "Snooze"
  val swipes = remember(core, shownThreads, firstSwipe, secondSwipe) {
    RowSwipes(core, shownThreads, firstSwipe, secondSwipe) { ref, choices, step -> menu = OpenMenu(ref, choices, step) }
  }
  val act: (ThreadRef, ThreadCommand) -> Boolean =
    remember(core) {
      { ref, command ->
        val choices = core.choices(ref)
        val asksFirst = choices != null && command == choices.lead && choices.leadBlock == null && choices.leadStakes.isNotEmpty()
        if (asksFirst) menu = OpenMenu(ref, choices, MenuStep.ConfirmLead)
        asksFirst || core.perform(ref, command, choices) != null
      }
    }
  val scope = rememberCoroutineScope()
  val shelves = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(setOf(HomeSection.Working.name)) }
  val settledLimit = rememberSaveable { mutableIntStateOf(SETTLED_FIRST_PAGE) }
  val settledExpanded = ThreadListSection.Settled.name in shelves.value
  var palette by controls.palette
  if (shown && controls.search) {
    LaunchedEffect(controls) {
      search.open = true
      controls.search = false
    }
  }
  var handoff by remember(shown) { mutableStateOf<ThreadRef?>(null) }
  var grouping by remember(shown) { mutableStateOf<ThreadRef?>(null) }
  var managing by remember(shown) { mutableStateOf<GroupTarget?>(null) }
  val secondary = tab != RootTab.Chats && !inbox
  val progress = searchProgress(search.open) { search.query = "" }
  val searching = !secondary && !inbox && search.open
  val showChats = shown && tab == RootTab.Chats && !search.open
  var selected by remember { mutableStateOf(emptySet<ThreadRef>()) }
  var selectMode by remember { mutableStateOf(false) }
  val selecting = tab == RootTab.Chats && !search.open && (selectMode || selected.isNotEmpty())
  if (shown && selecting) BackHandler { selected = emptySet(); selectMode = false }
  var actionsMenu by remember(shown, tab) { mutableStateOf(false) }
  var sheet by remember(shown, tab) { mutableStateOf<ChatAction?>(null) }
  if (showChats || shown && inbox) ReportScroll(core, if (inbox) inboxList else listState)
  LaunchedEffect(core, settledExpanded, settledLimit.intValue, showChats) {
    core.settledDemand(if (showChats && settledExpanded) settledLimit.intValue else 0)
  }
  val items = remember(home, hosts, shelves.value, settledLimit.intValue, prefs.rows) {
    homeItems(list, shelves.value, settledLimit.intValue, home, list.shelf.remaining(home, hosts.map { it.id }), prefs.rows)
  }
  val anyTicking = remember(items) { items.any { it.ticks() } }
  val currentOpen by rememberUpdatedState(onOpen)
  val hostLabels = remember(environments) {
    environments.associate { it.id to it.label }
  }
  val openThread: (ThreadRef) -> Unit = remember { { ref -> currentOpen(ref) } }
  val density = LocalDensity.current
  val ime = WindowInsets.ime
  val keyboard by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
  val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val status = appBarTop()
  var headerHeight by remember { mutableIntStateOf(0) }
  var dockHeight by remember { mutableIntStateOf(0) }
  val top = with(density) { if (headerHeight == 0) status + 60.dp else headerHeight.toDp() }
  val bottom = with(density) { if (dockHeight == 0) nav + DockHeight + 8.dp else dockHeight.toDp() } + 12.dp
  var visitedInbox by remember { mutableStateOf(false) }
  if (inbox) visitedInbox = true
  val pulls = if (visitedInbox && prefs.loaded) rememberPullsStore(core, storeKey = "inbox.pulls") else null
  val feed = pulls?.state?.valueWhile(shown && inbox)
  val showingPull = inbox && feed?.inboxDetail(enabled) != null
  val inboxItems = rememberInboxItems(core, home.visibleList, if (prefs.visibilityKnown) enabled else emptyList(), visible = shown && inbox && prefs.loaded && !showingPull)
  val tabs = rememberSaveableStateHolder()
  val settingsPage = rememberSaveable { mutableStateOf<Setting?>(null) }
  val view = LocalView.current
  val currentSecondary by rememberUpdatedState(secondary)
  val currentShowingPull by rememberUpdatedState(showingPull)
  val currentInbox by rememberUpdatedState(inbox)
  val currentSearching by rememberUpdatedState(searching)
  val reselect: () -> Unit = remember(inboxList, search, listState, scope, view) {
    {
      val state = when {
        currentSecondary || currentShowingPull -> null
        currentInbox -> inboxList
        currentSearching -> search.results
        else -> listState
      }
      scope.launch {
        if (state == null) view.scrollTabToTop()
        else if (state.layoutInfo.totalItemsCount > 0) state.animateScrollToItem(0)
      }
    }
  }
  val backdrop = rememberGlassBackdrop()
  val order = remember(dockLayout) { listOf(RootTab.Inbox.key) + dockLayout.order.filter { it != TabDestination.Inbox && it != TabDestination.Settings }.map { it.id } + RootTab.Settings.key }
  val needsFastTick = tab == RootTab.Chats && anyTicking
  val tickerRunning = shown && (tab == RootTab.Chats || tab == RootTab.Inbox || tab == RootTab.Pulls)
  CompositionLocalProvider(LocalFastTheme provides chatsTheme, LocalGlassBackdrop provides backdrop, LocalChatStyles provides styles, LocalDrivers provides catalog.drivers, LocalHostLabels provides hostLabels, LocalManyHosts provides (environments.size > 1)) {
    ProvideTicker(if (needsFastTick) chatsTheme.motion.timerTickMs else chatsTheme.motion.relativeTimeTickMs, running = tickerRunning) {
      Box(Modifier.fillMaxSize().background(chatsTheme.colors.screen)) {
        TabTransition(tab, order) { page ->
          val pageSurface = when (page) {
            RootTab.Chats -> FastSurface.Chats
            RootTab.Inbox -> FastSurface.Inbox
            RootTab.Pulls -> FastSurface.Pulls
            RootTab.Usage -> FastSurface.Usage
            RootTab.Settings -> FastSurface.Settings
            else -> FastSurface.Issues
          }
          val pageTheme = FastDesign.surfaceTheme(pageSurface, base.colors.isDark)
          val secondary = page != RootTab.Chats && page != RootTab.Inbox
          val inbox = page == RootTab.Inbox
          val searching = page == RootTab.Chats && search.open
          val dockPadding = if (keyboard || page == RootTab.Settings && settingsPage.value != null) 0.dp else bottom
          val source = if (page == tab) backdrop else null
          CompositionLocalProvider(LocalFastTheme provides pageTheme) {
            Box(Modifier.fillMaxSize().background(pageTheme.colors.screen)) {
              if (secondary) {
                tabs.SaveableStateProvider(page.key) {
                  CompositionLocalProvider(LocalDockPadding provides dockPadding) {
                    Box(Modifier.tabContent()) {
                      when (page) {
                        RootTab.Settings -> PageBackdrop { settings(settingsPage) }
                        RootTab.Pulls -> ReviewHub(core, environments, Modifier, shown = shown && page == tab, openThread = openThread, onStartAgent = onStartAgent)
                        RootTab.Usage -> UsageTab(core, environments, Modifier)
                        RootTab.Issues -> {
                          val uri = LocalUriHandler.current
                          IssuesScreen(rememberIssuesStore(core), environments, { _, pull ->
                            if (pull.url.startsWith("https://")) runCatching { uri.openUri(pull.url) }
                          }, openThread, Modifier, onStartAgent)
                        }
                        RootTab.Schedules -> PageBackdrop {
                          ScheduledTasksScreen(remember(core) { core.schedules(scope) }, modifier = Modifier)
                        }
                        else -> Unit
                      }
                    }
                  }
                }
              } else Backdrop(source, background = pageTheme.colors.screen) {
                if (inbox) {
                  if (pulls != null && feed != null) InboxScreen(core, inboxItems, home.visibility, pulls, feed, enabled, inboxList, batch, top, bottom, openThread, onStartAgent) { onTab(RootTab.Chats) }
                } else if (searching) {
                  if (shown) SearchResults(core, search, list, hosts, home, onSearchHit, top)
                } else if (items.isEmpty() && notStarted.isEmpty()) {
                  Box(Modifier.fillMaxSize().padding(top = top, bottom = bottom)) {
                    if (!prefs.loaded || reconnecting) Unit
                    else if (enabled.isEmpty() && environments.isNotEmpty()) {
                      EmptyState("All computers are hidden", "Enable a computer in Settings to see its chats.", Modifier.align(Alignment.Center)) {
                        FastButton("Manage computers", ButtonTone.Secondary, onManageComputers)
                      }
                    } else if (computer == null && home.selectedScope == null) HomeEmpty(enabled, onPair, onPairAgain, onManageComputers, Modifier.align(Alignment.Center))
                    else EmptyState("No matching chats", listOfNotNull(home.selectedScope?.title, hosts.firstOrNull { it.id == computer }?.label).joinToString(" · "), Modifier.align(Alignment.Center)) {
                      FastButton("Reset filters", ButtonTone.Secondary, search::reset)
                    }
                  }
                } else {
                  LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = top, bottom = bottom),
                  ) {
                    item(key = TOP_SCROLL_ANCHOR_KEY, contentType = TYPE_TOP_SCROLL_ANCHOR) { Spacer(Modifier.height(0.dp)) }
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
                          is HomeItem.Thread -> when {
                            selecting -> "selectable"
                            item.slim -> "slim"
                            else -> TYPE_THREAD
                          }
                          is HomeItem.Shelf -> TYPE_SHELF
                          is HomeItem.ShowMore -> TYPE_MORE
                        }
                      },
                    ) { index ->
                      when (val item = items[index]) {
                        is HomeItem.Divider -> SectionHeading(item.label, item.count, first = index == 0 && notStarted.isEmpty())
                        is HomeItem.Folder -> FolderHeader(item.block) { prefs.collapsed(currentHome.toggleFolderCollapse(item.block.scope.key)) }
                        is HomeItem.Preview -> PreviewToggle(item.block) { prefs.expanded(currentHome.toggleFolderShowAll(item.block.scope.key)) }
                        is HomeItem.Group -> GroupHeading(
                          item.block.name, item.block.icon, item.block.members.size, !item.block.collapsed,
                          separated = items.getOrNull(index - 1) !is HomeItem.Divider,
                          manage = { managing = groupTargets(core.groupMembers()).find { it.group.id == item.block.groupId } },
                        ) { prefs.groups(options.toggledGroupKeys.toggleGroup(item.block.collapseKey)) }
                        is HomeItem.Thread -> {
                          val row = item.row
                          val previous = items.getOrNull(index - 1)
                          val first = !item.sharesCard(previous)
                          val last = !item.sharesCard(items.getOrNull(index + 1))
                          if (first && previous is HomeItem.Thread) Spacer(Modifier.height(14.dp))
                          if (selecting) {
                            SelectableThread(row, first, last, row.ref in selected) {
                              selected = if (it) selected + row.ref else selected - row.ref
                            }
                          } else {
                            val menuOnPress = if (row.onHost) openMenu else null
                            val touch = remember(row, menuOnPress, act, swipes) {
                              Modifier.speaks(row, openThread, menuOnPress, act).swipes(row, swipes)
                            }
                            ChatRow(row, warm, openThread, menuOnPress, touch, first, last, projectArtwork,
                              item.slim, prefs.rows.computer, prefs.rows.provider, personalization)
                          }
                        }
                        is HomeItem.Shelf -> {
                          val toggle = {
                            if (item.section == HomeSection.Settled && item.expanded) settledLimit.intValue = SETTLED_FIRST_PAGE
                            shelves.toggle(item.section.name)
                            if (!item.expanded) scope.launch {
                              listState.revealShelf(item.key, with(density) { (if (item.section == HomeSection.Working) 66.dp else 44.dp).roundToPx() }, item.count)
                            }
                          }
                          if (item.section == HomeSection.Working) {
                            SectionHeading("Working", item.count, first = index == 0, modifier = Modifier.tap(onClick = toggle)) {
                              Icon(if (item.expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, Fast.colors.iconMuted, 16.dp)
                            }
                          } else {
                            if (items.getOrNull(index - 1) !is HomeItem.Shelf) Spacer(Modifier.height(16.dp))
                            ShelfHeader(item.section.name, item.count, item.expanded, toggle)
                          }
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
              }
              if (!secondary && !showingPull) {
                ChatsHeader(inbox, if (reconnecting) "Reconnecting…" else linkSubtitle(enabled), search, shown && page == tab, { actionsMenu = true },
                  Modifier.onSizeChanged { if (page == tab) headerHeight = it.height }, progress,
                ) { if (prefs.loaded) ActiveFilters(search, enabled, home) }
              }
            }
          }
        }
        val dockVisible = !searching && (tab != RootTab.Settings || settingsPage.value == null) && (!keyboard || tab == RootTab.Chats)
        val dockAlpha = animateFloatAsState(if (dockVisible) 1f else 0f, tween(160), label = "Dock")
        val dockShown by remember(dockAlpha) { derivedStateOf { dockAlpha.value > 0f } }
        if (dockVisible || dockShown) Column(
          Modifier.align(Alignment.BottomCenter).fillMaxWidth().graphicsLayer { alpha = dockAlpha.value }
            .then(if (dockVisible) Modifier else Modifier.clearAndSetSemantics {})
            .onSizeChanged { dockHeight = it.height }
            .windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 8.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          if (selecting && selected.isEmpty()) {
            Pressable({ selectMode = false }, Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(DockHeight).floatingControl()) {
              Txt("Cancel selection", Fast.type.bodyMedium, Fast.colors.primaryText)
            }
          } else if (selecting) {
            val visible = remember(items) { items.mapNotNull { (it as? HomeItem.Thread)?.row } }
            key(computer, search.projectKey, home.selectedScope?.key) {
              ThreadSelectionBar(core, selected, visible, { selected = it; selectMode = false })
            }
          } else {
            if (shown && prefs.loaded) HomeBar(core, unsent, onTryShareAgain, Modifier.padding(horizontal = 12.dp), onOpenArchived)
            FloatingDock(dockLayout, tab, inboxEnabled, inboxItems.badge, onTab, onSettings, onNewThread, reselect)
          }
        }
        if (prefs.loaded && palette) {
          val engine = remember(home, list, enabled, labs.inboxEnabled) {
            val labels = enabled.associate { it.id to it.label }
            CommandPaletteEngine(home.picker, home.visibleList.searchableRows, labels, Command.entries.filter { labs.inboxEnabled || it != Command.Inbox })
          }
          CommandPaletteSheet(true, engine, { palette = false }, { command ->
            when (command) {
              Command.NewChat -> onNewThread()
              else -> onCommand(command)
            }
            if (command == Command.SwitchHost) search.filters = true
          }, { project ->
            search.projectKey = project.key
            onTab(RootTab.Chats)
          }, openThread)
        }
        handoff?.let { HandoffSheet(core, it, { handoff = null }, { ref -> handoff = null; openThread(ref) }) }
        grouping?.let { GroupDestination(core, it) { grouping = null } }
        managing?.let { ManageGroupSheet(it, remember(core) { core.groupAccess() }) { managing = null } }
        if (shown && prefs.loaded && tab == RootTab.Chats) Filters(search, enabled, home, options.foldersMode, { mode ->
          search.projectKey = null
          prefs.collapsed(options.collapsedFolderKeys.withGroupingMode(mode))
        }) { prefs.folders(!options.foldersMode) }
        if (actionsMenu) {
          val groups = remember(catalog.groups, home) {
            catalog.groups.filterKeys { home.visibility.includes(it) }.values.distinctBy { it.groupId }
          }
          ChatActionsMenu(options.foldersMode, prefs.rows.working, groups, { actionsMenu = false }, { id ->
            actionsMenu = false
            managing = groupTargets(core.groupMembers()).find { it.group.id == id }
          }) { action ->
            actionsMenu = false
            when (action) {
              ChatAction.Commands -> palette = true
              ChatAction.Pair -> onPair()
              ChatAction.Archive -> onOpenArchived()
              ChatAction.Select -> selectMode = true
              ChatAction.Folders -> prefs.folders(!options.foldersMode)
              ChatAction.Working -> prefs.update(prefs.rows.copy(working = !prefs.rows.working))
              else -> sheet = action
            }
          }
        }
        when (sheet) {
          ChatAction.Rows -> ThreadRowOptions(prefs, home.mode, { mode ->
            search.projectKey = null
            prefs.collapsed(options.collapsedFolderKeys.withGroupingMode(mode))
          }, { sheet = null; onOpenArchived() }, { sheet = null; onPair() }, { sheet = null; palette = true }) { sheet = null }
          ChatAction.Arrange -> ArrangeThreads(items, prefs) { sheet = null }
          ChatAction.NewGroup -> {
            val members = remember(home, core) {
              home.visibleList.rows.filter { it.onHost && home.includes(it) && it.section != ThreadListSection.Settled }
                .mapNotNull { row -> core.groupMembers(row.ref).firstOrNull { it.ref == row.ref } }
            }
            NewGroupSheet(core, members) { sheet = null }
          }
          else -> Unit
        }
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
            onSelect = { menu = null; selected = setOf(opened.ref) },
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
  if (shown) seen.value = collectAsStateWithLifecycle().value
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
internal fun ConnectionStatus(label: String, modifier: Modifier = Modifier) {
  val tint = Fast.colors.foregroundMuted
  val filter = remember(tint) { ColorFilter.tint(tint) }
  Column(modifier, Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
    Image(painterResource(R.drawable.ic_stat_fast), null, Modifier.size(36.dp), colorFilter = filter)
    Txt(label, Fast.type.bodyMedium, tint)
  }
}

@Composable
@NonRestartableComposable
private fun HomeEmpty(
  environments: List<EnvironmentModel>,
  onPair: () -> Unit,
  onPairAgain: (String) -> Unit,
  manage: () -> Unit,
  modifier: Modifier,
) {
  val expired = environments.firstOrNull { it.link == LinkStatus.NeedsPairing }
  when {
    environments.isEmpty() ->
      EmptyState("No computers connected", "Pair a computer to see your projects and start a chat.", modifier) {
        FastButton("Pair a computer", ButtonTone.Primary, onClick = onPair)
      }
    expired != null && environments.none { it.link == LinkStatus.Online } ->
      EmptyState("Sign-in expired", "Pair ${expired.label} again to load its chats.", modifier) {
        FastButton("Pair again", ButtonTone.Primary, onClick = { onPairAgain(expired.origin) })
      }
    environments.any { it.link == LinkStatus.Connecting } ->
      ConnectionStatus("Connecting…", modifier)
    environments.none { it.link == LinkStatus.Online } ->
      EmptyState("Computer offline", "Check that your computer is running and connected to the network.", modifier) {
        FastButton("Manage computers", ButtonTone.Secondary, manage)
      }
    else -> EmptyState("No chats yet", "Start a chat in one of your connected projects.", modifier)
  }
}

private const val TYPE_DIVIDER = 1
private const val TYPE_THREAD = 2
private const val TYPE_SHELF = 4
private const val TYPE_MORE = 5
private const val TYPE_TOP_SCROLL_ANCHOR = 6
private const val TOP_SCROLL_ANCHOR_KEY = "top-scroll-anchor"
