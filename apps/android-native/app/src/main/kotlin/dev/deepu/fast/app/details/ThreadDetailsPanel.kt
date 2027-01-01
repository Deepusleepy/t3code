package dev.deepu.fast.app.details

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.glassSurface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.theme.ProviderMark
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.details.forModel
import dev.deepu.fast.core.details.runningStep
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.pulls.PullRequestCodec
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal fun ThreadHeader.forDisplay(): ThreadHeader =
  if (branch == "HEAD" || (branch == null && worktreePath != null)) copy(branch = "Detached HEAD") else this

@Composable
internal fun ThreadDetailsPanel(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  onOpenFiles: () -> Unit,
  onOpenChanges: (Workspace) -> Unit,
  onDismiss: () -> Unit,
  onTerminal: ((Workspace) -> Unit)? = null,
  onGroup: (() -> Unit)? = null,
  onHandoff: (() -> Unit)? = null,
  onShare: (() -> Unit)? = null,
  onGit: (() -> Unit)? = null,
  onFork: (() -> Unit)? = null,
  onAgents: (() -> Unit)? = null,
  onHost: (() -> Unit)? = null,
  onModel: (() -> Unit)? = null,
  onUsage: (() -> Unit)? = null,
  progress: () -> Float = { 1f },
  sideChats: @Composable () -> Unit = {},
  quickActions: @Composable () -> Unit = {},
) {
  val header = model.header
  val visible = visibleTools(core, ref, model.confirmedSession)
  val tools = visible.tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless { header.workspace == ThreadWorkspace.WorktreeMissing || header.workspace == ThreadWorkspace.WorktreeComing }
  var refresh by remember { mutableIntStateOf(0) }
  val active = visible.row?.activeRunId ?: model.stop?.takeUnless { it.leftBehind }?.run
  val details = key(tools, active, header.activeProviderThreadId) {
    projection(tools, ref, header.activeProviderThreadId, refresh)
  }
  val links = remember(visible.row?.pullRequests, ref) {
    visible.row?.pullRequests?.let { raw ->
      runCatching { PullRequestCodec.threadLinks(ref, raw) }.getOrNull()
    }.orEmpty().filter { it.source != "stack-dismissed" }
  }
  val request = model.requests.firstOrNull { it.answerable }
  val lead = when (request) {
    is ApprovalCard -> request.title ?: Words.requestType(request.type)
    is QuestionCard -> request.prompts.firstOrNull()?.prompt
    else -> details?.runningStep(active)
  }
  BackHandler(onBack = onDismiss)
  DetailsFrame(progress, onDismiss, quickActions) {
    DetailsLead(lead ?: DetailsWords.status(model, visible.row), header.project, header.forDisplay().branch,
      if (request == null) null else onDismiss)
    if (!header.family.takesMessages || header.workspace == ThreadWorkspace.WorktreeMissing) {
      Words.place(header.forDisplay(), null)?.let { Detail(it) }
      header.projectRoot?.let { Detail("Project: $it") }
    }
    SectionRule()
    fun current() = workspace != null && tools?.workspace(ref.threadId) == workspace
    if (workspace != null) DetailRow(Glyphs.Folder, "Files") { if (current()) onOpenFiles() }
    if (workspace != null) DetailRow(Glyphs.Changes, "Changes") { if (current()) onOpenChanges(workspace) }
    if (workspace != null && onGit != null) DetailRow(Glyphs.PullRequest, "Git", header.forDisplay().branch, onClick = onGit)
    val uri = LocalUriHandler.current
    var showLinks by rememberSaveable { mutableStateOf(false) }
    if (links.isNotEmpty()) DetailRow(Glyphs.PullRequest, "Pull requests", "${links.size} linked") { showLinks = !showLinks }
    if (showLinks) for (link in links.sortedBy { it.snapshot?.state }) {
      DetailRow(Glyphs.Link, "PR #${link.key.number}", link.snapshot?.title ?: link.key.repository) {
        if (link.url.startsWith("https://")) runCatching { uri.openUri(link.url) }
      }
    }
    val agents = model.running.count { it.kind == RunningKind.Subagent }
    val terminal = workspace != null && onTerminal != null && (tools.canOperateTerminal || tools.canReadTerminal)
    if (terminal || agents > 0) SectionRule()
    if (workspace != null && onTerminal != null && (tools.canOperateTerminal || tools.canReadTerminal)) {
      DetailRow(Glyphs.Terminal, "Terminal") { if (current()) onTerminal(workspace) }
    }
    if (agents > 0) DetailRow(Glyphs.Robot, "Agents", "$agents running", onClick = onAgents)
    sideChats()
    SectionRule()
    if (workspace != null) DetailRow(Glyphs.Folder, "Workspace", workspace.root)
    val load by produceState<List<String>>(emptyList(), tools, refresh) {
      value = (tools?.resources() as? ToolResult.Ok)?.value?.let(DetailsWords::load).orEmpty()
    }
    if (visible.host.isNotBlank()) DetailRow(ComputerGlyph, visible.host,
      load.firstOrNull { it.startsWith("CPU · ") }?.removePrefix("CPU · ")?.plus(" CPU"), onClick = onHost)
    val instance = header.selection?.instanceId ?: header.providerInstanceId
    val modelName = header.selection?.model ?: header.model
    key(tools, instance, modelName, refresh) {
      val limits by produceState<Pair<String, List<String>>?>(null) {
        if (tools == null || instance == null) return@produceState
        val config = (tools.config() as? ToolResult.Ok)?.value ?: return@produceState
        if (config.facts.confirmedSession !== tools.identity) return@produceState
        val provider = config.facts.providers.firstOrNull { it.instanceId == instance } ?: return@produceState
        val usage = config.usage[instance]?.forModel(provider, modelName)
        value = provider.driver to usage?.let { DetailsWords.usage(it, System.currentTimeMillis()) }.orEmpty()
      }
      if (instance != null || modelName != null) DetailRow(Glyphs.Sparkle, "Model", modelName ?: instance,
        driver = limits?.first ?: instance, onClick = onModel)
      DetailRow(Glyphs.Usage, "Usage", details?.context?.let(DetailsWords::context), onClick = onUsage)
      if (limits?.second?.isNotEmpty() == true) {
        var showLimits by rememberSaveable { mutableStateOf(false) }
        DetailRow(Glyphs.Usage, "Provider limits") { showLimits = !showLimits }
        if (showLimits) limits?.second?.forEach { Detail(it) }
      }
    }
    SectionRule()
    var more by rememberSaveable { mutableStateOf(false) }
    if (onFork != null || onShare != null || onHandoff != null || onGroup != null) {
      DetailRow(Glyphs.Dots, "More actions", if (more) "Hide" else null) { more = !more }
      if (more) {
        if (onHandoff != null) DetailRow(Glyphs.ArrowBackUp, "Hand off to another computer", onClick = onHandoff)
        if (onGroup != null) DetailRow(Glyphs.Folder, "Thread group", onClick = onGroup)
        if (onShare != null) DetailRow(Glyphs.Share, "Share with guest", onClick = onShare)
        if (model.confirmedSession != null && onFork != null) DetailRow(Glyphs.PullRequest, "Fork thread", onClick = onFork)
      }
    }
    if (tools != null) Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f).padding(start = 9.dp)) {
        load.filter { it.startsWith("RAM ·") || more }.forEach { Detail(it) }
      }
      IconButton(Glyphs.Refresh, "Refresh details", { refresh++ }, iconSize = 18.dp)
    }
  }
}

