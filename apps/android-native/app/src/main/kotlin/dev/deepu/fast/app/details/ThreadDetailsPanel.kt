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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.shape.CircleShape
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

private val homePrefix = Regex("^(?:[a-z]:)?/(?:users|home)/[^/]+(?:/|$)", RegexOption.IGNORE_CASE)

internal fun workspaceLabel(path: String): String =
  path.replace('\\', '/').replace(homePrefix, "").removePrefix("~/").trim('/').ifEmpty { "~" }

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
  open: Boolean = true,
  progress: () -> Float = { 1f },
  anchorBottom: Dp? = null,
  pull: Modifier = Modifier,
  motion: DetailsMotion? = null,
  canStop: Boolean = false,
  sideChats: @Composable () -> Unit = {},
  quickActions: @Composable () -> Unit = {},
) {
  val header = model.header
  val visible = visibleTools(core, ref, model.confirmedSession)
  val tools = visible.tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless { header.workspace == ThreadWorkspace.WorktreeMissing || header.workspace == ThreadWorkspace.WorktreeComing }
  var refresh by remember { mutableIntStateOf(0) }
  val opened = remember(ref) { mutableStateOf(false) }
  val reload = remember(tools, refresh) { opened.value || refresh > 0 }
  if (tools != null) SideEffect { opened.value = true }
  val active = visible.row?.activeRunId ?: model.stop?.takeUnless { it.leftBehind }?.run
  val details = key(tools, active, header.activeProviderThreadId) {
    projection(tools, ref, header.activeProviderThreadId, refresh, reload)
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
  BackHandler(enabled = open, onBack = onDismiss)
  DetailsFrame(progress, onDismiss, quickActions, anchorBottom, pull, motion) {
    DetailsLead(lead ?: DetailsWords.status(model, visible.row), header.project, header.forDisplay().branch,
      if (request == null) null else onDismiss)
    if (!header.family.takesMessages || header.workspace == ThreadWorkspace.WorktreeMissing) {
      Words.place(header.forDisplay().copy(projectRoot = null), null)?.let { Detail(it) }
      header.projectRoot?.let { Detail("Project: ${workspaceLabel(it)}") }
    }
    SectionRule()
    fun current() = workspace != null && tools?.workspace(ref.threadId) == workspace
    if (workspace != null) DetailRow(Glyphs.Folder, "Files") { if (current()) onOpenFiles() }
    if (workspace != null) DetailRow(Glyphs.Changes, "Changes") { if (current()) onOpenChanges(workspace) }
    if (workspace != null && onGit != null) DetailRow(BranchGlyph, "Git", header.forDisplay().branch, onClick = onGit)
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
    val hasWork = model.running.isNotEmpty() || canStop
    if (terminal || hasWork) SectionRule()
    if (workspace != null && onTerminal != null && (tools.canOperateTerminal || tools.canReadTerminal)) {
      DetailRow(Glyphs.Terminal, "Terminal") { if (current()) onTerminal(workspace) }
    }
    if (hasWork) DetailRow(PeopleGlyph, if (agents > 0) "Agents" else "Running now",
      if (agents > 0) "$agents running" else null, onClick = onAgents)
    sideChats()
    val cpu by produceState<String?>(null, tools, refresh) {
      value = (tools?.resources(refresh = reload) as? ToolResult.Ok)?.value?.let(DetailsWords::cpu)
    }
    var more by rememberSaveable { mutableStateOf(false) }
    if (visible.host.isNotBlank() || cpu != null) {
      SectionRule()
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { DetailRow(ComputerGlyph, visible.host.ifBlank { "Computer" }, cpu, onClick = onHost) }
        if (tools != null) IconButton(Glyphs.Refresh, "Refresh details", { refresh++ }, iconSize = 18.dp)
      }
    }
    SectionRule()
    val instance = header.selection?.instanceId ?: header.providerInstanceId
    val modelName = header.selection?.model ?: header.model
    val driver = core.facts.value[ref.environmentId]?.providers?.firstOrNull { it.instanceId == instance }?.driver
    if (instance != null || modelName != null) DetailRow(Glyphs.Sparkle, "Model", modelName ?: instance,
      driver = driver ?: instance, onClick = onModel)
    DetailRow(Glyphs.Usage, "Usage", details?.context?.let(DetailsWords::context), onClick = onUsage)
    if (instance != null && onUsage != null) DetailRow(Glyphs.Usage, "Provider limits", onClick = onUsage)
    SectionRule()
    if (onFork != null || onShare != null || onHandoff != null || onGroup != null) {
      DetailRow(Glyphs.Dots, "More actions", if (more) "Hide" else null) { more = !more }
      if (more) {
        if (onHandoff != null) DetailRow(Glyphs.ArrowBackUp, "Hand off to another computer", onClick = onHandoff)
        if (onGroup != null) DetailRow(Glyphs.Folder, "Thread group", onClick = onGroup)
        if (onShare != null) DetailRow(Glyphs.Share, "Share with guest", onClick = onShare)
        if (model.confirmedSession != null && onFork != null) DetailRow(Glyphs.PullRequest, "Fork thread", onClick = onFork)
      }
    }

  }
}

