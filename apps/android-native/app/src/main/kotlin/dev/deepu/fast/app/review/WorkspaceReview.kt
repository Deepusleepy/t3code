package dev.deepu.fast.app.review

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.issues.IssueField
import dev.deepu.fast.app.pulls.Banner
import dev.deepu.fast.app.pulls.PullSummary
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.RunningWork
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.sidechat.*
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class LinkedPull(val key: PullRequestKey, val title: String, val url: String, val state: PullRequestState?,
  val checks: ChecksState?, val watching: Boolean, val ended: String? = null)

internal fun linkedPulls(ref: ThreadRef, raw: String?): List<LinkedPull> {
  if (raw == null) return emptyList()
  val links = PullRequestCodec.threadLinks(ref, raw)
  val records = JSONArray(raw)
  return links.mapIndexedNotNull { index, link ->
    if (link.source == "stack-dismissed") return@mapIndexedNotNull null
    val record = records.getJSONObject(index)
    LinkedPull(link.key, link.snapshot?.title ?: link.key.repository, link.url, link.snapshot?.state,
      link.snapshot?.checksState, record.optJSONObject("watch") != null, record.optJSONObject("endedWatch")?.getString("startedAt"))
  }
}

internal enum class LinkAction { Link, Unlink, Watch }

internal fun linkCommand(ref: ThreadRef, row: LinkedPull, action: LinkAction): ConversationCall {
  val payload = JSONObject().put("type", "thread.pull-request.${action.name.lowercase()}")
    .put("commandId", UUID.randomUUID().toString()).put("threadId", ref.threadId.value)
    .put("host", row.key.host).put("repository", row.key.repository).put("number", row.key.number)
  when (action) {
    LinkAction.Link -> payload.put("url", row.url).put("source", "manual")
    LinkAction.Watch -> {
      payload.put("watching", !row.watching)
      if (!row.watching) payload.put("expectedEndedWatch", row.ended ?: JSONObject.NULL)
        .put("checksPending", row.checks == ChecksState.Pending)
    }
    LinkAction.Unlink -> Unit
  }
  return ConversationCall(CommandWire.DISPATCH, payload.toString())
}

@Composable
internal fun LinkedPullsScreen(core: T3Core, ref: ThreadRef, thread: ThreadSummary, links: List<LinkedPull>,
  live: LiveConversation?, back: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var adding by remember { mutableStateOf(false) }
  var undo by remember { mutableStateOf<LinkedPull?>(null) }
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  fun change(row: LinkedPull, action: LinkAction) {
    if (busy || live == null) return
    busy = true
    failed = false
    scope.launch {
      try {
        failed = withTimeoutOrNull(15000) { live.send(linkCommand(ref, row, action)) } != true
        if (!failed) {
          undo = row.takeIf { action == LinkAction.Unlink }
          adding = false
        }
      } finally {
        busy = false
      }
    }
  }
  LinkedList(thread.title, links, back, if (live != null && !busy) ({ adding = true }) else null,
    if (live != null && !busy) ::change else null) {
    if (failed) Banner("Change unconfirmed. Check the linked pull requests before retrying.")
    undo?.let { row ->
      if (links.none { it.key == row.key }) GroupedRow("Unlinked #${row.key.number}", value = "Undo",
        onClick = if (busy || live == null) null else ({ change(row, LinkAction.Link) }))
    }
  }
  if (adding) {
    val store = remember(core, ref) { core.pullRequests(scope) }
    DisposableEffect(store) { onDispose { store.close() } }
    LifecycleStartEffect(store) { store.open(); onStopOrDispose { store.exit() } }
    val state by store.state.collectAsState()
    var input by remember { mutableStateOf("") }
    val source = state.sources.find { it.environment == ref.environmentId }
    val targets = remember(input, source, thread.projectId) {
      val lookup = pullLookup(input)
      if (lookup == null || source == null) emptyList() else source.lookups(lookup, null).filter { it.projectId == thread.projectId }
    }
    val selected = state.selected
    val detail = selected?.detail
    FastSheet(true, { if (!busy) adding = false }) {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Txt("Link pull request", Fast.type.headlineBold, Fast.colors.foreground)
        IssueField(input, "URL or number", Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.fieldShape)) {
          input = it.take(2048)
          store.dismiss()
        }
        if (failed) Banner("Change unconfirmed. Check the thread before retrying.")
        when {
          detail != null && selected.ref in targets && detail.entry.ref == selected.ref -> {
            val entry = detail.entry
            PullSummary(entry, detail.changedFiles) { store.dismiss() }
            val linked = links.any { it.key.canonical == entry.key }
            FastButton(if (linked) "Already linked" else "Confirm link", ButtonTone.Primary, {
              change(LinkedPull(entry.key, entry.title, entry.url, entry.state, entry.checksState, false), LinkAction.Link)
            }, Modifier.fillMaxWidth(), live != null && !busy && !linked)
          }
          selected != null && selected.problems.isNotEmpty() -> FastMenuItem("Preview unavailable. Try again") { store.select(selected.ref) }
          selected != null || source == null && state.loading.isNotEmpty() -> Txt("Loading…", Fast.type.body, Fast.colors.foregroundMuted)
          targets.isEmpty() && input.isNotBlank() -> Txt("No matching pull request in this project.", Fast.type.body, Fast.colors.foregroundMuted)
          else -> targets.forEach { target -> FastMenuItem("${target.key.repository} #${target.key.number}") { store.select(target) } }
        }
        FastButton("Cancel", ButtonTone.Secondary, { adding = false }, Modifier.fillMaxWidth(), !busy)
      }
    }
  }
}