internal val ComputerGlyph = Glyph("M5 4h14a1 1 0 0 1 1 1v11H4V5a1 1 0 0 1 1 -1 M2 19h20")
internal val BranchGlyph = Glyph("M5 5a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M15 5a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M10 19a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M7 7q0 5 5 5q5 0 5 -5 M12 12v5")

@Composable
internal fun DetailsFrame(progress: () -> Float, dismiss: () -> Unit, footer: @Composable () -> Unit, body: @Composable ColumnScope.() -> Unit) {
  val top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
  val colors = Fast.colors
  Box(Modifier.fillMaxSize().modalBarrier(dismiss), contentAlignment = Alignment.TopCenter) {
    Spacer(Modifier.fillMaxSize().graphicsLayer { alpha = progress() }.background(colors.scrim.copy(alpha = if (colors.isDark) .38f else .22f)))
    Column(Modifier.padding(top = top + 60.dp, start = 16.dp, end = 16.dp, bottom = 12.dp).navigationBarsPadding()
      .widthIn(max = G.titlePanelWidth).fillMaxWidth().graphicsLayer {
        val p = progress()
        val remaining = 1f - p
        transformOrigin = TransformOrigin(.5f, 0f)
        translationY = -7.dp.toPx() * remaining
        scaleX = .95f + .05f * p
        scaleY = scaleX
        alpha = 1f - remaining * remaining * remaining
      }.glassSurface(GlassStyle.TitlePanel, G.titlePanelRadius).clip(PanelShape(G.titlePanelRadius))
      .modalBarrier().padding(9.dp)) {
      Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()), content = body)
      SectionRule()
      footer()
      Spacer(Modifier.align(Alignment.CenterHorizontally).padding(top = 3.dp).size(30.dp, 3.dp).background(colors.foreground.copy(alpha = .27f), PanelShape(2.dp)))
    }
  }
}

