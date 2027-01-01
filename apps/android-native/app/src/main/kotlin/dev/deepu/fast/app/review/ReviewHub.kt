package dev.deepu.fast.app.review

import dev.deepu.fast.app.settings.PushedPage

import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import kotlin.math.abs
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.Dp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.FastTheme
import dev.deepu.fast.app.theme.LocalFastTheme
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
  val lists = ReviewPeer.entries.associateWith { ReviewList() }
  val current get() = lists.getValue(peer)
  var sort by mutableStateOf(PullsSort.Updated)
  var issues by mutableStateOf(IssueFilter())
  var status by mutableStateOf<RunFilter?>(null)
  var kind by mutableStateOf<String?>(null)
}

private val reviewSaver = mapSaver(
  save = { state: ReviewState ->
    buildMap {
      put("peer", state.peer)
      put("sort", state.sort)
      put("status", state.status)
      put("kind", state.kind)
      for ((peer, list) in state.lists) {
        put("$peer.query", list.query)
        put("$peer.searching", list.searching)
        put("$peer.computer", list.computer?.value)
        put("$peer.index", list.scroll.firstVisibleItemIndex)
        put("$peer.offset", list.scroll.firstVisibleItemScrollOffset)
      }
    }
  },
  restore = { saved ->
    ReviewState(saved["peer"] as ReviewPeer).apply {
      sort = saved["sort"] as PullsSort
      status = saved["status"] as RunFilter?
      kind = saved["kind"] as String?
      for ((peer, list) in lists) {
        list.query = saved["$peer.query"] as String
        list.searching = saved["$peer.searching"] as Boolean
        list.computer = (saved["$peer.computer"] as String?)?.let(::EnvironmentId)
        list.scroll.requestScrollToItem(saved["$peer.index"] as Int, saved["$peer.offset"] as Int)
      }
    }
  },
)

@Composable
internal fun rememberReviewState(key: Any, initial: ReviewPeer) =
  rememberSaveable(key, initial, saver = reviewSaver) { ReviewState(initial) }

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
  val state = rememberReviewState(core, initial)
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
      ReviewPeer.Workflows -> ReviewSurface(ReviewPeer.Workflows) { WorkflowList(workflows, state) }
    }
  }
}

@Composable
internal fun ReviewSurface(peer: ReviewPeer, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  val base = Fast.theme
  val theme = remember(base, peer) {
    val surface = when (peer) {
      ReviewPeer.Pulls -> FastSurface.Pulls
      ReviewPeer.Issues -> FastSurface.Issues
      ReviewPeer.Workflows -> FastSurface.Workflows
    }
    val colors = base.colors.copy(screen = surface.canvas(base.colors.isDark), groupedCard = base.colors.card)
    FastTheme(colors, { base.syntax }, base.type, base.space, base.radius, base.size, base.motion)
  }
  CompositionLocalProvider(LocalFastTheme provides theme) {
    Column(modifier.fillMaxSize().background(theme.colors.screen).imePadding(), content = content)
  }
}

@Composable
internal fun ReviewPage(
  state: ReviewState, refresh: () -> Unit, switch: Boolean = true, back: (() -> Unit)? = null,
  query: String = state.current.query, onQuery: (String) -> Unit = { state.current.query = it },
  filters: @Composable () -> Unit, content: @Composable (Dp) -> Unit,
) {
  val list = state.current
  val page = @Composable { ReviewBody(state, refresh, switch, back, query, onQuery, filters, content) }
  if (list.searching) PushedPage({ list.searching = false }) { page() } else page()
}

