package dev.deepu.fast.app.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.changes.*
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.files.EntryRow
import dev.deepu.fast.app.files.FilesHeader
import dev.deepu.fast.app.git.GitMenu
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.dock.DockHeight
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.pulls.MergeButton
import dev.deepu.fast.app.pulls.AgentActions
import dev.deepu.fast.app.pulls.LabelHeading
import dev.deepu.fast.app.pulls.PullStatusCard
import dev.deepu.fast.app.pulls.PullSummary
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.terminal.SessionHeading
import dev.deepu.fast.app.terminal.TerminalAction
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import dev.deepu.fast.app.terminal.SessionRow
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.changes.*
import dev.deepu.fast.core.domain.DiffFile
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.files.FileEntry
import dev.deepu.fast.core.files.SourceText
import dev.deepu.fast.core.git.GitStatus
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*

@Composable
internal fun previewDockEdges(visible: Boolean): Modifier {
  if (!visible) return Modifier
  val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  return Modifier.consumeWindowInsets(PaddingValues(bottom = nav + DockHeight + 8.dp))
}

private const val workspaceTitle = "Offline sync for the mobile app"
private val environment = EnvironmentId("demo")
private val project = ProjectId("mobile")

@Composable
fun WaveD1Preview(state: String, dark: Boolean, glass: Boolean) {
  val peer = when (state) {
    "b6_pulls_partial", "21_pulls" -> ReviewPeer.Pulls
    "23_issues" -> ReviewPeer.Issues
    "24_workflows" -> ReviewPeer.Workflows
    else -> null
  }
  val surface = when (state) {
    "b6_pulls_partial", "21_pulls" -> FastSurface.Pulls
    "22_pull_detail", "23_issues", "24_workflows" -> FastSurface.Issues
    else -> FastSurface.Thread
  }
  key(state, dark, glass) {
    FastDesign.Theme(surface, dark) {
      GlassBackdropHost(rememberGlassEnvironment(glass), Modifier.background(Fast.colors.screen),
        backdropModifier = { previewDockEdges(peer != null) }, backdrop = {
        when (state) {
          "15_workspace_files" -> SampleFiles()
          "16_workspace_changes" -> SampleChanges()
          "17_workspace_git", "18_workspace_terminal" -> SampleSheet(state == "17_workspace_git")
          "19_workspace_linked" -> SampleLinks()
          "20_workspace_agents" -> AgentsScreen(workspaceTitle, listOf(WorkspaceAgent("map", "Map queue writes", "claude",
            "Sonnet 5.5", "Finished", "38s", "Found two writes that need to share a transaction to keep retries safe.")), {})
          "22_pull_detail" -> SampleDetail()
          else -> ProvideTicker(60_000, running = false) { SampleReview(requireNotNull(peer), state == "b6_pulls_partial") }
        }
      }, chrome = if (peer == null) null else ({
        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 8.dp)) {
          FloatingDock(TabLayout.Default, RootTab.Pulls, true, 9, {}, {}, {}, {})
        }
      }))
    }
  }
}

@Composable
private fun SampleFiles() {
  val paths = listOf("app/", "app/net/", "app/storage/", "app/sync/", "app/sync/SyncQueue.kt", "app/sync/Upload.kt",
    "app/sync/UploadJournal.kt", "app/MainActivity.kt", "assets/", "docs/", "test/", "build.gradle.kts", "README.md")
  val query = rememberTextFieldState()
  var searching by remember { mutableStateOf(false) }
  val rows = paths.filter { it.contains(query.text, true) }
  Column {
    FilesHeader("mobile-app · main", query, searching, { searching = true }, { searching = false; query.edit { replace(0, length, "") } }, {}, {})
    LazyColumn(contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp)) {
      itemsIndexed(rows, key = { _, path -> path }, contentType = { _, _ -> "entry" }) { index, path ->
        val entry = FileEntry(path.trimEnd('/'), path.endsWith('/'))
        EntryRow(entry, entry.path.count { it == '/' }, path == "app/" || path == "app/sync/", {}, {}, {})
      }
    }
  }
}

