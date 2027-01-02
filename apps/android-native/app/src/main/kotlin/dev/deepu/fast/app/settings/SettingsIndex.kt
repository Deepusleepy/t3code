package dev.deepu.fast.app.settings

import dev.deepu.fast.app.search.GlassSearchBar
import dev.deepu.fast.app.search.searchProgress
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

private val sections = Glyph("M4 6h1 M9 6h11 M4 12h1 M9 12h11 M4 18h1 M9 18h11")

internal enum class Setting(val title: String, val icon: Glyph, val keywords: String = "") {
  Account("T3 Account", Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0 M9 10a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M6 18a7 5 0 0 1 12 0"), "sign in T3 Connect"),
  Computers("Environments", Glyph("M3 4h18v13H3z M12 17v3 M8 20h8"), "computers connect pair address rename forget"),
  Access("Sharing & access", Glyph("M3 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M15 5a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M15 19a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M9 10.5l6 -4 M9 13.5l6 4"), "permissions clients devices"),
  Notifications("Notifications", Glyph("M4 17h16l-2 -4V9a6 6 0 0 0 -12 0v4z M10 20h4"), "alerts permission needs attention"),
  General("General", Glyphs.Settings, "language"),
  Appearance("Appearance", Glyph("M9 10V5a3 3 0 0 1 6 0v5h3a2 2 0 0 1 2 2v3H4v-3a2 2 0 0 1 2-2z M5 15v6h14v-6 M9 21v-3 M15 21v-3"), "system light dark themes liquid glass accent font text size"),
  Rows("Thread rows", Glyph("M4 7h1 M8 7h12 M4 12h1 M8 12h12 M4 17h1 M8 17h12"), "folders group project layout height swipe provider environment branch"),
  Navigation("Navigation tabs", Glyph("M3 4h18v16H3z M3 14h18 M9 14v6 M15 14v6"), "customize navigation order hide"),
  Chat("Chat", Glyphs.Message, "while agent works steer queue follow up follow-up messages actions attachments streaming haptics inactive days"),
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
  Labs("Labs", Glyph("M8 3h8 M10 3v6l-6 9q-1 3 2 3h12q3 0 2-3l-6-9V3 M8 14h8"), "Terce inbox"),
  About("About", Glyphs.HelpCircle, "version licenses help copy diagnostics report a bug crash"),
  Archive("Archive", Glyphs.Archive, "restore archived threads"),
  Pulls("Pull requests", Glyphs.PullRequest, "pulls"),
  Issues("Issues", Glyphs.AlertCircle),
  Usage("Usage", Glyphs.Usage),
  Inbox("Inbox", Glyphs.Inbox),
  Chats("Chats", Glyphs.Message, "home"),
}

internal enum class Section(val title: String? = null) {
  Destinations("Tabs"), Connections("Connections"), Preferences, Agents("Agents"), Code("Code"), Support,
}

internal data class SettingsGroup(val id: Section, val rows: List<Setting>)

internal class SettingsGroups(layout: TabLayout, inboxEnabled: Boolean = true) {
  private val destinations = layout.order.mapNotNull {
    when (it) {
      TabDestination.Chats -> Setting.Chats
      TabDestination.Usage -> Setting.Usage
      TabDestination.Inbox -> Setting.Inbox.takeIf { inboxEnabled }
      TabDestination.Pulls -> Setting.Pulls
      TabDestination.Issues -> Setting.Issues
      TabDestination.Schedules, TabDestination.Settings -> null
    }
  }
  private val overflow = destinations.filter {
    when (it) {
      Setting.Chats -> TabDestination.Chats in layout.hidden
      Setting.Usage -> TabDestination.Usage in layout.hidden
      Setting.Inbox -> TabDestination.Inbox in layout.hidden
      Setting.Pulls, Setting.Issues -> TabDestination.Pulls in layout.hidden && TabDestination.Issues in layout.hidden
      else -> false
    }
  }
  private val sections = listOf(
    SettingsGroup(Section.Connections, listOf(Setting.Account, Setting.Computers, Setting.Access, Setting.Notifications)),
    SettingsGroup(Section.Preferences, listOf(Setting.General, Setting.Appearance, Setting.Rows, Setting.Navigation, Setting.Chat, Setting.Keyboard, Setting.Voice)),
    SettingsGroup(Section.Agents, listOf(Setting.Providers, Setting.Threads, Setting.Scheduled, Setting.Tools, Setting.Widgets)),
    SettingsGroup(Section.Code, listOf(Setting.Projects, Setting.Source, Setting.Worktrees, Setting.Diffs)),
    SettingsGroup(Section.Support, listOf(Setting.Maintenance, Setting.Labs, Setting.About, Setting.Archive)),
  )
  private val groups = listOf(SettingsGroup(Section.Destinations, destinations)) + sections
  private val browse = if (overflow.isEmpty()) sections else listOf(SettingsGroup(Section.Destinations, overflow)) + sections
  private val searchable = buildMap {
    for ((id, rows) in groups) for (row in rows) {
      put(row, "${id.title.orEmpty()} ${row.title} ${row.keywords}".lowercase())
    }
  }