internal val PhoneGlyph = Glyph("M8 2h8q2 0 2 2v16q0 2 -2 2H8q-2 0 -2 -2V4q0 -2 2 -2Z M11 18.5h2")
internal val PeopleGlyph = Glyph("M2 20v-1a6 5 0 0 1 6 -5h2a6 5 0 0 1 6 5v1 M5 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0 M16 3.5a4 4 0 0 1 0 7.5 M18 14a5 5 0 0 1 4 5v1")
internal val UnpinGlyph = Glyph("M3 3l18 18 M14.5 4l5.5 5.5 M15 4.5l-3.5 3.5 M19.5 9.5l-3.5 3.5 M8.5 9.5L7 10l-1.5 1.5 7 7L14 17l.5 -1.5 M9 15l-4.5 4.5")

@Composable
@NonRestartableComposable
internal fun RowScope.FooterDivider() {
  Spacer(Modifier.align(Alignment.CenterVertically).width(Fast.size.hairline).height(16.dp).background(Fast.colors.separator))
}

internal val ComputerGlyph = Glyph("M5 4h14a1 1 0 0 1 1 1v11H4V5a1 1 0 0 1 1 -1 M2 19h20")
internal val BranchGlyph = Glyph("M5 5a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M15 5a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M10 19a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M7 7q0 5 5 5q5 0 5 -5 M12 12v5")

@Composable
internal fun DetailsFrame(
  progress: () -> Float, dismiss: () -> Unit, footer: @Composable () -> Unit,
  anchorBottom: Dp? = null, pull: Modifier = Modifier, motion: DetailsMotion? = null, body: @Composable ColumnScope.() -> Unit,
) {
  val top = anchorBottom ?: (appBarTop() + 51.dp)
  Box(Modifier.fillMaxSize().modalBarrier(dismiss), contentAlignment = Alignment.TopCenter) {
    PullDownPanel(top, progress, motion) {
      Box(Modifier.fillMaxWidth().height(24.dp).then(pull), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(36.dp, 4.dp).background(Fast.colors.iconMuted, CircleShape))
      }
      val scroll = rememberScrollState()
      Column(Modifier.weight(1f, false).then(motion?.body(scroll) ?: Modifier).verticalScroll(scroll), content = body)
      SectionRule()
      footer()
    }
  }
}

@Composable
@NonRestartableComposable
private fun PullDownPanel(top: Dp, progress: () -> Float, motion: DetailsMotion?, content: @Composable ColumnScope.() -> Unit) {
  Column(
    Modifier.padding(top = top + 6.dp, start = 16.dp, end = 16.dp, bottom = 12.dp).navigationBarsPadding()
      .widthIn(max = G.titlePanelWidth).fillMaxWidth()
      .clipToBounds().onSizeChanged { motion?.measure(it.height) }
      .graphicsLayer { translationY = -(1f - progress()) * size.height }
      .glassSurface(GlassStyle.TitlePanel, G.titlePanelRadius).clip(PanelShape(G.titlePanelRadius))
      .modalBarrier()
      .padding(horizontal = 9.dp).padding(bottom = 9.dp),
    content = content,
  )
}

@Composable
@NonRestartableComposable
internal fun DetailsLead(text: String, project: String?, branch: String?, action: (() -> Unit)? = null) {
  val colors = Fast.colors
  Column(Modifier.fillMaxWidth().clip(PanelShape(G.menuInner))
    .then(if (action != null) Modifier.fastClickable(FastPressFeedback.Row, onClick = action) else Modifier)
    .padding(horizontal = 9.dp, vertical = 4.dp)) {
    Txt(text, Fast.type.bodyMedium.copy(fontSize = 17.sp), colors.foreground, maxLines = 2)
    if (project != null || branch != null) Row(Modifier.heightIn(min = 40.dp),
      Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      if (project != null) {
        Icon(Glyphs.Folder, colors.glassMuted, 17.dp)
        Txt(project, Fast.type.meta, colors.glassMuted, Modifier.weight(1f, false), maxLines = 1)
      }
      if (branch != null) Row(Modifier.weight(1f, false), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        Icon(BranchGlyph, colors.glassMuted, 15.dp)
        Txt(branch, Fast.type.meta, colors.glassMuted, maxLines = 1)
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun SectionRule() {
  Spacer(Modifier.fillMaxWidth().padding(vertical = 3.dp).height(Fast.size.hairline).background(Fast.colors.separator))
}

@Composable
@NonRestartableComposable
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
private fun projection(tools: HostTools?, ref: ThreadRef, provider: String?, refresh: Int, reload: Boolean): ThreadDetails? {
  val details by produceState<ThreadDetails?>(null, refresh) {
    if (tools == null) return@produceState
    var first = true
    tools.detailsRevisions(ref.threadId).collectLatest {
      if (!first) delay(120L)
      val reply = tools.details(ref.threadId, refresh = first && reload) as? ToolResult.Ok
      first = false
      value = reply?.value?.takeIf { it.activeProviderThreadId == provider }
    }
  }
  return details
}
