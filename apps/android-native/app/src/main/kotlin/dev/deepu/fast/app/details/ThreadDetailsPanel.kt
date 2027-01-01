package dev.deepu.fast.app.details

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
  quickActions: @Composable () -> Unit = {},
) {
  val theme = Fast.theme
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
  val scroll = rememberScrollState()
  BackHandler(onBack = onDismiss)
  Box(Modifier.fillMaxSize().background(theme.colors.scrim.copy(alpha = .14f)).modalBarrier(onDismiss)
    .padding(top = appBarTop() + 56.dp).navigationBarsPadding().padding(horizontal = 12.dp).padding(bottom = 12.dp),
    contentAlignment = Alignment.TopCenter) {
    Column(Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().glassSurface(GlassStyle.TitlePanel, 30.dp).clip(RoundedCornerShape(30.dp))
      .modalBarrier().padding(10.dp)) {
      Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
        Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
          val action = if (request != null) Modifier.tap(onClick = onDismiss).heightIn(min = theme.size.touch) else Modifier
          Box(Modifier.weight(1f).then(action), contentAlignment = Alignment.CenterStart) {
            Txt(lead ?: DetailsWords.status(model, visible.row), theme.type.bodyMedium, theme.colors.foreground, maxLines = 2)
          }
          if (tools != null) IconButton(Glyphs.Refresh, "Refresh details", { refresh++ }, iconSize = 18.dp)
          IconButton(Glyphs.Close, "Close details", onDismiss, iconSize = 18.dp)
        }
        val place = if (!header.family.takesMessages) Words.place(header.forDisplay(), null).orEmpty()
          else listOfNotNull(header.project, header.forDisplay().branch).joinToString(" · ")
        if (place.isNotBlank()) Txt(place, theme.type.footnote, theme.colors.foregroundMuted,
          Modifier.padding(start = 10.dp, bottom = 10.dp), maxLines = 1)
        GroupedDivider()
        fun current() = workspace != null && tools?.workspace(ref.threadId) == workspace
        DetailRow(Glyphs.Folder, "Files", enabled = workspace != null) { if (current()) onOpenFiles() }
        DetailRow(Glyphs.Changes, "Changes", enabled = workspace != null) { if (workspace != null && current()) onOpenChanges(workspace) }
        if (workspace != null && onGit != null) DetailRow(Glyphs.PullRequest, "Git", header.forDisplay().branch, onClick = onGit)
        val uri = LocalUriHandler.current
        for (link in links.sortedBy { it.snapshot?.state }) {
          DetailRow(Glyphs.Link, "PR #${link.key.number}", link.snapshot?.title ?: link.key.repository) {
            if (link.url.startsWith("https://")) runCatching { uri.openUri(link.url) }
          }
        }
        if (workspace != null && onTerminal != null && (tools.canOperateTerminal || tools.canReadTerminal)) {
          DetailRow(Glyphs.Terminal, "Terminal") { if (current()) onTerminal(workspace) }
        }
        val agents = model.running.count { it.kind == RunningKind.Subagent }
        if (agents > 0) DetailRow(Glyphs.Robot, "Agents", "$agents running", onClick = onAgents)
        GroupedDivider()
        DetailRow(Glyphs.Folder, "Workspace", workspace?.root ?: "Unavailable")
        DetailRow(Glyphs.Globe, "Computer", visible.host, onClick = onHost)
        val instance = header.selection?.instanceId ?: header.providerInstanceId
        val modelName = header.selection?.model ?: header.model
        key(tools, instance, modelName, refresh) {
          val limits by produceState<Pair<String, List<String>>?>(null) {
            if (tools == null || instance == null) return@produceState
            val config = (tools.config() as? ToolResult.Ok)?.value ?: return@produceState
            if (config.facts.confirmedSession !== tools.identity) return@produceState
            val provider = config.facts.providers.firstOrNull { it.instanceId == instance } ?: return@produceState
            val usage = config.usage[instance]?.forModel(provider, modelName)
            value = provider.label to usage?.let { DetailsWords.usage(it, System.currentTimeMillis()) }.orEmpty()
          }
          DetailRow(Glyphs.Sparkle, "Model", modelName ?: limits?.first ?: instance, onClick = onModel)
          DetailRow(Glyphs.Usage, "Usage", details?.context?.let(DetailsWords::context), onClick = onUsage)
          limits?.second?.forEach { Detail(it) }
        }
        GroupedDivider()
        if (onHandoff != null) DetailRow(Glyphs.ArrowBackUp, "Hand off to another computer", onClick = onHandoff)
        if (onGroup != null) DetailRow(Glyphs.Folder, "Thread group", onClick = onGroup)
        if (onShare != null) DetailRow(Glyphs.Share, "Share with guest", onClick = onShare)
        if (model.confirmedSession != null && onFork != null) DetailRow(Glyphs.PullRequest, "Fork thread", onClick = onFork)
        key(tools, refresh) {
          val load by produceState<List<String>>(emptyList()) {
            val sample = (tools?.resources() as? ToolResult.Ok)?.value ?: return@produceState
            value = DetailsWords.load(sample)
          }
          load.forEachIndexed { index, line ->
            if (index == 0) Txt(line, theme.type.footnoteMedium, theme.colors.foreground) else Detail(line)
          }
        }
      }
      GroupedDivider()
      quickActions()
    }
  }
}

@Composable
internal fun DetailRow(glyph: Glyph, label: String, value: String? = null, enabled: Boolean = true, onClick: (() -> Unit)? = null) {
  val colors = Fast.colors
  val action = if (onClick == null) Modifier else Modifier.tap(enabled, onClick)
  Row(Modifier.fillMaxWidth().heightIn(min = Fast.size.touch).clip(Fast.radius.fieldShape).then(action).padding(horizontal = 10.dp),
    Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Icon(glyph, colors.iconMuted, 18.dp)
    Txt(label, Fast.type.footnoteMedium, if (enabled) colors.foreground else colors.foregroundMuted, maxLines = 1)
    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
      if (value != null) Txt(value, Fast.type.footnote, colors.foregroundMuted, maxLines = 1)
    }
    if (onClick != null) Icon(Glyphs.ChevronRight, colors.iconMuted, 14.dp) else Spacer(Modifier.width(14.dp))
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
