package dev.deepu.fast.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*

internal enum class Setting(val title: String, val icon: Glyph, val keywords: String = "") {
  Account("T3 Account", Glyphs.Person, "sign in T3 Connect"),
  Computers("Computers", Glyph("M3 4h18v13H3z M12 17v3 M8 20h8"), "connect pair address rename forget"),
  Access("Sharing & access", Glyphs.Shield, "permissions clients devices"),
  Notifications("Notifications", Glyph("M4 17h16l-2 -4V9a6 6 0 0 0 -12 0v4z M10 20h4"), "alerts permission needs attention"),
  General("General", Glyphs.Settings, "language"),
  Appearance("Appearance", Glyphs.Eye, "system light dark themes liquid glass accent font text size"),
  Rows("Thread rows", Glyphs.Queue, "folders group project"),
  Navigation("Navigation tabs", Glyph("M3 4h18v16H3z M3 14h18 M9 14v6 M15 14v6"), "customize order hide"),
  Chat("Chat", Glyphs.Message, "while agent works steer queue follow up messages"),
  Keyboard("Keyboard", Glyph("M2 5h20v14H2z M6 9h1 M10 9h1 M14 9h1 M18 9h.1 M7 15h10")),
  Voice("Voice", Glyph("M9 5a3 3 0 0 1 6 0v6a3 3 0 0 1 -6 0z M5 10a7 7 0 0 0 14 0 M12 17v4"), "dictation read aloud speech"),
  Providers("Providers", Glyphs.Robot, "models"),
  Threads("Threads", Glyphs.Queue, "auto settle after inactivity inactive days merge"),
  Scheduled("Scheduled tasks", Glyphs.Clock, "schedules"),
  Tools("Tools", Glyphs.Tool, "MCP servers"),
  Widgets("Home Screen widgets", Glyph("M3 3h7v7H3z M14 3h7v7h-7z M3 14h18v7H3z")),
  Projects("Projects", Glyphs.Folder),
  Source("Source control & issues", Glyphs.PullRequest, "git pull requests workflows"),
  Worktrees("Worktrees", Glyph("M6 3v18 M6 15c0 -6 12 0 12 -10 M16 3h4v4h-4z"), "workspace checkout"),
  Diffs("Diffs", Glyphs.Changes, "code font text size"),
  Maintenance("Maintenance", Glyphs.Refresh, "reset local data"),
  Labs("Labs", Glyphs.Sparkle, "fast inbox quick compose"),
  About("About", Glyphs.HelpCircle, "version licenses help copy diagnostics report a bug crash"),
  Archive("Archive", Glyphs.Archive, "restore archived threads"),
  Pulls("Pull requests", Glyphs.PullRequest),
  Issues("Issues", Glyphs.AlertCircle),
  Usage("Usage", Glyphs.Usage),
  Inbox("Inbox", Glyphs.Inbox),
}

internal fun settingsGroups(layout: TabLayout, query: String): List<Pair<String, List<Setting>>> {
  val overflow = layout.moreDestinations.mapNotNull {
    when (it) {
      TabDestination.Usage -> Setting.Usage
      TabDestination.Inbox -> Setting.Inbox
      TabDestination.Pulls -> Setting.Pulls.takeUnless { TabDestination.Issues in layout.visible }
      TabDestination.Issues -> Setting.Issues.takeUnless { TabDestination.Pulls in layout.visible }
      else -> null
    }
  }
  val groups = listOf(
    "" to overflow,
    "Connections" to listOf(Setting.Account, Setting.Computers, Setting.Access, Setting.Notifications),
    "" to listOf(Setting.General, Setting.Appearance, Setting.Rows, Setting.Navigation, Setting.Chat, Setting.Keyboard, Setting.Voice),
    "Agents" to listOf(Setting.Providers, Setting.Threads, Setting.Scheduled, Setting.Tools, Setting.Widgets),
    "Code" to listOf(Setting.Projects, Setting.Source, Setting.Worktrees, Setting.Diffs),
    "" to listOf(Setting.Maintenance, Setting.Labs, Setting.About, Setting.Archive),
  )
  val terms = query.trim().split(Regex("\\s+"))
  return groups.mapNotNull { (name, rows) ->
    val matches = rows.filter { row ->
      val text = "$name ${row.title} ${row.keywords}"
      terms.all { text.contains(it, ignoreCase = true) }
    }
    if (matches.isEmpty()) null else name to matches
  }
}

@Composable
internal fun SettingsIndex(
  layout: TabLayout,
  mode: String?,
  computerCount: Int,
  notificationsReady: Boolean,
  onBack: () -> Unit,
  open: (Setting) -> Unit,
) {
  val field = rememberTextFieldState()
  var searching by rememberSaveable { mutableStateOf(false) }
  val focus = remember { FocusRequester() }
  val groups = remember(layout, field.text) { settingsGroups(layout, field.text.toString()) }
  val close = { field.clearText(); searching = false }
  BackHandler(searching) { close() }
  Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    if (searching) {
      Row(Modifier.statusBarsPadding().padding(start = Fast.space.gutter, top = 6.dp, bottom = 6.dp)) {
        Field(field, "Search settings", Modifier.weight(1f).focusRequester(focus), label = "Search settings")
        IconButton(Glyphs.Close, "Cancel search", close)
      }
      LaunchedEffect(Unit) { focus.requestFocus() }
    } else {
      AppBar("Settings", null, onBack) { IconButton(Glyphs.Search, "Search settings", { searching = true }) }
    }
    val list = rememberLazyListState()
    val results = rememberLazyListState()
    LaunchedEffect(field.text) { if (searching) results.scrollToItem(0) }
    LazyColumn(
      Modifier.fillMaxSize().navigationBarsPadding().imePadding(),
      state = if (searching) results else list,
      contentPadding = PaddingValues(horizontal = Fast.space.gutter, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
      if (groups.isEmpty()) item { Txt("No matching settings", Fast.type.body, Fast.colors.foregroundMuted) }
      for ((title, rows) in groups) item(key = rows.first().title) {
        GroupedCard(header = title.ifEmpty { null }) {
          rows.forEachIndexed { index, row ->
            if (index != 0) GroupedDivider()
            val ready = when (row) {
              Setting.Notifications -> notificationsReady
              Setting.Appearance, Setting.Diffs, Setting.Labs -> mode != null
              else -> true
            }
            GroupedRow(
              row.title,
              leading = { Icon(row.icon, Fast.colors.icon, 20.dp) },
              value = when (row) {
                Setting.Appearance -> mode
                Setting.Computers -> computerCount.toString()
                else -> null
              },
              onClick = if (ready) { { open(row) } } else null,
            )
          }
        }
      }
    }
  }
}