@Composable
internal fun LinkedList(title: String, rows: List<LinkedPull>, back: () -> Unit, link: (() -> Unit)?,
  change: ((LinkedPull, LinkAction) -> Unit)?, notice: @Composable () -> Unit = {},
) {
  val colors = Fast.colors
  val uri = LocalUriHandler.current
  val groups = remember(rows) { rows.sortedBy { it.state?.ordinal ?: 4 }.groupBy { it.state } }
  Column(Modifier.fillMaxSize().background(colors.screen).navigationBarsPadding()) {
    ToolHeader("Pull requests", title, back) { if (link != null) ToolButton(Glyphs.Link, "Link pull request", link) }
    notice()
    LazyColumn(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 4.dp)) {
      if (rows.isEmpty()) item("empty", "empty") { EmptyState("No linked pull requests", "Linked pull requests will appear here.") }
      groups.forEach { (state, group) ->
        item("section:$state", "heading") { WorkspaceHeading(state?.name ?: "Linked", group.size) }
        itemsIndexed(group, key = { _, row -> "${row.key.repositoryKey}#${row.key.number}" }, contentType = { _, _ -> "pull" }) { index, row ->
          var more by remember { mutableStateOf(false) }
          Row(Modifier.fillMaxWidth().groupRow(index == 0, index == group.lastIndex, 44.dp)
            .fastClickable(Press.Row) { if (row.url.startsWith("https://")) runCatching { uri.openUri(row.url) } }
            .padding(start = 14.dp, top = 14.dp, bottom = 14.dp), Arrangement.spacedBy(10.dp)) {
            Icon(Glyphs.PullRequest, when (state) {
              PullRequestState.Merged -> if (colors.isDark) Color(0xFFBD94FF) else Color(0xFF8250DF)
              PullRequestState.Open -> colors.statusDone
              PullRequestState.Closed -> colors.statusRose
              else -> colors.iconMuted
            }, 20.dp)
            Column(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
              Txt(row.title, Fast.type.body.copy(fontSize = 16.sp, lineHeight = 22.sp), colors.foreground)
              val status = when (row.checks) {
                ChecksState.Passing -> "Checks passed"
                ChecksState.Failing -> "Checks failed"
                ChecksState.Pending -> "Checks pending"
                null -> null
              }
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Txt("${row.key.repository.substringAfterLast('/')} #${row.key.number}", Fast.type.footnote.copy(fontSize = 14.sp), colors.foregroundMuted, maxLines = 1)
                if (row.watching) Icon(Glyphs.Eye, colors.iconMuted, 14.dp)
                if (status != null) Txt("· $status", Fast.type.footnote.copy(fontSize = 14.sp), colors.foregroundMuted)
              }
            }
            Box {
              IconButton(Glyphs.Dots, "Pull request actions", { more = true }, tint = colors.iconMuted)
              FastMenu(more, { more = false }) {
                FastMenuItem("Open in browser") { more = false; if (row.url.startsWith("https://")) runCatching { uri.openUri(row.url) } }
                if (change != null) {
                  if (row.watching || state == PullRequestState.Open || state == PullRequestState.Draft) {
                    FastMenuItem(if (row.watching) "Stop watching" else "Watch") { more = false; change(row, LinkAction.Watch) }
                  }
                  FastMenuItem("Unlink") { more = false; change(row, LinkAction.Unlink) }
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun WorkspaceHeading(label: String, count: Int) {
  Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 20.dp, bottom = 8.dp)) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.foregroundMuted, Modifier.weight(1f))
    Txt(count.toString(), Fast.type.labelTnum, Fast.colors.foregroundMuted)
  }
}

internal data class WorkspaceAgent(val id: String, val title: String, val driver: String?, val model: String?,
  val status: String, val elapsed: String?, val result: String?, val target: StopTarget.Agent? = null)

@Composable
internal fun AgentsScreen(title: String, agents: List<WorkspaceAgent>, back: () -> Unit, live: LiveConversation? = null) {
  val groups = remember(agents) { agents.groupBy { it.status } }
  var confirm by remember { mutableStateOf<StopTarget.Agent?>(null) }
  var stopping by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  Column(Modifier.fillMaxSize().background(Fast.colors.screen).navigationBarsPadding()) {
    ToolHeader("Agents", title, back)
    if (failed) Banner("Couldn’t confirm stop.")
    LazyColumn(contentPadding = PaddingValues(horizontal = 15.dp, vertical = 4.dp)) {
      if (agents.isEmpty()) item("empty", "empty") { EmptyState("No agents", "Agent activity will appear here.") }
      groups.forEach { (status, group) ->
        item("section:$status", "heading") { WorkspaceHeading(status, group.size) }
        itemsIndexed(group, key = { _, agent -> agent.id }, contentType = { _, _ -> "agent" }) { index, agent ->
          var expanded by remember { mutableStateOf(false) }
          Row(Modifier.fillMaxWidth().groupRow(index == 0, index == group.lastIndex, 42.dp)
            .fastClickable(Press.Row) { expanded = !expanded }.padding(horizontal = 14.dp, vertical = 18.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            if (agent.driver != null) ProviderMark(agent.driver, size = 20.dp) else Icon(Glyphs.Robot, Fast.colors.iconMuted, 20.dp)
            Column(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
              Txt(agent.title, Fast.type.chatRow, Fast.colors.foreground)
              Txt(listOfNotNull(agent.model ?: agent.driver, agent.elapsed).joinToString(" · "), Fast.type.footnote, Fast.colors.foregroundMuted)
              agent.result?.let { Txt(it, Fast.type.footnote.copy(fontSize = 14.sp, lineHeight = 20.sp), Fast.colors.foreground, maxLines = if (expanded) Int.MAX_VALUE else 2) }
              if (agent.status == "Running" && agent.target != null && live != null) {
                FastButton("Stop", ButtonTone.Danger, { confirm = agent.target }, enabled = !stopping)
              }
            }
            Icon(if (expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, Fast.colors.iconMuted, 18.dp)
          }
        }
      }
    }
  }
  val target = confirm
  val current = agents.firstOrNull { it.target == target && it.status == "Running" }
  if (target != null && current != null && live != null) FastSheet(true, { confirm = null }) {
    Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
      Txt("Stop ${current.title}?", Fast.type.headlineBold, Fast.colors.foreground)
      FastButton("Stop agent", ButtonTone.Danger, {
        confirm = null
        stopping = true
        scope.launch {
          try { failed = withTimeoutOrNull(15000) { live.stop(target, UUID.randomUUID().toString()) } != true }
          finally { stopping = false }
        }
      }, Modifier.fillMaxWidth())
      FastButton("Cancel", ButtonTone.Secondary, { confirm = null }, Modifier.fillMaxWidth())
    }
  }
}
