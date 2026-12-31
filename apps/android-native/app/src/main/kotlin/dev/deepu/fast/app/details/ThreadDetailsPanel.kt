package dev.deepu.fast.app.details

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.actions.ThreadSheet
import dev.deepu.fast.app.actions.ThreadSheetState
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.details.forModel
import dev.deepu.fast.core.details.runningStep
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadWorkspace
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
  quickActions: @Composable (ThreadSheetState) -> Unit = {},
) {
  val theme = Fast.theme
  val header = model.header
  val visible = visibleTools(core, ref, model.confirmedSession)
  val tools = visible.tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless { header.workspace == ThreadWorkspace.WorktreeMissing || header.workspace == ThreadWorkspace.WorktreeComing }
  var refresh by remember { mutableIntStateOf(0) }
  ThreadSheet(onDismiss) { sheet ->
    GroupedCard {
      Column(
        Modifier.fillMaxWidth().padding(theme.space.cardPad),
        verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt(DetailsWords.status(model, visible.row), theme.type.headlineBold, theme.colors.foreground, Modifier.weight(1f), maxLines = 3)
          if (tools != null) IconButton(Glyphs.Refresh, "Refresh details", { if (sheet.open) refresh++ })
          IconButton(Glyphs.Close, "Close details", sheet::dismiss)
        }
        val active = visible.row?.activeRunId ?: model.stop?.takeUnless { it.leftBehind }?.run
        val details = key(tools, active, header.activeProviderThreadId) {
          projection(tools, ref, header.activeProviderThreadId, refresh)
        }
        details?.runningStep(active)?.let { Txt(it, theme.type.body, theme.colors.foreground) }
        val place = Words.placeInFull(header.forDisplay(), visible.host.ifBlank { null })
        if (place.isNotBlank()) Detail(place)
        Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
          FastButton("Files", ButtonTone.Secondary, {
            if (workspace != null && tools.workspace(ref.threadId) == workspace) {
              sheet.finish {
                onDismiss()
                onOpenFiles()
              }
            }
          }, Modifier.weight(1f), enabled = workspace != null)
          FastButton("Changes", ButtonTone.Secondary, {
            if (workspace != null && tools.workspace(ref.threadId) == workspace) {
              sheet.finish {
                onDismiss()
                onOpenChanges(workspace)
              }
            }
          }, Modifier.weight(1f), enabled = workspace != null)
        }
        if (workspace != null && onTerminal != null && (tools.canOperateTerminal || tools.canReadTerminal)) {
          FastButton("Open Terminal", ButtonTone.Secondary, {
            if (tools.workspace(ref.threadId) == workspace) sheet.finish {
              onDismiss()
              onTerminal(workspace)
            }
          }, Modifier.fillMaxWidth())
        }
        if (workspace != null && onGit != null) GroupedRow("Git", subtitle = header.branch, onClick = { sheet.finish(onGit) })
        if (onHandoff != null) GroupedRow("Hand off to another computer", onClick = { sheet.finish(onHandoff) })
        if (onGroup != null) GroupedRow("Thread group", onClick = { sheet.finish(onGroup) })
        if (onShare != null) GroupedRow("Share with guest", onClick = { sheet.finish(onShare) })
        if (model.confirmedSession != null && onFork != null) GroupedRow("Fork thread", onClick = { sheet.finish(onFork) })
        if (workspace == null) Detail("Workspace unavailable")
        val instance = header.selection?.instanceId ?: header.providerInstanceId
        val modelName = header.selection?.model ?: header.model
        key(tools, instance, modelName, refresh) {
          val limits by produceState<Triple<String, String, List<String>>?>(null) {
            if (tools == null || instance == null) return@produceState
            val config = (tools.config() as? ToolResult.Ok)?.value ?: return@produceState
            if (config.facts.confirmedSession !== tools.identity) return@produceState
            val provider = config.facts.providers.firstOrNull { it.instanceId == instance } ?: return@produceState
            val usage = config.usage[instance]?.forModel(provider, modelName)
            value = Triple(provider.label, provider.driver, usage?.let { DetailsWords.usage(it, System.currentTimeMillis()) }.orEmpty())
          }
          val label = listOfNotNull(limits?.first ?: instance, modelName).joinToString(" · ")
          if (label.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
              limits?.let { ProviderMark(it.second, size = theme.size.iconSmall) }
              Txt(label, theme.type.footnoteMedium, theme.colors.foreground)
            }
          }
          details?.context?.let { Detail(DetailsWords.context(it)) }
          limits?.third?.forEach { Detail(it) }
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
    }
    quickActions(sheet)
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
