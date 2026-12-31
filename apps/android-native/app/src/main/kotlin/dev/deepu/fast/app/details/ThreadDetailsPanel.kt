package dev.deepu.fast.app.details

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.actions.ThreadSheet
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.ProviderMark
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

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
  val theme = Fast.theme
  val header = model.header
  val visible = visibleTools(core, ref, model.confirmedSession)
  val tools = visible.tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless { header.workspace == ThreadWorkspace.WorktreeMissing || header.workspace == ThreadWorkspace.WorktreeComing }
  var refresh by remember { mutableIntStateOf(0) }
  ThreadSheet(onDismiss) { dismiss ->
    GroupedCard {
      Column(
        Modifier.fillMaxWidth().padding(theme.space.cardPad),
        verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt(DetailsWords.status(model, visible.row), theme.type.headlineBold, theme.colors.foreground, Modifier.weight(1f), maxLines = 3)
          if (tools != null) IconButton(Glyphs.Refresh, "Refresh details", { refresh++ })
          IconButton(Glyphs.Close, "Close details", dismiss)
        }
        val active = visible.row?.activeRunId ?: model.stop?.takeUnless { it.leftBehind }?.run
        val details = key(tools, active, header.activeProviderThreadId) {
          projection(tools, ref, header.activeProviderThreadId, refresh)
        }
        details?.runningStep(active)?.let { Txt(it, theme.type.body, theme.colors.foreground) }
        val place = Words.placeInFull(header, visible.host.ifBlank { null })
        if (place.isNotBlank()) Detail(place)
        if (header.branch == "HEAD" || (header.branch == null && header.worktreePath != null)) Detail("Detached HEAD")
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
    quickActions()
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
