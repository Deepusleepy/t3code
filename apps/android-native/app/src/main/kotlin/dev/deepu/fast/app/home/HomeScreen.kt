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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.ui.Choice
import dev.deepu.fast.app.ui.ChoiceSheet
import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.EnvironmentSummary
import dev.deepu.fast.app.ui.BottomNav
import dev.deepu.fast.app.ui.NavTab
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.thread.MutableSetHolder
import dev.deepu.fast.app.thread.stringSetSaver
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.ShelfHeader
import dev.deepu.fast.app.ui.ShowMoreFooter
import dev.deepu.fast.app.ui.ThreadCardRow
import dev.deepu.fast.app.ui.ThreadSlimRow
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection

@Immutable
sealed interface HomeItem {
  val key: String

  data class Divider(val label: String) : HomeItem {
    override val key = "divider:$label"
  }

  data class Thread(val row: ThreadListRow, val slim: Boolean) : HomeItem {
    override val key = "thread:${row.ref.environmentId.value}/${row.ref.threadId.value}"
  }

  data class Shelf(val section: ThreadListSection, val count: Int, val expanded: Boolean) : HomeItem {
    override val key = "shelf:$section"
  }

  data class ShowMore(val count: Int) : HomeItem {
    override val key = "more"
  }
}

private val shelfLabels =
  mapOf(ThreadListSection.Working to "Working", ThreadListSection.Snoozed to "Snoozed", ThreadListSection.Settled to "Settled")

const val SETTLED_FIRST_PAGE = 10
const val SETTLED_PAGE = 25

fun homeItems(rows: List<ThreadListRow>, expandedShelves: Set<String>, settledLimit: Int): List<HomeItem> {
  val bySection = rows.groupBy { it.section }
  val items = ArrayList<HomeItem>(rows.size + 8)
  for (section in ThreadListSection.entries) {
    val sectionRows = bySection[section].orEmpty()
    if (sectionRows.isEmpty()) continue
    when (section) {
      ThreadListSection.Unsent -> {
        items += HomeItem.Divider("Unsent")
        sectionRows.mapTo(items) { HomeItem.Thread(it, slim = false) }
      }
      ThreadListSection.Pinned, ThreadListSection.Active -> sectionRows.mapTo(items) { HomeItem.Thread(it, slim = false) }
      ThreadListSection.Working, ThreadListSection.Snoozed, ThreadListSection.Settled -> {
        val expanded = section.name in expandedShelves
        items += HomeItem.Shelf(section, sectionRows.size, expanded)
        if (expanded) {
          val slim = section != ThreadListSection.Working
          val shown = if (section == ThreadListSection.Settled) sectionRows.take(settledLimit) else sectionRows
          shown.mapTo(items) { HomeItem.Thread(it, slim) }
          if (shown.size < sectionRows.size) items += HomeItem.ShowMore(minOf(SETTLED_PAGE, sectionRows.size - shown.size))
        }
      }
    }
  }
  return items
}

private fun RowStatus.ticks() = this == RowStatus.Working || this == RowStatus.Preparing || this == RowStatus.Waiting