@Composable
private fun SampleChanges() {
  val entry = remember {
    val code = listOf("package app.sync", "", "import app.net.UploadClient", "", "class SyncQueue(",
      "    private val client: UploadClient,", "    private val journal: UploadJournal,", ") {",
      "    suspend fun run(job: Upload) {", "        client.send(job)", "        pending.remove(job.id)", "        val offset = journal.read(job.id)")
    val lines = code.indices.map { index ->
      PatchLine(when (index) { 6, 11 -> null; in 7..10 -> index; else -> index + 1 },
        when (index) { 9, 10 -> null; 11 -> 10; else -> index + 1 }, index)
    }
    val path = "app/sync/SyncQueue.kt"
    val patch = Patch(path, null, false, listOf(Hunk("@@ −1,12 +1,16 @@", lines)), SourceText(code.joinToString("\n")), null, null)
    val file = ChangeFile(DiffFile(path, null, null, 6, 2, null), patch)
    Entry(Repository("mobile-app", "", "", Revision("demo", null, null, null, ""), listOf(file)), file)
  }
  val painter = rememberPainter()
  val patch = requireNotNull(entry.patch)
  val hunk = patch.hunks.single()
  LaunchedEffect(patch) {
    dev.deepu.fast.core.files.SourceColors.scan(patch.path, patch.source.text) { entry.colors = it }
  }
  Column {
    ToolHeader("Changes", if (entry.viewed) "1 of 4 viewed" else "0 of 4 viewed", {}) { ToolButton(Glyphs.Dots, "More", {}) }
    ToolSegments(listOf("Turn 3 ▾", "Uncommitted", "Branch"), 0, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), height = 50.dp) {}
    Row(Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 18.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
      Txt("4 files", Fast.type.footnote, Fast.colors.foregroundMuted)
      ChangeCounts(42, 9)
      Spacer(Modifier.weight(1f))
      Txt("Jump to file  ﹀", Fast.type.footnote, Fast.colors.foreground)
    }
    LazyColumn {
      stickyHeader("file", "file") { FileHeader(entry) }
      if (!entry.folded) {
        item("hunk", "hunk") { HunkHeader(hunk.header) }
        items(hunk.lines, key = { it.index }, contentType = { "line" }) { line ->
          CodeLine(painter, entry, patch, hunk, line, null) { _, _ -> }
        }
      }
    }
  }
}

@Composable
private fun SampleSheet(git: Boolean) {
  Column {
    ToolHeader("Resume interrupted uploads", "Approval needed", {}) { ToolButton(Glyphs.Dots, "More", {}) }
    Column(Modifier.padding(horizontal = 18.dp), Arrangement.spacedBy(14.dp)) {
      Txt("•   Resume on launch: unfinished items restart from the last confirmed chunk.", Fast.type.body, Fast.colors.foreground)
      Txt("•   No duplicates: the server dedupes by upload id.", Fast.type.body, Fast.colors.foreground)
      Txt("SyncQueue.kt", Fast.type.footnoteMono, Fast.colors.foreground, Modifier.background(Fast.colors.groupedCard, Fast.radius.fieldShape).padding(12.dp))
      Txt("val pending = queue.load()\npending.forEach { upload.resume(it.id, it.offset) }", Fast.type.footnoteMono, Fast.colors.foreground,
        Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.fieldShape).padding(14.dp))
      Txt("I killed the app 20 times mid-upload. Every file arrived once.", Fast.type.body, Fast.colors.foreground)
    }
  }
  WorkspaceToolSheet(true, {}, terminal = !git) {
    if (git) {
      GitMenu(GitStatus(true, "main", true, true, 0, 1, true, 3, 0, null), 0, true, true, true, {}, 42 to 9) {}
    } else {
      ToolHeader("Terminal", null, null, inset = false) { ToolButton(Glyphs.Close, "Close", {}) }
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 15.dp).padding(bottom = 24.dp)) {
        SessionHeading("Sessions", 2)
        GroupedCard {
          SessionRow("Dev server", "Task running", false) {}
          SessionRow("Shell 2", "Ready", true) {}
          TerminalAction("New terminal", Glyphs.Plus, Fast.colors.primaryText) {}
        }
        SessionHeading("Local servers")
        GroupedCard {
          TerminalAction("Open localhost:5173", Glyphs.Globe, Fast.colors.foreground, detail = "On this device") {}
          GroupedDivider()
          TerminalAction("Stop localhost:5173", Glyphs.Close, Fast.colors.dangerForeground, detail = "Dev server") {}
        }
        SessionHeading("Project scripts")
        GroupedCard {
          Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
              Txt("Test queue", Fast.type.bodyMedium, Fast.colors.foreground)
              Txt("./gradlew test --tests SyncQueueTest", Fast.type.footnoteMono, Fast.colors.foregroundMuted)
            }
            IconButton(remember { Glyph("M7 4l13 8l-13 8z", filled = true) }, "Run Test queue", {}, tint = Fast.colors.primaryText)
          }
        }
      }
    }
  }
}

