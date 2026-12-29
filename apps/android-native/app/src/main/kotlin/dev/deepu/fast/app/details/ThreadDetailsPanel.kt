package dev.deepu.fast.app.details

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.details.forModel
import dev.deepu.fast.core.details.runningStep
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onEach

@Composable
fun ThreadDetailsPanel(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  onOpenFiles: () -> Unit,
  onOpenChanges: (Workspace) -> Unit,
  onDismiss: () -> Unit,
  quickActions: @Composable () -> Unit = {},
) {
  BackHandler(onBack = onDismiss)
  val theme = Fast.theme
  val header = model.header
  val visible = visibleTools(core, ref, model.confirmedSession)
  val tools = visible.tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless { header.workspace == ThreadWorkspace.WorktreeMissing || header.workspace == ThreadWorkspace.WorktreeComing }
  var refresh by remember { mutableIntStateOf(0) }
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    Box(Modifier.matchParentSize().background(theme.colors.floatingFill.copy(alpha = 0.65f)).tap(onClick = onDismiss))
    Column(
      Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(theme.space.gutter),
      verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
    ) {
      Column(
        Modifier.fillMaxWidth().background(theme.colors.groupedCard, theme.radius.cardShape).tap {}.padding(theme.space.cardPad),
        verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt(DetailsWords.status(model, visible.row), theme.type.headlineBold, theme.colors.foreground, Modifier.weight(1f), maxLines = 3)
          if (tools != null) IconButton(Glyphs.Refresh, "Refresh details", { refresh++ })
          IconButton(Glyphs.Close, "Close details", onDismiss)
        }
        val active = visible.row?.activeRunId ?: model.stop?.takeUnless { it.leftBehind }?.run
        val details = key(tools, active, header.activeProviderThreadId, refresh) { projection(tools, ref, header.activeProviderThreadId) }
        details?.runningStep(active)?.let { Txt(it, theme.type.body, theme.colors.foreground) }
        val branch = when (header.branch) {
          "HEAD" -> "Detached HEAD"
          null -> if (header.worktreePath != null) "Detached HEAD" else null
          else -> header.branch
        }
        Detail(listOfNotNull(header.project ?: header.projectRoot, branch, visible.host.takeIf { it.isNotEmpty() }).joinToString(" · "))
        Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
          FastButton("Files", ButtonTone.Secondary, {
            if (workspace != null && tools.workspace(ref.threadId) == workspace) {
              onDismiss()
              onOpenFiles()
            }
          }, Modifier.weight(1f), enabled = workspace != null)
          FastButton("Changes", ButtonTone.Secondary, {
            if (workspace != null && tools.workspace(ref.threadId) == workspace) {
              onDismiss()
              onOpenChanges(workspace)
            }
          }, Modifier.weight(1f), enabled = workspace != null)
        }
        if (workspace == null) Detail("Workspace unavailable")
        val instance = header.selection?.instanceId ?: header.providerInstanceId
        val modelName = header.selection?.model ?: header.model
        key(tools, instance, modelName, refresh) {
          val limits by produceState<Pair<String, List<String>>?>(null) {
            if (tools == null || instance == null) return@produceState
            val config = (tools.config() as? ToolResult.Ok)?.value ?: return@produceState
            if (config.facts.confirmedSession !== tools.identity) return@produceState
            val provider = config.facts.providers.firstOrNull { it.instanceId == instance } ?: return@produceState
            val usage = config.usage[instance]?.forModel(provider, modelName)
            value = provider.label to (usage?.let { DetailsWords.usage(it, System.currentTimeMillis()) } ?: emptyList())
          }
          val label = listOfNotNull(limits?.first ?: instance, modelName).joinToString(" · ")
          if (label.isNotBlank()) Txt(label, theme.type.footnoteMedium, theme.colors.foreground)
          details?.context?.let { Detail(DetailsWords.context(it)) }
          limits?.second?.forEach { Detail(it) }
        }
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
      quickActions()
    }
  }
}

@Composable
private fun Detail(text: String) = Txt(text, Fast.type.footnote, Fast.colors.foregroundMuted)

@OptIn(FlowPreview::class)
@Composable
private fun projection(tools: HostTools?, ref: ThreadRef, provider: String?): ThreadDetails? {
  val details by produceState<ThreadDetails?>(null) {
    if (tools == null) return@produceState
    tools.detailsRevisions(ref.threadId).onEach { value = null }.debounce(120L).collectLatest {
      val reply = tools.details(ref.threadId) as? ToolResult.Ok
      value = reply?.value?.takeIf { it.activeProviderThreadId == provider }
    }
  }
  return details
}