@Composable
private fun ReviewBody(
  state: ReviewState, refresh: () -> Unit, switch: Boolean, back: (() -> Unit)?,
  query: String, onQuery: (String) -> Unit, filters: @Composable () -> Unit, content: @Composable (Dp) -> Unit,
) {
  val peer = state.peer
  val top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
  val boundary = top + G.rootHeader + if (peer == ReviewPeer.Workflows) 46.dp else 50.dp
  var choosing by remember(peer) { mutableStateOf(false) }
  var pending by remember(peer) { mutableStateOf<ReviewPeer?>(null) }
  val progress = remember(peer) { Animatable(0f) }
  LaunchedEffect(choosing, pending) {
    val target = if (choosing) 1f else 0f
    val duration = FastMotion.menu(choosing, abs(target - progress.value))
    progress.animateTo(target, FastMotion.spec(duration, exiting = !choosing))
    if (!choosing) pending?.let { state.peer = it; pending = null }
  }
  val mounted by remember(progress) { derivedStateOf { progress.value > 0f } }
  val source = LocalGlassBackdrop.current ?: rememberGlassBackdrop()
  val pulls = peer == ReviewPeer.Pulls
  Box(Modifier.fillMaxSize()) {
    val edge = if (pulls) Modifier.scrollEdgeMask(boundary, 0.dp, 0.dp) else Modifier.padding(top = boundary)
    Backdrop(source, modifier = edge, background = Fast.colors.screen) {
      content(if (pulls) boundary else 0.dp)
    }
    CompositionLocalProvider(LocalGlassBackdrop provides source) {
      if (pulls) HeaderGuard(Fast.colors.screen, top + G.rootHeader, thread = false)
      Column(Modifier.padding(top = top)) {
        ReviewHeader(state, refresh, switch, query, onQuery, choosing, back) { choosing = true }
        filters()
      }
      if (choosing || mounted) {
        BackHandler(enabled = choosing) { choosing = false }
        Box(Modifier.fillMaxSize().modalBarrier { choosing = false }) {
          Column(Modifier.padding(start = 16.dp, top = top + G.rootHeader).width(232.dp)
            .graphicsLayer {
              val progress = progress.value
              transformOrigin = TransformOrigin(.5f, 0f)
              scaleX = .95f + .05f * progress
              scaleY = scaleX
              translationY = (-7).dp.toPx() * (1f - progress)
              alpha = progress
            }.glassSurface(GlassStyle.Panel, G.menuOuter).clip(PanelShape(G.menuOuter)).padding(10.dp)) {
            ReviewPeer.entries.forEach { option ->
              val current = option == peer
              Row(Modifier.fillMaxWidth().height(48.dp).clip(PanelShape(G.menuInner))
                .then(if (current) Modifier.background(Fast.colors.choice) else Modifier)
                .semantics { selected = current }.fastClickable(Press.Row, choosing) {
                  choosing = false
                  pending = option.takeUnless { current }
                }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(option.title, Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
                if (current) Icon(Glyphs.Check, Fast.colors.foreground, 18.dp)
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ReviewHeader(state: ReviewState, refresh: () -> Unit, switch: Boolean, query: String,
  onQuery: (String) -> Unit, choosing: Boolean, back: (() -> Unit)?, choose: () -> Unit,
) {
  val peer = state.peer
  val list = state.current
  val label = "Search ${peer.title.lowercase()}"
  val clear = { list.update { onQuery("") } }
  Row(Modifier.fillMaxWidth().padding(horizontal = G.headerInset).height(G.rootHeader),
    Arrangement.spacedBy(G.headerGap), Alignment.CenterVertically) {
    if (back != null && !list.searching) ToolButton(Glyphs.ChevronLeft, "Back", back)
    if (list.searching) {
      val focus = remember { FocusRequester() }
      BackHandler { list.searching = false }
      BasicTextField(query, { list.update { onQuery(it.take(if (peer == ReviewPeer.Pulls) 2048 else 200)) } },
        Modifier.weight(1f).height(44.dp).glassSurface(GlassStyle.Control, 22.dp, Fast.colors.control, stretch = true)
          .padding(horizontal = 14.dp).focusRequester(focus).semantics { contentDescription = label },
        singleLine = true, textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
        cursorBrush = SolidColor(Fast.colors.primaryText), decorationBox = { input ->
          Box(contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Txt(label, Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
            input()
          }
        })
      LaunchedEffect(focus) { focus.requestFocus() }
      if (query.isNotEmpty()) ToolButton(Glyphs.Close, "Clear search", clear)
      ToolButton(Glyphs.Check, "Done searching", { list.searching = false })
    } else {
      Column(Modifier.weight(1f)) {
        Row(if (switch) Modifier.heightIn(min = if (query.isBlank()) 48.dp else 30.dp).clip(CircleShape)
          .semantics { stateDescription = if (choosing) "Expanded" else "Collapsed" }.fastClickable(Press.Row, onClick = choose) else Modifier,
          verticalAlignment = Alignment.CenterVertically) {
          Txt(peer.title, FastDesign.rootTitle, Fast.colors.foreground, Modifier.weight(1f, false), maxLines = 1)
          if (switch) Icon(Glyphs.ChevronDown, Fast.colors.iconMuted, 18.dp, Modifier.padding(start = 4.dp))
        }
        if (query.isNotBlank()) Txt(query, Fast.type.caption, Fast.colors.foregroundMuted, maxLines = 1)
      }
      GlassBlurBand(GlassStyle.Control) { band ->
        Row(band, Arrangement.spacedBy(G.headerGap)) {
          ToolButton(Glyphs.Refresh, "Refresh ${peer.title.lowercase()}", refresh)
          ToolButton(Glyphs.Search, label, { list.searching = true })
        }
      }
    }
  }
}

@Composable
internal fun FilterBar(views: @Composable () -> Unit, content: @Composable RowScope.() -> Unit) {
  var showing by remember { mutableStateOf(false) }
  val saved = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
  GlassBlurBand(GlassStyle.Control) { band ->
    Row(Modifier.fillMaxWidth().height(50.dp).then(band).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
      Arrangement.spacedBy(G.headerGap)) {
      FilterPill("Views") { showing = true }
      content()
    }
  }
  if (showing) saved.SaveableStateProvider("views") {
    CompositionLocalProvider(dev.deepu.fast.app.views.LocalCloseViews provides { showing = false }) { views() }
  }
}

@Composable
internal fun FilterPill(label: String, active: Boolean = false, click: () -> Unit) {
  Box(Modifier.height(48.dp).widthIn(min = 60.dp).semantics(mergeDescendants = true) { selected = active }.padding(top = 2.dp, bottom = 8.dp)
    .glassSurface(GlassStyle.Control, G.filterHeight / 2, Fast.colors.control).clip(CircleShape).fastClickable(Press.Circle, onClick = click)) {
    Row(Modifier.height(G.filterHeight).padding(start = 14.dp, end = 10.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
      Txt(label, Fast.type.footnoteMedium.copy(fontSize = 14.sp), if (active) Fast.colors.focus else Fast.colors.glassMuted, maxLines = 1)
      Icon(Glyphs.ChevronDown, Fast.colors.glassMuted, 16.dp)
    }
  }
}

@Composable
internal fun ReviewMenu(label: String, choices: @Composable ColumnScope.(() -> Unit) -> Unit) {
  var expanded by remember { mutableStateOf(false) }
  Box {
    FilterPill(label) { expanded = true }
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