private data class SamplePull(val repo: String, val number: Int, val title: String, val minutes: Int, val added: Int, val removed: Int,
  val checks: ChecksState?, val author: String? = null, val requested: Boolean = false) {
  fun entry() = PullRequestEntry(PullRequestRef(environment, project, PullRequestKey("github.com", "acme/$repo", number)),
    title, PullRequestState.Open, Timestamp(System.currentTimeMillis() - minutes * 60000L), "", "jules/thread-groups-swipes", "main",
    author = author?.let { PullRequestActor(it) }, viewerReviewRequested = requested, additions = added, deletions = removed,
    checksState = checks, mergeability = "mergeable")
}

private val samplePulls = listOf(
  SamplePull("ingest", 1592, "feat(ingest): stream large uploads straight to object storage", 8, 158, 22, ChecksState.Pending),
  SamplePull("mobile-app", 1591, "feat(mobile): thread groups and Gmail-style row swipes", 14, 412, 58, ChecksState.Passing, "jules", true),
  SamplePull("mobile-app", 1586, "feat(mobile): suggested next prompts show in the empty composer", 25, 233, 40, ChecksState.Failing, requested = true),
  SamplePull("ingest", 1590, "perf(ingest): batch writes behind one transaction", 40, 140, 77, ChecksState.Pending),
  SamplePull("billing-api", 1588, "fix(billing): retry Stripe webhooks with jittered backoff", 60, 96, 21, null, "rhea", true),
  SamplePull("web-dashboard", 1581, "fix(web): workflows open in browsers without URL.parse", 120, 18, 6, ChecksState.Passing),
  SamplePull("docs", 1584, "fix(web): EPUB preview applies stylesheets imported after a reset", 180, 31, 12, ChecksState.Failing),
  SamplePull("mobile-app", 1577, "fix(mobile): long Android dictations no longer cut off", 210, 64, 9, ChecksState.Passing),
)

@Composable
private fun SampleLinks() {
  val rows = listOf(samplePulls[2], samplePulls.last(), SamplePull("mobile-app", 1589,
    "fix(mobile): offline sync survives app restarts", 30, 0, 0, null)).map {
    LinkedPull(it.entry().key, it.title, "", if (it.number == 1589) PullRequestState.Merged else PullRequestState.Open, it.checks, it.number == 1586)
  }
  LinkedList(workspaceTitle, rows, {}, {}, null)
}

@Composable
private fun SampleDetail() {
  val entry = remember { samplePulls[1].entry() }
  ReviewSurface(ReviewPeer.Issues) {
    ToolHeader("#1591", "acme/mobile-app", {}) { ToolButton(Glyphs.Dots, "More", {}) }
    LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      item("hero", "hero") { PullSummary(entry, 14, {}) {} }
      stickyHeader("tabs", "tabs") { ToolSegments(listOf("Overview", "Artifacts", "Guide", "Activity"), 0, Modifier.fillMaxWidth()) {} }
      item("status", "status") {
        PullStatusCard(entry, CheckSummary(7, 7, 0, 0, 0, 0, false), {}, {}, "2 approvals · 4 comments", {}, {}) {
          Box(Modifier.padding(15.dp)) { MergeButton(setOf(PullMethod.Squash, PullMethod.Merge, PullMethod.Rebase), true) {} }
        }
      }
      item("labels", "labels") {
        LabelHeading {}
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          listOf("mobile", "feature", "needs-review").forEach {
            Dot(labelColor(PullRequestLabel(it, null)), 7.dp, Modifier.align(Alignment.CenterVertically))
            Txt(it, Fast.type.footnote, Fast.colors.foregroundMuted)
          }
        }
      }
      item("agent", "agent") {
        Column {
          Txt("Agent", Fast.type.headlineBold, Fast.colors.foreground, Modifier.padding(vertical = 12.dp))
          AgentActions {}
        }
      }
    }
  }
}

