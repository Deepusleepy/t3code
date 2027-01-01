package dev.deepu.fast.app.review

import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.issues.rememberIssuesStore
import dev.deepu.fast.app.issues.IssueList
import dev.deepu.fast.app.pulls.StartAgent
import dev.deepu.fast.app.pulls.PullsTab
import dev.deepu.fast.app.schedules.WorkflowList
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.issues.IssueFilter
import dev.deepu.fast.core.pulls.PullsSort
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.schedules.RunFilter
import dev.deepu.fast.core.schedules.workflowRuns

enum class ReviewPeer(val title: String) {
  Pulls("Pull requests"), Issues("Issues"), Workflows("Workflows")
}

internal class ReviewList {
  val scroll = LazyListState()
  var query by mutableStateOf("")
  var computer by mutableStateOf<EnvironmentId?>(null)
  var searching by mutableStateOf(false)

  fun update(change: () -> Unit) {
    change()
    scroll.requestScrollToItem(0)
  }
}

internal class ReviewState(initial: ReviewPeer) {
  var peer by mutableStateOf(initial)
  private val lists = ReviewPeer.entries.associateWith { ReviewList() }
  val current get() = lists.getValue(peer)
  var sort by mutableStateOf(PullsSort.Updated)
  var issues by mutableStateOf(IssueFilter())
  var status by mutableStateOf<RunFilter?>(null)
  var kind by mutableStateOf<String?>(null)
}

@Composable
fun ReviewHub(
  core: T3Core,
  computers: List<EnvironmentModel>,
  modifier: Modifier = Modifier,
  initial: ReviewPeer = ReviewPeer.Pulls,
  shown: Boolean = true,
  onStartAgent: StartAgent? = null,
  openThread: (ThreadRef) -> Unit,
) {
  val state = remember(core, initial) { ReviewState(initial) }
  val scope = rememberCoroutineScope()
  val issues = rememberIssuesStore(core)
  if (!shown) return
  if (LocalDestination.current?.target is DeepLink.PullRequest && state.peer != ReviewPeer.Pulls) {
    LaunchedEffect(state) { state.peer = ReviewPeer.Pulls }
    return
  }
  val workflows = remember(core) { core.workflowRuns(scope) }
  if (state.peer == ReviewPeer.Issues) LifecycleStartEffect(issues) {
    issues.open()
    onStopOrDispose { issues.pause() }
  }
  if (state.peer == ReviewPeer.Workflows) LifecycleStartEffect(workflows) {
    workflows.open()
    onStopOrDispose { workflows.exit() }
  }
  Column(modifier.fillMaxSize().background(Fast.colors.screen).imePadding()) {
    when (state.peer) {
      ReviewPeer.Pulls -> PullsTab(core, computers, state, openThread, onStartAgent)
      ReviewPeer.Issues -> IssueList(state, issues, computers, openThread)
      ReviewPeer.Workflows -> WorkflowList(workflows, state)
    }
  }
}

@Composable
internal fun ReviewHeader(state: ReviewState, refresh: () -> Unit, switch: Boolean = true, back: (() -> Unit)? = null,
  query: String = state.current.query, onQuery: (String) -> Unit = { state.current.query = it },
) {
  val peer = state.peer
  val list = state.current
  val label = "Search ${peer.title.lowercase()}"
  var choosing by remember(peer) { mutableStateOf(false) }
  Row(Modifier.fillMaxWidth().padding(top = appBarTop(), start = 16.dp, end = 8.dp).heightIn(min = 60.dp),
    verticalAlignment = Alignment.CenterVertically) {
    if (list.searching) {
      val focus = remember { FocusRequester() }
      BackHandler { list.searching = false }
      BasicTextField(query, { list.update { onQuery(it.take(if (peer == ReviewPeer.Pulls) 2048 else 200)) } },
        Modifier.weight(1f).background(Fast.colors.groupedCard, CircleShape).padding(12.dp)
          .focusRequester(focus).semantics { contentDescription = label },
        singleLine = true, textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
        cursorBrush = SolidColor(Fast.colors.primaryText), decorationBox = { input ->
          Box {
            if (query.isEmpty()) Txt(label, Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
            input()
          }
        })
      LaunchedEffect(focus) { focus.requestFocus() }
      if (query.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", { list.update { onQuery("") } })
      IconButton(Glyphs.Check, "Done searching", { list.searching = false })
    } else {
      if (back != null) IconButton(Glyphs.ArrowLeft, "Back", back)
      Box(Modifier.weight(1f)) {
        Row(if (switch) Modifier.heightIn(min = 48.dp).semantics {
          role = Role.Button
          stateDescription = if (choosing) "Expanded" else "Collapsed"
        }.tap { choosing = true } else Modifier,
          verticalAlignment = Alignment.CenterVertically) {
          Txt(peer.title, Fast.type.titleBold.copy(fontSize = 24.sp, lineHeight = 27.sp), Fast.colors.foreground,
            Modifier.weight(1f, fill = false), maxLines = 1)
          if (switch) Icon(Glyphs.ChevronDown, Fast.colors.iconMuted, 16.dp, Modifier.padding(start = 6.dp))
        }
        FastMenu(choosing, { choosing = false }) {
          ReviewPeer.entries.forEach { option ->
            FastMenuItem(option.title, option == peer) {
              choosing = false
              state.peer = option
            }
          }
        }
      }
      IconButton(Glyphs.Refresh, "Refresh ${peer.title.lowercase()}", refresh)
      IconButton(Glyphs.Search, label, { list.searching = true })
    }
  }
  if (query.isNotBlank() && !list.searching) {
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt(query, Fast.type.footnote, Fast.colors.foreground, Modifier.weight(1f), maxLines = 1)
      IconButton(Glyphs.Close, "Clear search", { list.update { onQuery("") } })
    }
  }
}

@Composable
internal fun ReviewMenu(label: String, choices: @Composable ColumnScope.(() -> Unit) -> Unit) {
  var expanded by remember { mutableStateOf(false) }
  Box {
    Pressable({ expanded = true }, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape)) {
      Row(Modifier.background(Fast.colors.groupedCard, CircleShape).heightIn(min = 38.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground, maxLines = 1)
        Icon(Glyphs.ChevronDown, Fast.colors.iconMuted, 14.dp, Modifier.padding(start = 4.dp))
      }
    }
    FastMenu(expanded, { expanded = false }) { choices { expanded = false } }
  }
}

@Composable
internal fun ComputerOptions(list: ReviewList, hosts: Map<EnvironmentId, String>, close: () -> Unit) {
  fun choose(id: EnvironmentId?) {
    list.update { list.computer = id }
    close()
  }
  FastMenuItem("All computers", list.computer == null) { choose(null) }
  hosts.forEach { (id, label) -> FastMenuItem(label, list.computer == id) { choose(id) } }
}