@Composable
fun HomeScreen(
  client: FastClient,
  listState: LazyListState,
  onOpen: (ThreadRef) -> Unit,
  onOpenWeb: (environment: EnvironmentId, path: String, title: String) -> Unit,
  onPair: () -> Unit,
) {
  val theme = Fast.theme
  val list by client.threadList.collectAsStateWithLifecycle()
  val environments by client.environments.collectAsStateWithLifecycle()
  val shelves = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val settledLimit = rememberSaveable { mutableIntStateOf(SETTLED_FIRST_PAGE) }
  val items = remember(list.rows, shelves.value, settledLimit.intValue) { homeItems(list.rows, shelves.value, settledLimit.intValue) }
  val anyTicking = remember(list.rows) { list.rows.any { it.status.ticks() } }
  val currentOpen by rememberUpdatedState(onOpen)
  val prefetch: (ThreadRef) -> Unit = remember(client) { client::prefetch }
  val openThread: (ThreadRef) -> Unit = remember { { ref -> currentOpen(ref) } }
  val currentEnvironments by rememberUpdatedState(environments)
  val currentOpenWeb by rememberUpdatedState(onOpenWeb)
  var choosing by remember { mutableStateOf<WebTarget?>(null) }
  val requestWeb: (String, String) -> Unit = remember {
    { path, title ->
      val all = currentEnvironments
      if (all.size == 1) currentOpenWeb(all[0].id, path, title) else if (all.size > 1) choosing = WebTarget(path, title)
    }
  }
  ProvideTicker(if (anyTicking) theme.motion.timerTickMs else theme.motion.relativeTimeTickMs) {
    Box(Modifier.fillMaxSize()) {
      Column(Modifier.fillMaxSize().background(theme.colors.header)) {
        AppBar(
          title = "Fast",
          subtitle =
            when (list.sync) {
              SyncState.Connecting -> "Connecting…"
              SyncState.CatchingUp -> "Syncing threads…"
              SyncState.Offline -> "You are offline"
              SyncState.Failed -> "Not connected"
              SyncState.Cached, SyncState.Live -> null
            },
          subtitleAccent = list.sync == SyncState.CatchingUp,
          onBack = null,
        ) {
          IconButton(Glyphs.Link, "Pair a host", onClick = onPair)
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(theme.colors.screen)) {
          if (items.isEmpty()) {
            HomeEmpty(environments, list.sync, onPair, Modifier.align(Alignment.Center))
          } else {
            LazyColumn(
              state = listState,
              modifier = Modifier.fillMaxSize(),
              contentPadding = PaddingValues(bottom = theme.size.fabHeight + theme.space.gutter * 2),
            ) {
              item(key = TOP_SPACER_KEY, contentType = TYPE_TOP) { Spacer(Modifier.height(theme.space.listTop)) }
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
                    if (item.slim) ThreadSlimRow(item.row, onPrefetch = prefetch, onOpen = openThread)
                    else ThreadCardRow(item.row, onPrefetch = prefetch, onOpen = openThread)
                  }
                  is HomeItem.Shelf ->
                    ShelfHeader(shelfLabels.getValue(item.section), item.count, item.expanded) { shelves.toggle(item.section.name) }
                  is HomeItem.ShowMore -> ShowMoreFooter(item.count) { settledLimit.intValue += SETTLED_PAGE }
                }
              }
            }
          }
          if (environments.isNotEmpty()) {
            NewThreadFab(
              onClick = { requestWeb("/", "New thread") },
              modifier = Modifier.align(Alignment.BottomEnd).padding(end = theme.space.gutter, bottom = theme.space.gutter),
            )
          }
        }
        if (environments.isNotEmpty()) {
          BottomNav(
            remember {
              listOf(
                NavTab("Chats", Glyphs.Message) {},
                NavTab("Pulls", Glyphs.PullRequest) { requestWeb("/pull-requests", "Pull requests") },
                NavTab("Usage", Glyphs.Usage) { requestWeb("/usage", "Usage") },
                NavTab("Settings", Glyphs.Settings) { requestWeb("/settings", "Settings") },
              )
            },
            selected = 0,
          )
        } else {
          Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).fillMaxWidth().background(theme.colors.screen))
        }
      }
      val target = choosing
      if (target != null) {
        ChoiceSheet(
          title = "Open ${target.title} on",
          choices = remember(environments) { environments.map { Choice(it.id.value, it.label, it.origin, it.connection.tone(theme.colors)) } },
          onPick = { choice ->
            choosing = null
            currentOpenWeb(EnvironmentId(choice.key), target.path, target.title)
          },
          onDismiss = { choosing = null },
        )
      }
    }
  }
}

@Immutable
private data class WebTarget(val path: String, val title: String)

private fun ConnectionStatus.tone(colors: FastColors) =
  when (this) {
    ConnectionStatus.Connected -> colors.statusDone
    ConnectionStatus.Connecting, ConnectionStatus.Reconnecting -> colors.statusAmber
    ConnectionStatus.Offline, ConnectionStatus.AuthExpired -> colors.statusRose
  }

@Composable
private fun HomeEmpty(environments: List<EnvironmentSummary>, sync: SyncState, onPair: () -> Unit, modifier: Modifier) {
  when {
    environments.isEmpty() ->
      EmptyState("No environments connected", "Add an environment to load projects and start coding sessions.", modifier) {
        FastButton("Add environment", ButtonTone.Primary, onClick = onPair)
      }
    environments.all { it.connection == ConnectionStatus.AuthExpired } ->
      EmptyState("Sign-in expired", "Pair this environment again to load its threads.", modifier) {
        FastButton("Pair again", ButtonTone.Primary, onClick = onPair)
      }
    sync == SyncState.Offline || sync == SyncState.Failed || environments.all { it.connection.unreachable } ->
      EmptyState("Environment unavailable", "The saved environment is offline. Check that it is running and reachable.", modifier)
    sync == SyncState.Live ->
      EmptyState("No threads yet", "Create a task to start a new coding runtime in one of your connected projects.", modifier)
    else -> EmptyState("Loading threads", "Loading projects and threads from the saved environment.", modifier)
  }
}

private val ConnectionStatus.unreachable
  get() = this == ConnectionStatus.Offline || this == ConnectionStatus.AuthExpired || this == ConnectionStatus.Reconnecting

@Composable
private fun NewThreadFab(onClick: () -> Unit, modifier: Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  PressFade(
    onClick = onClick,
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

private const val TOP_SPACER_KEY = "home-top"
private const val TYPE_TOP = 0
private const val TYPE_DIVIDER = 1
private const val TYPE_CARD = 2
private const val TYPE_SLIM = 3
private const val TYPE_SHELF = 4
private const val TYPE_MORE = 5