private fun issue(number: Int, repo: String, title: String, author: String, minutes: Int, comments: Int, vararg labels: String) =
  IssueEntry(IssueRef(environment, project, IssueScope("github", "github.com", "acme/$repo"), "$number"), repo, "#$number",
    title, "", PullRequestActor(author), IssueState(IssueCategory.Open, "Open"), Timestamp.None,
    Timestamp(System.currentTimeMillis() - minutes * 60000L), Timestamp.None, emptyList(), labels.map { PullRequestLabel(it, null) }, comments)

@Composable
private fun SampleReview(peer: ReviewPeer, partial: Boolean) {
  val hub = remember { ReviewState(peer) }
  val issues = remember {
    listOf(
      issue(1562, "mobile-app", "Keep related threads together across projects", "jules", 4, 4, "mobile", "feature"),
      issue(1571, "ingest", "Resume interrupted uploads after reconnecting", "sam", 12, 1, "bug", "ingest"),
      issue(1556, "web-dashboard", "Usage chart needs a weekly pace indicator", "you", 39, 1, "feature", "perf"),
      issue(1567, "mobile-app", "Suggested prompts disappear after going back", "rhea", 60, 0, "composer", "bug"),
      issue(1550, "billing-api", "Space out retries after a webhook timeout", "mo", 120, 0, "billing", "bug"),
      issue(1549, "docs", "EPUB preview loses imported styles", "dana", 240, 2, "docs", "bug"),
      issue(1543, "mobile-app", "Keep the keyboard open on Android", "lee", 300, 1, "mobile"),
    )
  }
  ReviewSurface(hub.peer) {
    ReviewPage(hub, {}, filters = {
      if (hub.peer == ReviewPeer.Workflows) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp), Arrangement.spacedBy(8.dp)) {
          ToolSegments(listOf("Needs you", "Running", "All"), 0, Modifier.weight(1f)) {}
          ToolButton(Glyphs.Filters, "Filter workflows", {})
        }
      } else FilterBar({}) { FilterPill("Open") {}; FilterPill("Filters") {} }
    }) { top ->
      LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = top, bottom = 24.dp)) {
        if (partial) item("sources") { dev.deepu.fast.app.pulls.UnavailableSources(1, false, null) {} }
        when (hub.peer) {
          ReviewPeer.Pulls -> itemsIndexed(samplePulls, key = { _, row -> row.number }, contentType = { _, _ -> "pull" }) { index, row ->
            Box(Modifier.groupRow(index == 0, index == samplePulls.lastIndex)) { PullRow(row.entry(), row.checks, false, true) {} }
          }
          ReviewPeer.Issues -> itemsIndexed(issues, key = { _, row -> row.displayKey }, contentType = { _, _ -> "issue" }) { index, row ->
            Box(Modifier.groupRow(index == 0, index == issues.lastIndex)) { IssueRowContent(row, false, true) {} }
          }
          ReviewPeer.Workflows -> {
            item("host1", "heading") { HostLabel("MacBook Pro") }
            item("triage", "run") { Box(Modifier.groupRow(true, false, 0.dp)) { WorkflowRow("Issue triage", "Needs you", "Plan thread grouping", "Which grouping options should ship?", "4m", "mobile-app #1562") {} } }
            item("recovery", "run") { Box(Modifier.groupRow(false, true, 0.dp)) { WorkflowRow("Upload recovery", "Needs you", "Verify interrupted uploads", "Which file size should we test?", "20m", "ingest #1571") {} } }
            item("host2", "heading") { HostLabel("Studio PC") }
            item("release", "run") { Box(Modifier.groupRow(true, false, 0.dp)) { WorkflowRow("Release check", "Needs you", "Review the weekly usage chart", "Accept the new chart baseline?", "12m", "web-dashboard #1579", pull = true) {} } }
            item("retry", "run") { Box(Modifier.groupRow(false, true, 0.dp)) { WorkflowRow("Retry audit", "Paused", "Confirm webhook backoff", "3 of 41 tests failed in RetryPolicyTest.", "1h", "billing-api #1550", pull = true) {} } }
          }
        }
      }
    }
  }
}

@Composable
private fun HostLabel(label: String) {
  Txt(label, Fast.type.section, Fast.colors.foregroundMuted, Modifier.padding(start = 10.dp, top = 16.dp, bottom = 6.dp))
}
