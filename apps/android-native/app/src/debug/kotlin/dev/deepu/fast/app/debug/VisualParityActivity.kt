package dev.deepu.fast.app.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.pair.LocalAllowPreviewCapture
import dev.deepu.fast.app.systemBars
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.dock.navTab
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.NewThreadIcon
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.badgeSurface
import dev.deepu.fast.app.ui.dockSelection
import kotlinx.coroutines.launch
import kotlin.math.abs

class VisualParityActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val dark = intent.getStringExtra("mode") != "light"
    val glass = intent.getBooleanExtra("glass", true)
    val state = intent.getStringExtra("state") ?: "glass_lab"
    systemBars(dark)
    setContent {
      CompositionLocalProvider(LocalAllowPreviewCapture provides true) {
        ParityScreen(state, dark, glass, ::finish)
      }
    }
    window.decorView.viewTreeObserver.registerFrameCommitCallback { (application as FastApp).firstFrame.complete(Unit) }
  }
}

@Composable
internal fun ParityScreen(state: String, dark: Boolean, glass: Boolean, exit: () -> Unit) {
  when (state) {
    "b5_chats_groups", "b5_chats_search",
    "search_ime", "01_chats", "02_chats_filter", "03_chats_groups", "04_chats_shelves", "05_inbox" ->
      WaveAPreview(state, dark, glass)
    "06_new_thread", "07_add_project", "connect", "connect_signin", "pair" ->
      WaveCPreview(state, dark, glass)
    "b6_picker_compact", "b6_picker_sliders", "b6_picker_with_images", "b6_thread_status_guard",
    "12_thread_details", "b5_thread_details_live", "b5_thread_clean_glass", "b5_thread_working",
    "b5_thread_more_popover", "b5_picker_3_models", "b5_composer_multiline_right", "b5_side_chat",
    "b5_files_glass", "b5_changes_glass", "b5_usage_compact" -> LivePreview(state, dark, glass, exit)
    "b6_labs_instant", "b5_settings_search", "b5_labs_inside" -> SettingsPreview(state, dark, glass, exit)
    "picker_multiline_attachments", "picker_options_inline", "composer_multiline",
    "08_thread_messages", "09_thread_approval", "10_thread_question", "11_thread_multi_q",
    "13_model_picker", "14_thread_bg_work" -> WaveBPreview(state, dark, glass)
    "b6_pulls_partial", "15_workspace_files", "16_workspace_changes", "17_workspace_git", "18_workspace_terminal",
    "19_workspace_linked", "20_workspace_agents", "21_pulls", "22_pull_detail", "23_issues", "24_workflows" ->
      WaveD1Preview(state, dark, glass)
    "host_detail", "usage_from_thread", "25_usage_limits", "26_usage_cost", "27_usage_tokens", "28_settings", "29_settings_appearance",
    "30_settings_chat", "31_settings_labs", "32_settings_rows", "33_settings_tabs" -> WaveD2Preview(state, dark, glass)
    else -> FastDesign.Theme(if (state == "chats_header") FastSurface.Chats else FastSurface.Thread, dark) {
      Preview(state, glass, exit)
    }
  }
}

