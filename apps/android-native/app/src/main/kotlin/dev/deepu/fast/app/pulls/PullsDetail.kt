package dev.deepu.fast.app.pulls

import androidx.activity.compose.BackHandler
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

@Composable
internal fun PullsDetail(
  store: PullRequestsStore,
  view: PullRequestView,
  host: String?,
  comments: ThreadComments?,
  onStartAgent: ((environment: EnvironmentId, projectPath: String?, prompt: String) -> Unit)? = null,
  open: (EnvironmentId, ThreadId) -> Unit,
) {
  val ref = view.ref
  val detail = view.detail
  val writeError = view.writeError
  val tab = view.tab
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
  BackHandler(onBack = store::dismiss)
  AppBar("${ref.key.repository} #${ref.key.number}", host, store::dismiss) {
    IconButton(Glyphs.Refresh, "Refresh pull request", ::refresh, enabled = !view.writing)
  }
  PillRow {
    PullTab.entries.forEach { option -> Pill(option.name, tab == option) { store.tab(option) } }
  }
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
      state = overview, contentPadding = PaddingValues(Fast.space.gutter),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      section(view, Detail, "Overview")
      reviewActions(store, view)
      if (detail != null) {
        val entry = detail.entry
        item("manage") { PullActions(store, view, onStartAgent) }
        item("overview") {
          GroupedCard {
            PullHeader(entry, host ?: ref.environment.value, remember(detail.checks) { detail.checks.summary }, false)
            GroupedDivider()
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Txt("${entry.headBranch} → ${entry.baseBranch}", Fast.type.footnoteMono, Fast.colors.foregroundMuted)
              val filesLabel = if (detail.changedFiles == 1) "1 file" else "${detail.changedFiles} files"
              Txt("$filesLabel · +${entry.additions} −${entry.deletions}", Fast.type.labelTnum, Fast.colors.foregroundMuted)
              if (detail.body.isBlank()) Txt("No description", Fast.type.footnote, Fast.colors.foregroundMuted)
              else PullMarkdown(detail.body)
            }
          }
        }
      }
      section(view, Threads, "Linked threads")
      if (linked.isNotEmpty()) {
        item("linked") { Heading("Linked threads") }
        items(linked, key = { "thread:${it.environmentId.value}:${it.threadId.value}" }) { thread -> GroupedCard { ThreadLink(thread, titles[thread], open) } }
      }
      section(view, Activity, "Reviews")
      if (detail != null || view.activity != null) item("reviews") {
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
        item("checks") {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Txt("Checks", Fast.type.bodyBold, Fast.colors.foreground, Modifier.weight(1f))
            IconButton(Glyphs.Refresh, "Refresh checks", store::refreshChecks, enabled = Checks !in view.loading)
          }
        }
        section(view, Checks, "Checks")
        if (detail.checks.checks.isEmpty()) item("no-checks") { Txt("No checks reported", Fast.type.footnote, Fast.colors.foregroundMuted) }
        itemsIndexed(detail.checks.checks, key = { index, check -> "check:$index:${check.name}" }) { _, check ->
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
  if (section in view.loading) item("loading:$section") { SteppedShimmer("Loading ${title.lowercase()}…", Fast.type.footnote) }
  view.problems[section]?.let { issue -> item("error:$section") { Banner("$title · ${issue.words()}") } }
}

@Composable
internal fun Heading(title: String) {
  Txt(title, Fast.type.bodyBold, Fast.colors.foreground)
}

@Composable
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
