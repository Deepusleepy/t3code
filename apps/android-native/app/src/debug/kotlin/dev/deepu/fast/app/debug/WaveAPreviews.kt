package dev.deepu.fast.app.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.home.*
import dev.deepu.fast.app.inbox.*
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.search.HomeSearch
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.*

@Composable
fun WaveAPreview(state: String, dark: Boolean, glass: Boolean) {
  val inbox = state == "05_inbox"
  FastDesign.Theme(if (inbox) FastSurface.Inbox else FastSurface.Chats, dark) {
    val type = Fast.type
    val canvas = Fast.colors.screen
    val top = appBarTop() + 60.dp
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 8.dp
    val search = remember(state) { HomeSearch().apply { open = state == "search_ime" } }
    CompositionLocalProvider(LocalChatStyles provides remember(type) { ChatStyles(type) }) {
      ProvideTicker(60000, running = false) {
        GlassBackdropHost(rememberGlassEnvironment(glass), Modifier.fillMaxSize().background(canvas),
          backdropModifier = { Modifier.rootEdges(canvas, top, bottom + 70.dp, bottom + 42.dp) },
          backdrop = {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = if (state == "04_chats_shelves") top - 12.dp else top, bottom = bottom + 70.dp)) {
              if (inbox) SampleInbox() else SampleChats(state == "04_chats_shelves")
            }
          }) {
          HeaderGuard(canvas, top, thread = false)
          ChatsHeader(inbox, null, search, true, {})
          if (!search.open) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = bottom)) {
            FloatingDock(TabLayout.Default, if (inbox) RootTab.Inbox else RootTab.Chats, true, 9, true, {}, {}, {}, {})
          }
          when (state) {
            "02_chats_filter" -> SampleFilters()
            "03_chats_groups" -> ChatActionsMenu(false, true,
              listOf(NamedGroup("launch", "Android launch", "rocket"), NamedGroup("billing", "Billing")), {}, {}, {})
          }
        }
      }
    }
  }
}

@Composable
private fun SampleFilters() {
  AnchoredMenu(252.dp, 74.dp, {}) {
    MenuHeading("Computer")
    for (name in listOf("All computers", "MacBook Pro", "Studio PC")) {
      FastMenuItem(name, name == "All computers", leading = { ComputerIcon(name) }) {}
    }
    MenuHeading("Project", divider = true)
    FastMenuItem("All projects", true, leading = { Icon(Glyphs.Folder, Fast.colors.glassMuted, 19.dp) }) {}
    for (name in listOf("mobile-app", "perf-app", "billing-api", "ingest", "docs", "web-dashboard")) {
      FastMenuItem(name, leading = { ProjectChip(name, size = 19.dp) }) {}
    }
  }
}

@Composable
private fun SampleChats(shelves: Boolean) {
  val now = LocalTicker.current.coarse.value
  @Composable
  fun chat(title: String, project: String, first: Boolean, last: Boolean, minutes: Int,
    status: RowStatus = RowStatus.Idle, compact: Boolean = false, unread: Boolean = false) {
    val updated = now - minutes * 60000L
    val laptop = minutes % 2 == 0
    val row = ThreadListRow(
      ThreadRef(EnvironmentId(if (laptop) "portable" else "desktop"), ThreadId(title)),
      ThreadListSection.Active, title, title, ProjectId(project), project,
      if (laptop) "MacBook Pro" else "Studio PC", if (laptop) "claude" else "codex", null,
      status, updated, updated, null, null, false, unread, null, null, null,
    )
    ChatRowContent(row, Modifier.groupRow(first, last, if (compact) 14.dp else 46.dp), compact = compact)
  }
  if (shelves) {
    chat("Release notes generator", "docs", false, true, 6, RowStatus.Working)
    GroupHeading("Billing", null, 2, true, true, {}) {}
    chat("Invoice PDF rendering", "billing-api", false, false, 21, compact = true)
    chat("Stripe webhook retries", "billing-api", false, true, 32, compact = true)
    SectionHeading("Recent", 4)
    chat("Usage chart redesign", "web-dashboard", true, false, 121, unread = true)
    chat("Model comparison notes", "", false, false, 1141, unread = true)
    chat("Single-screen analytics dashboard", "web-dashboard", false, false, 2880)
    chat("ingest-dev", "ingest", false, true, 2881)
    Spacer(Modifier.height(16.dp))
    ShelfHeader("Snoozed", 8, false) {}
    ShelfHeader("Settled", 301, false) {}
  } else {
    SectionHeading("Pinned", 5, first = true)
    chat("Resume interrupted uploads", "mobile-app", true, false, 8, RowStatus.Approval)
    chat("Billing API main", "billing-api", false, true, 297, RowStatus.Working)
    GroupHeading("Android launch", "rocket", 3, true, true, {}) {}
    chat("Performance-first app rebuild", "perf-app", false, false, 6, RowStatus.Input)
    chat("Offline sync for the mobile app", "mobile-app", false, false, 20, unread = true)
    chat("Play Store release build", "mobile-app", false, true, 5, RowStatus.Working)
    SectionHeading("Working", 2)
    chat("Ingest pipeline", "ingest", true, false, 9, RowStatus.Working)
    chat("Release notes generator", "docs", false, true, 6, RowStatus.Working)
    GroupHeading("Billing", null, 2, true, true, {}) {}
    chat("Invoice PDF rendering", "billing-api", false, false, 21, compact = true)
    chat("Stripe webhook retries", "billing-api", false, true, 32, compact = true)
  }
}

@Composable
private fun SampleInbox() {
  val now = LocalTicker.current.coarse.value
  val requests = listOf("Sign in to GitHub" to Glyphs.Link, "Run sync queue tests" to Glyphs.Terminal,
    "Edit 3 files" to Glyphs.ComposeFrame, "Review a guest message" to inboxPeople,
    "Read outside workspace" to inboxFolder, "Link a machine" to Laptop,
    "Run pre-push hooks" to Glyphs.Terminal, "Answer 2 questions" to Glyphs.Message,
    "Benchmark ingest" to Glyphs.Terminal)
  val minutes = listOf(8, 6, 5, 3, 2, 2, 1, 1, 1)
  SectionHeading("Waiting on you", requests.size, first = true)
  requests.forEachIndexed { index, (title, glyph) ->
    Box(Modifier.groupRow(index == 0, index == requests.lastIndex, inboxTextInset)) {
      InboxTitle(title, null, now - minutes[index] * 60000L, false, glyph) {}
    }
  }
  SectionHeading("Failed", 2)
  Box(Modifier.groupRow(true, false, inboxTextInset)) {
    InboxTitle("Audit retry policies by provider", "3 of 41 tests failed in RetryPolicyTest", now - 1200000, false, inboxRetry) {}
  }
  Box(Modifier.groupRow(false, true, inboxTextInset)) {
    InboxTitle("Disk space cleanup audit", "The worker ran out of space", now - 1500000, false, inboxRetry) {}
  }
}
