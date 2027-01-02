package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.settings.PushedPage
import androidx.compose.foundation.background
import dev.deepu.fast.app.review.*
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.pulls.PullRequestSection.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val pullTabLabels = PullTab.entries.map { it.name }

@Composable
internal fun PullsDetail(
  store: PullRequestsStore,
  view: PullRequestView,
  host: String?,
  comments: ThreadComments?,
  onStartAgent: StartAgent? = null,
  open: (EnvironmentId, ThreadId) -> Unit,
) = PushedPage(store::dismiss) {
  val ref = view.ref
  val detail = view.detail
  val writeError = view.writeError
  val tab = view.tab
  val target = view.target
  val controls = view.controls
  val enabled = target != null && !view.writing && !view.needsRefresh
  var managing by remember(target) { mutableStateOf<Management?>(null) }
  var method by remember(target) { mutableStateOf<PullMethod?>(null) }
  var prompt by remember(ref) { mutableStateOf<String?>(null) }
  val manage: (() -> Unit)? = if (enabled && (controls.actions.isNotEmpty() || controls.labels || controls.reviewers)) {
    { method = null; managing = Management.Menu }
  } else null
  if (target != null) managing?.let { page ->
    key(target, page) { ManagePull(store, view, target, page, method) { managing = null } }
  }
  if (onStartAgent != null) prompt?.let { AgentPrompt(view, it, onStartAgent) { prompt = null } }
  val overview = rememberLazyListState()
  val discussion = rememberLazyListState()
  var replies by remember(view.sent) { mutableStateOf(Replies()) }
  val linked = remember(view.threads) { view.linkedThreads }
  val titles = remember(view.threads) { view.threads.associate { it.ref to it.title } }
  val files = remember(detail?.entry?.ref, detail?.headSha) { FilePages() }
  fun refresh() {
    replies = Replies()
    store.refreshDetail()
  }
  val scope = rememberCoroutineScope()
  val tabsHeight = with(androidx.compose.ui.platform.LocalDensity.current) { 44.dp.roundToPx() }
  ToolHeader("#${ref.key.number}", ref.key.repository, store::dismiss) {
    DetailMore("Refresh pull request", !view.writing, ::refresh) { close ->
      FastMenuItem("Refresh checks") { close(); store.refreshChecks() }
      if (!host.isNullOrBlank()) Txt(host, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
    }
  }
  val tabs = @Composable {
    ToolSegments(pullTabLabels, tab.ordinal, Modifier.fillMaxWidth().background(Fast.colors.screen)) {
      store.tab(PullTab.entries[it])
    }
  }
  if (tab != PullTab.Overview) Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { tabs() }
  if (view.draftStatus == DraftStatus.CheckDiscussion) {
    WriteBanner("Check the discussion before sending again.")
    FastButton("Resume draft", ButtonTone.Secondary, store::resumeDraft, Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter))
  } else if (view.draft != null) ReviewComposer(store, view, ::refresh)
  else if (view.draftStatus == DraftStatus.AlreadyPosted) WriteBanner("Already posted")
  else if (writeError != null) {
    WriteBanner(writeError.writeMessage())
    if (view.needsRefresh) FastButton("Refresh", ButtonTone.Secondary, ::refresh, Modifier.fillMaxWidth(), Detail !in view.loading)
  }
  else if (view.writing) SteppedShimmer("Saving…", Fast.type.footnote)
  when (tab) {
    PullTab.Overview -> LazyColumn(
      state = overview, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (detail != null) item("summary", "summary") {
        PullSummary(detail.entry, detail.changedFiles, manage) { store.tab(PullTab.Files) }
      }
      stickyHeader("tabs", "tabs") { tabs() }
      section(view, Detail, "Overview")
      if (detail != null && view.canWrite && view.target == null) item("read-only") {
        Txt("Review actions unavailable. Refresh to verify the account and revision.", Fast.type.footnote, Fast.colors.foregroundMuted)
      }
      if (detail != null) {
        val entry = detail.entry
        item("status", "status") {
          PullStatusCard(entry, remember(detail.checks) { detail.checks.summary }, {
            val rows = maxOf(1, detail.checks.checks.size) +
              (if (Checks in view.loading) 1 else 0) + (if (Checks in view.problems) 1 else 0)
            val index = overview.layoutInfo.totalItemsCount - rows - 1
            scope.launch { overview.animateScrollToItem(index.coerceAtLeast(0), -tabsHeight) }
          }, { store.tab(PullTab.Discussion) }, view.activity?.let { activity ->
            remember(activity) {
              val approvals = activity.approvers.size
              val comments = activity.commentCount
              "$approvals approval${if (approvals == 1) "" else "s"} · $comments comment${if (comments == 1) "" else "s"}"
            }
          }, manage, ::refresh) {
            if (PullAction.Merge in controls.actions) Box(Modifier.padding(15.dp)) {
              MergeButton(controls.merge, enabled) { method = it; managing = Management.Merge }
            }
          }
        }
        if (entry.labels.isNotEmpty() || controls.labels) item("labels", "labels") {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LabelHeading(if (controls.labels && enabled) ({ managing = Management.Labels }) else null)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              entry.labels.forEach { label -> Badge(label.name, labelColor(label)) }
            }
          }
        }
      }
      if (detail != null && onStartAgent != null) item("agents", "agents") {
        AgentActions { prompt = it }
      }
      reviewActions(store, view)
      if (detail != null) item("overview", "overview") {
        GroupedCard {
          Column(Modifier.padding(14.dp)) {
            if (detail.body.isBlank()) Txt("No description", Fast.type.footnote, Fast.colors.foregroundMuted)
            else PullMarkdown(detail.body)
          }
        }
      }
      section(view, Threads, "Linked threads")
      if (linked.isNotEmpty()) {
        item("linked", "linked") { Heading("Linked threads") }
        items(linked, contentType = { "thread" }, key = { "thread:${it.environmentId.value}:${it.threadId.value}" }) { thread -> GroupedCard { ThreadLink(thread, titles[thread], open) } }
      }
      section(view, Activity, "Reviews")
      if (detail != null || view.activity != null) item("reviews", "reviews") {
        GroupedCard(header = "Reviews") {
          Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            detail?.entry?.reviewDecision?.let { Txt(it.words(), Fast.type.bodyMedium, Fast.colors.foreground) }
            detail?.reviewers?.let { Actors("Reviewers", it) }
            view.activity?.let { activity ->
              Actors("Approved by", activity.approvers)
              val count = activity.unresolvedCount
              val more = if (activity.reviewThreadsTruncated) "+" else ""
              val label = if (count == 1 && more.isEmpty()) "1 unresolved thread" else "$count$more unresolved threads"
              Txt(label, Fast.type.footnote, Fast.colors.foregroundMuted)
            }
          }
        }
      }
      if (detail != null) {
        item("checks", "checks") {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Txt("Checks", Fast.type.bodyBold, Fast.colors.foreground, Modifier.weight(1f))
            IconButton(Glyphs.Refresh, "Refresh checks", store::refreshChecks, enabled = Checks !in view.loading)
          }
        }
        section(view, Checks, "Checks")
        if (detail.checks.checks.isEmpty()) item("no-checks", "empty") {
          Txt("No checks reported", Fast.type.footnote, Fast.colors.foregroundMuted)
        }

        itemsIndexed(detail.checks.checks, contentType = { _, _ -> "check" }, key = { index, check -> "check:$index:${check.name}" }) { _, check ->
          GroupedCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
              Txt(check.name, Fast.type.bodyMedium, Fast.colors.foreground)
              Txt(check.words() + (if (check.required == true) " · Required" else ""), Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
              check.description?.takeIf { it.isNotBlank() }?.let { Txt(it, Fast.type.footnote, Fast.colors.foregroundMuted) }
            }
          }
        }
      }
    }
    PullTab.Discussion -> key(replies) { Discussion(store, view, discussion, replies, comments) }
    PullTab.Files -> key(detail?.headSha) { PullFiles(store, view, files) }
  }
}

internal fun LazyListScope.section(view: PullRequestView, section: PullRequestSection, title: String) {
  if (section in view.loading) item("loading:$section", "loading") { SteppedShimmer("Loading ${title.lowercase()}…", Fast.type.footnote) }
  view.problems[section]?.let { issue -> item("error:$section", "error") { Banner("$title · ${issue.words()}") } }
}

@Composable
@NonRestartableComposable
internal fun Heading(title: String) {
  Txt(title, Fast.type.bodyBold, Fast.colors.foreground)
}

@Composable
@NonRestartableComposable
private fun Actors(label: String, actors: List<PullRequestActor>) {
  val names = actors.joinToString(", ") { "@${it.login}" }
  Txt("$label · ${names.ifEmpty { "None" }}", Fast.type.footnote, Fast.colors.foreground)
}

@Composable
internal fun PullMarkdown(text: String) {
  key(text) {
    val blocks by produceState<List<MdBlock>?>(null) {
      value = withContext(Dispatchers.Default) { MarkdownParser.parse(text) }
    }
    blocks?.let { MarkdownBlocks(it, Fast.theme.assistantMd) } ?: SteppedShimmer("Loading text…", Fast.type.body)
  }
}