@Composable
private fun Preview(state: String, glass: Boolean, exit: () -> Unit) {
  val chats = state == "chats_header"
  val stress = state == "scrolled_headers"
  val lab = !chats && !stress && state != "thread_chrome"
  val showDock = chats || lab || stress
  val canvas = Fast.colors.screen
  val insets = WindowInsets.safeDrawing.asPaddingValues()
  val top = insets.calculateTopPadding()
  val bottom = insets.calculateBottomPadding() + 8.dp
  val boundary = top + if (chats) G.rootHeader else G.threadHeader
  val scrollOffset = when {
    stress -> 28.dp
    lab -> 37.dp
    else -> 0.dp
  }
  val scroll = rememberLazyListState(
    initialFirstVisibleItemIndex = 2,
    initialFirstVisibleItemScrollOffset = with(LocalDensity.current) { scrollOffset.roundToPx() },
  )
  val scope = rememberCoroutineScope()
  var expanded by remember { mutableStateOf(lab) }
  var picker by remember { mutableStateOf(lab) }
  var model by remember { mutableIntStateOf(0) }
  val menu = remember { Animatable(if (lab) 1f else 0f) }
  LaunchedEffect(expanded) {
    val target = if (expanded) 1f else 0f
    if (target != menu.value) menu.animateTo(target, FastMotion.spec(FastMotion.menu(expanded, abs(target - menu.value))))
  }
  BackHandler(expanded || picker) { if (expanded) expanded = false else picker = false }
  BoxWithConstraints(Modifier.fillMaxSize().background(canvas).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
    val narrow = maxWidth <= 355.dp
    val dock = if (narrow) G.narrowDockHeight else G.dockHeight
    val footer = bottom + (if (showDock) dock + (if (chats) 0.dp else G.dockGap) else 0.dp) + (if (chats) 0.dp else G.composerHeight)
    val short = maxHeight - footer - boundary < 455.dp
    GlassBackdropHost(
      rememberGlassEnvironment(glass),
      backdropModifier = { Modifier.scrollEdgeMask(boundary, footer + 8.dp, bottom) },
      backdrop = { PreviewFeed(chats, scroll, boundary, footer + 16.dp, Modifier.fillMaxSize(), stress) },
    ) {
      HeaderGuard(canvas, boundary, thread = !chats, expanded = expanded)
      Box(Modifier.fillMaxWidth().padding(top = top)) {
        if (chats) {
          ChatsHeader { scope.launch { scroll.scrollToItem(it) } }
        } else {
          ThreadHeader(menu.value, exit) { expanded = !expanded }
        }
      }
      if (menu.value > 0f) {
        ProjectMenu(Modifier.align(Alignment.TopCenter).padding(top = boundary + 4.dp), menu.value) { expanded = false }
      }
      if (picker && !chats) {
        ModelPicker(
          Modifier.align(Alignment.BottomCenter)
            .padding(top = boundary + (if (expanded) 72.dp else 8.dp), bottom = footer + 10.dp)
            .padding(horizontal = G.pickerInset).widthIn(max = 390.dp).fillMaxWidth(),
          model, short, { model = it },
        )
      }
      Column(Modifier.align(Alignment.BottomCenter).padding(bottom = bottom), Arrangement.spacedBy(G.dockGap)) {
        if (!chats) Composer(model) { picker = !picker }
        if (showDock) Dock(narrow, dock) { scope.launch { scroll.scrollToItem(it) } }
      }
    }
  }
}

@Composable
private fun RoundButton(icon: Glyph, label: String, size: Dp = G.toolbarCircle, onClick: () -> Unit) {
  RoundButton(label, size, onClick) {
    val iconSize = when {
      icon == Glyphs.Groups -> 16.dp
      size > G.toolbarCircle -> 27.dp
      else -> 23.dp
    }
    Icon(icon, Fast.colors.foreground, iconSize)
  }
}

@Composable
private fun RoundButton(label: String, size: Dp, onClick: () -> Unit, icon: @Composable () -> Unit) {
  Box(
    Modifier.size(size).glassSurface(GlassStyle.Control, size / 2, Fast.colors.control)
      .semantics { contentDescription = label }.fastClickable(Press.Circle, onClick = onClick),
    contentAlignment = Alignment.Center,
  ) { icon() }
}

@Composable
private fun ChatsHeader(jump: (Int) -> Unit) {
  Row(
    Modifier.height(G.rootHeader).fillMaxWidth().padding(horizontal = G.rootInset),
    Arrangement.spacedBy(G.headerGap), Alignment.CenterVertically,
  ) {
    Txt("Chats", FastDesign.rootTitle, Fast.colors.foreground, Modifier.weight(1f), maxLines = 1)
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(band, Arrangement.spacedBy(G.headerGap), Alignment.CenterVertically) {
        RoundButton(Glyphs.Groups, "Groups") { jump(0) }
        RoundButton(Glyphs.Filters, "Filter") { jump(7) }
        RoundButton(Glyphs.Search, "Search") { jump(9) }
      }
    }
  }
}

@Composable
private fun ThreadHeader(progress: Float, exit: () -> Unit, toggle: () -> Unit) {
  GlassBlurBand(GlassStyle.Control) { band ->
    BoxWithConstraints(Modifier.fillMaxWidth().height(G.threadHeader).then(band), contentAlignment = Alignment.Center) {
      Row(Modifier.fillMaxWidth().padding(horizontal = G.threadInset), Arrangement.SpaceBetween) {
        RoundButton(Glyphs.ChevronLeft, "Back", onClick = exit)
        RoundButton(Glyphs.Dots, "More", onClick = toggle)
      }
      Column(
        Modifier.widthIn(max = (maxWidth - G.titleReserve).coerceAtLeast(1.dp)).height(G.threadTitleHeight)
          .glassSurface(GlassStyle.Control, G.threadTitleHeight / 2, Fast.colors.control)
          .fastClickable(Press.Row, onClick = toggle).padding(horizontal = G.threadTitlePadding),
        Arrangement.spacedBy(1.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
          Txt("Gradient editor", FastDesign.threadTitle, Fast.colors.foreground, Modifier.weight(1f, false), maxLines = 1)
          Icon(Glyphs.ChevronDown, Fast.colors.glassMuted, 15.dp, Modifier.graphicsLayer { scaleY = 1f - 2f * progress })
        }
        Txt("Working · 2m 14s", FastDesign.threadStatus, Fast.colors.glassMuted, maxLines = 1)
      }
    }
  }
}

