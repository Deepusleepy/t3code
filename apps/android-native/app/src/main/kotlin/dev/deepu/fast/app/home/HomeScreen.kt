package dev.deepu.fast.app.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.PerfMarksList
import dev.deepu.fast.app.actions.ActionBar
import dev.deepu.fast.app.actions.ActionNotes
import dev.deepu.fast.app.actions.RowMenu
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.deepu.fast.app.ui.BottomNav
import dev.deepu.fast.app.ui.NavTab
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalHostLabels
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.ShelfHeader
import dev.deepu.fast.app.ui.ShowMoreFooter
import dev.deepu.fast.app.ui.ThreadCardRow
import dev.deepu.fast.app.ui.ThreadSlimRow
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core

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

fun homeItems(list: ThreadListModel, expandedShelves: Set<String>, settledLimit: Int): List<HomeItem> {
  val items = ArrayList<HomeItem>()
  for (section in ThreadListSection.entries) {
    val rows = list.section(section)
    val count = if (section == ThreadListSection.Settled) list.shelf.total else rows.size
    if (count == 0) continue
    when (section) {
      ThreadListSection.Unsent -> {
        items += HomeItem.Divider("Not confirmed")
        rows.mapTo(items) { HomeItem.Thread(it, slim = false) }
      }
      ThreadListSection.Pinned, ThreadListSection.Active -> rows.mapTo(items) { HomeItem.Thread(it, slim = false) }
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

@Composable
fun HomeScreen(
  core: T3Core,
  warm: WarmHandles,
  listState: LazyListState,
  onOpen: (ThreadRef) -> Unit,
  onOpenUnsupported: (title: String) -> Unit,
  onPair: () -> Unit,
  onOpenArchived: () -> Unit,
  unsent: UnsentThreads,
  onNewThread: (full: Boolean) -> Unit,
  onSettings: () -> Unit,
) {
  val theme = Fast.theme
  val list by core.threads.collectAsStateWithLifecycle()
  val notStarted by core.unsent.collectAsStateWithLifecycle()
  val actions by core.actions.collectAsState()
  var notes by remember(core) { mutableStateOf<ActionNotes?>(null) }
  var menu by remember { mutableStateOf<ThreadRef?>(null) }
  val openMenu: (ThreadRef) -> Unit = remember { { ref -> menu = ref } }
  val environments by core.environments.collectAsState()
  val shelves = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val settledLimit = rememberSaveable { mutableIntStateOf(SETTLED_FIRST_PAGE) }
  val settledExpanded = ThreadListSection.Settled.name in shelves.value
  LaunchedEffect(core, settledExpanded, settledLimit.intValue) {
    core.settledDemand(if (settledExpanded) settledLimit.intValue else 0)
  }
  val items = remember(list, shelves.value, settledLimit.intValue) { homeItems(list, shelves.value, settledLimit.intValue) }
  val anyTicking = remember(items) { items.any { it.ticks() } }
  val currentOpenUnsupported by rememberUpdatedState(onOpenUnsupported)
  val currentOpen by rememberUpdatedState(onOpen)
  val currentSettings by rememberUpdatedState(onSettings)
  val hostLabels = remember(environments) {
    if (environments.none { it.label != it.hostLabel }) emptyMap() else environments.associate { it.id to it.label }
  }
  val openThread: (ThreadRef) -> Unit = remember { { ref -> currentOpen(ref) } }
  CompositionLocalProvider(LocalHostLabels provides hostLabels, LocalManyHosts provides (environments.size > 1)) {
    ProvideTicker(if (anyTicking) theme.motion.timerTickMs else theme.motion.relativeTimeTickMs) {
      Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(theme.colors.header)) {
          AppBar(
            title = "Fast",
            subtitle = linkSubtitle(environments),
            subtitleAccent = false,
            onBack = null,
          ) {
            if (environments.isNotEmpty()) IconButton(Glyphs.Archive, "Archived threads", onClick = onOpenArchived)
            IconButton(Glyphs.Link, "Pair a host", onClick = onPair)
          }
          Box(Modifier.weight(1f).fillMaxWidth().background(theme.colors.screen)) {
            if (items.isEmpty() && notStarted.isEmpty()) {
              HomeEmpty(environments, onPair, Modifier.align(Alignment.Center))
            } else {
              LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = theme.size.fabHeight + theme.space.gutter * 2),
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
                      val menuOnPress = if (item.row.onHost) openMenu else null
                      if (item.slim) ThreadSlimRow(item.row, warm = warm, onOpen = openThread, onLongPress = menuOnPress)
                      else ThreadCardRow(item.row, warm = warm, onOpen = openThread, onLongPress = menuOnPress)
                    }
                    is HomeItem.Shelf ->
                      ShelfHeader(shelfLabels.getValue(item.section), item.count, item.expanded) {
                        if (item.section == ThreadListSection.Settled && item.expanded) settledLimit.intValue = SETTLED_FIRST_PAGE
                        shelves.toggle(item.section.name)
                      }
                    is HomeItem.ShowMore ->
                      ShowMoreFooter(item.count, loading = item.loading, failed = item.failed) {
                        core.retryOlderSettled()
                        if (!item.failed) settledLimit.intValue += SETTLED_PAGE
                      }
                  }
                }
              }
            }
            if (actions.actions.isNotEmpty() || notes?.issued != null) {
              val activeNotes = notes ?: remember(core) { ActionNotes(core) }
              ActionBar(
                core,
                activeNotes,
                Modifier.align(Alignment.BottomCenter).padding(start = theme.space.gutter, end = theme.space.gutter, bottom = theme.size.fabHeight + theme.space.gutter * 2),
              )
            }
            if (environments.isNotEmpty()) {
              NewThreadFab(
                onOpen = onNewThread,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = theme.space.gutter, bottom = theme.space.gutter),
              )
            }
          }
          if (environments.isNotEmpty()) {
            BottomNav(
              remember {
                listOf(
                  NavTab("Chats", Glyphs.Message) {},
                  NavTab("Pulls", Glyphs.PullRequest) { currentOpenUnsupported("Pull requests") },
                  NavTab("Usage", Glyphs.Usage) { currentOpenUnsupported("Usage") },
                  NavTab("Settings", Glyphs.Settings) { currentSettings() },
                )
              },
              selected = 0,
            )
          } else {
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).fillMaxWidth().background(theme.colors.screen))
          }
        }
        val shown = menu?.let(list::rowOf)
        if (shown != null) {
          RowMenu(
            shown,
            archived = false,
            onPick = { command ->
              val activeNotes = notes ?: ActionNotes(core).also { notes = it }
              activeNotes.perform(shown.ref, command, shown.title)
              menu = null
            },
            onClose = { menu = null },
          )
        }
        if (BuildConfig.BENCH_BUILD) PerfMarksList(list)
      }
    }
  }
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
private fun NewThreadFab(onOpen: (full: Boolean) -> Unit, modifier: Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  PressFade(
    onClick = { onOpen(false) },
    onLongClick = { onOpen(true) },
    longClickLabel = "Open the whole page",
    modifier =
      modifier
        .height(theme.size.fabHeight)
        .background(colors.primary, theme.radius.fabShape)
        .padding(horizontal = theme.space.gutter),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      Icon(Glyphs.Pencil, colors.primaryForeground, theme.size.icon)
      Txt("New thread", theme.type.footnoteMedium, colors.primaryForeground, maxLines = 1)
    }
  }
}

private const val TYPE_DIVIDER = 1
private const val TYPE_CARD = 2
private const val TYPE_SLIM = 3
private const val TYPE_SHELF = 4
private const val TYPE_MORE = 5
private const val TYPE_TOP_SCROLL_ANCHOR = 6
private const val TOP_SCROLL_ANCHOR_KEY = "top-scroll-anchor"