@Composable
internal fun DetailsLead(text: String, project: String?, branch: String?, action: (() -> Unit)? = null) {
  val colors = Fast.colors
  Column(Modifier.fillMaxWidth().clip(PanelShape(G.menuInner))
    .then(if (action != null) Modifier.fastClickable(FastPressFeedback.Row, onClick = action) else Modifier)
    .padding(horizontal = 9.dp, vertical = 4.dp)) {
    Txt(text, Fast.type.bodyMedium.copy(fontSize = 17.sp), colors.foreground, maxLines = 2)
    if (project != null || branch != null) Row(Modifier.heightIn(min = 40.dp),
      Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      if (project != null) {
        ProjectChip(project, size = 16.dp)
        Txt(project, Fast.type.meta, colors.glassMuted, Modifier.weight(1f, false), maxLines = 1)
      }
      if (branch != null) Row(Modifier.weight(1f, false).background(colors.foreground.copy(alpha = .045f), PanelShape(14.dp))
        .padding(horizontal = 7.dp, vertical = 4.dp), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        Icon(BranchGlyph, colors.glassMuted, 15.dp)
        Txt(branch, Fast.type.meta, colors.glassMuted, maxLines = 1)
      }
    }
  }
}

@Composable
internal fun SectionRule() {
  Spacer(Modifier.fillMaxWidth().padding(vertical = 3.dp).height(Fast.size.hairline).background(Fast.colors.separator))
}

@Composable
internal fun DetailRow(glyph: Glyph, label: String, value: String? = null, enabled: Boolean = true, driver: String? = null, onClick: (() -> Unit)? = null) {
  val colors = Fast.colors
  val action = if (onClick == null) Modifier else Modifier.fastClickable(FastPressFeedback.Row, enabled, onClick)
  Row(Modifier.fillMaxWidth().heightIn(min = if (glyph == Glyphs.Usage) 48.dp else G.toolRowHeight)
    .clip(PanelShape(G.menuInner)).then(action).padding(horizontal = 9.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    if (driver == null) Icon(glyph, colors.foreground, 20.dp) else ProviderMark(driver, size = 20.dp)
    Txt(label, Fast.type.body, if (enabled) colors.foreground else colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    if (value != null) Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
      Txt(value, Fast.type.meta, colors.foregroundMuted, maxLines = 1)
    }
  }
}

@Composable
private fun Detail(text: String) = Txt(text, Fast.type.footnote, Fast.colors.foregroundMuted)

@Composable
private fun projection(tools: HostTools?, ref: ThreadRef, provider: String?, refresh: Int): ThreadDetails? {
  val details by produceState<ThreadDetails?>(null, refresh) {
    if (tools == null) return@produceState
    var first = true
    tools.detailsRevisions(ref.threadId).collectLatest {
      if (!first) delay(120L)
      first = false
      val reply = tools.details(ref.threadId) as? ToolResult.Ok
      value = reply?.value?.takeIf { it.activeProviderThreadId == provider }
    }
  }
  return details
}