@Composable
private fun ProjectMenu(modifier: Modifier, progress: Float, close: () -> Unit) {
  Row(
    modifier.padding(horizontal = G.rootInset).widthIn(max = G.titlePanelWidth).fillMaxWidth().height(60.dp)
      .graphicsLayer {
        transformOrigin = TransformOrigin(0.5f, 0f)
        scaleX = 0.95f + 0.05f * progress
        scaleY = scaleX
        translationY = (-7).dp.toPx() * (1f - progress)
        alpha = 1f - (1f - progress) * (1f - progress) * (1f - progress)
      }
      .glassSurface(GlassStyle.TitlePanel, G.menuOuter).fastClickable(Press.Row, onClick = close)
      .padding(horizontal = 18.dp),
    Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
  ) {
    Icon(Glyphs.Folder, Fast.colors.foreground, 22.dp)
    Txt("Studio", Fast.type.chatRow, Fast.colors.foreground, Modifier.weight(1f), maxLines = 1)
    Icon(Glyphs.PullRequest, Fast.colors.glassMuted, 17.dp)
    Txt("main", Fast.type.footnote, Fast.colors.glassMuted)
    Icon(Glyphs.ChevronRight, Fast.colors.glassMuted, 16.dp)
  }
}

private val Microphone = Glyph("M9 5a3 3 0 1 1 6 0v7a3 3 0 1 1 -6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3")

@Composable
private fun Composer(model: Int, toggle: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = G.threadDockInset).height(G.composerHeight)
      .glassSurface(GlassStyle.Composer, G.composerRadius, Fast.colors.control).padding(4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(44.dp).fastClickable(Press.Circle, onClick = toggle), contentAlignment = Alignment.Center) {
      Icon(Glyphs.Plus, Fast.colors.foreground, 25.dp)
    }
    Txt("Ask anything", Fast.type.body, Fast.colors.glassMuted, Modifier.weight(1f), maxLines = 1)
    Box(Modifier.size(44.dp).semantics { contentDescription = "Choose model" }.fastClickable(Press.Circle, onClick = toggle), contentAlignment = Alignment.Center) {
      ProviderMark(models[model].first, size = 22.dp, onGlass = LocalGlass.current.tier.capturesBackdrop)
    }
    Icon(Microphone, Fast.colors.foreground, 23.dp, Modifier.padding(10.dp))
  }
}

@Composable
private fun Dock(narrow: Boolean, height: Dp, jump: (Int) -> Unit) {
  var index by remember { mutableIntStateOf(0) }
  val position = animateFloatAsState(index.coerceAtLeast(0).toFloat(), FastMotion.spec(FastMotion.CONTROL), label = "Tab")
  val tabs = remember {
    listOf(TabDestination.Chats, TabDestination.Pulls, TabDestination.Usage, TabDestination.Settings).map { it.navTab({}, {}) }
  }
  GlassBlurBand(GlassStyle.Control) { band ->
    Row(
      Modifier.fillMaxWidth().padding(horizontal = if (narrow) G.narrowDockInset else G.rootInset).then(band),
      Arrangement.spacedBy(if (narrow) G.narrowDockGap else G.dockGap), Alignment.CenterVertically,
    ) {
      Box {
        RoundButton(Glyphs.Inbox, "Inbox, 9 waiting", height) { index = -1; jump(4) }
        Box(Modifier.align(Alignment.TopEnd).offset((-4).dp, 4.dp).size(19.dp).badgeSurface(), contentAlignment = Alignment.Center) {
          Txt("9", Fast.type.section.copy(fontSize = 13.sp), Color.White)
        }
      }
      Box(Modifier.weight(1f).height(height).glassSurface(GlassStyle.Control, height / 2, Fast.colors.control, stretch = true).padding(G.capsulePadding)) {
        if (index >= 0) {
          Spacer(Modifier.fillMaxHeight().fillMaxWidth(0.25f)
            .graphicsLayer { translationX = position.value * size.width }.dockSelection(Fast.colors.choice))
        }
        Row(Modifier.fillMaxSize()) {
          tabs.forEachIndexed { i, tab ->
            Box(
              Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = tab.label; selected = i == index }
                .fastClickable(Press.Circle) { if (index == i) jump(0) else jump(i * 3); index = i },
              contentAlignment = Alignment.Center,
            ) {
              Icon(if (i == index) tab.selectedGlyph else tab.glyph, if (i == index) Fast.colors.focus else Fast.colors.foreground, 25.dp)
            }
          }
        }
      }
      RoundButton("New thread", height, { jump(0) }) { NewThreadIcon(27.dp) }
    }
  }
}