  fun filter(query: String): List<SettingsGroup> {
    if (query.isBlank()) return browse
    val terms = query.lowercase().split(' ', '\t', '\n', '\r').filter(String::isNotEmpty)
    return groups.mapNotNull { group ->
      val matches = group.rows.filter { row ->
        val text = searchable.getValue(row)
        terms.all { it in text }
      }
      if (matches.isEmpty()) null else group.copy(rows = matches)
    }
  }
}

@Composable
internal fun SettingsIndex(
  layout: TabLayout,
  mode: String?,
  computerCount: Int,
  notificationsReady: Boolean,
  onBack: () -> Unit,
  connected: Boolean = false,
  pushed: Boolean = false,
  initiallySearching: Boolean = false,
  action: (Setting) -> (() -> Unit)?,
) {
  val compact = LocalConfiguration.current.screenHeightDp < 600
  val field = rememberTextFieldState()
  var searching by rememberSaveable { mutableStateOf(initiallySearching) }
  val progress = searchProgress(searching) { field.clearText() }
  val searchVisible by remember(progress) { derivedStateOf { progress.value > 0f } }
  val active = searching || searchVisible
  val inboxEnabled = LocalFastLabs.current.inboxEnabled
  val baseGroups = remember(layout, inboxEnabled) { SettingsGroups(layout, inboxEnabled) }
  val groups by remember(baseGroups) {
    derivedStateOf(structuralEqualityPolicy()) { baseGroups.filter(field.text.toString()) }
  }
  val close = { searching = false }
  val list = rememberLazyListState()
  val results = rememberLazyListState()
  val scope = rememberCoroutineScope()
  Column(Modifier.fillMaxSize().background(settingsCanvas)) {
    val top = SettingsChrome(root = true, overlay = true) {
      Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (active) {
          GlassSearchBar(field.text.toString(), field::setTextAndPlaceCursorAtEnd, "Search settings",
            searching, progress, close, paddedAnchor = true)
        } else {
          if (pushed) GlassAction(Glyphs.ChevronLeft, "Back", onBack)
          Txt("Settings", FastDesign.rootTitle, Fast.colors.foreground,
            Modifier.weight(1f).padding(start = 6.dp).semantics { heading() }, maxLines = 1)
          GlassBlurBand(GlassStyle.Control) { band ->
            Row(band, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Box {
                var menu by remember { mutableStateOf(false) }
                GlassAction(sections, "Settings sections", { menu = true })
                FastMenu(menu, { menu = false }) {
                  groups.forEachIndexed { index, group ->
                    FastMenuItem(group.id.title ?: group.id.name) {
                      menu = false
                      scope.launch { list.scrollToItem(index) }
                    }
                  }
                  if (!pushed) FastMenuItem("Back") { menu = false; onBack() }
                }
              }
              GlassAction(Glyphs.Search, "Search settings", { searching = true })
            }
          }
        }
      }
    }
    LaunchedEffect(searching) {
      if (searching) snapshotFlow { field.text }.drop(1).collect { results.scrollToItem(0) }
    }
    LazyColumn(
      Modifier.fillMaxSize().padding(bottom = LocalDockPadding.current)
        .consumeWindowInsets(PaddingValues(bottom = LocalDockPadding.current)).imePadding().navigationBarsPadding(),
      state = if (active) results else list,
      contentPadding = PaddingValues(Fast.space.gutter, top + 8.dp, Fast.space.gutter, 24.dp),
      verticalArrangement = Arrangement.spacedBy(if (compact) 16.dp else 24.dp),
    ) {
      if (groups.isEmpty()) item(key = "empty", contentType = "empty") { Txt("No matching settings", Fast.type.body, Fast.colors.foregroundMuted) }
      for ((id, rows) in groups) item(key = id, contentType = "group") {
        SettingsCard(header = id.title) {
          rows.forEachIndexed { index, row ->
            if (index != 0) SettingDivider(46.dp)
            val ready = when (row) {
              Setting.Notifications -> notificationsReady
              Setting.Appearance, Setting.Diffs, Setting.Labs -> mode != null
              else -> true
            }
            SettingRow(
              row.title, compact = compact,
              leading = { Icon(row.icon, Fast.colors.icon, 19.dp, strokeWidth = 1.7f) },
              value = when (row) {
                Setting.Account -> if (connected) "Connected" else "Sign in"
                Setting.Appearance -> mode
                Setting.Computers -> computerCount.toString()
                else -> null
              },
              onClick = if (ready) remember(row, action) { action(row) } else null,
            )
          }
        }
      }
      if (!active) item(key = "version", contentType = "version") {
        TerceBrand(appVersion(), Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
      }
    }
  }
}
