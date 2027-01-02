package dev.deepu.fast.app.projects

import dev.deepu.fast.app.design.FastGeometry
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import dev.deepu.fast.app.settings.EditorPage
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.projects.*

private enum class Choice(val title: String) {
  Model("Default model"), Fallback("Fallback model"), Workspace("Workspace"), Permission("Permissions")
}

private val PermissionMode.label get() = when (this) {
  PermissionMode.Ask -> "Ask for approval"
  PermissionMode.Edits -> "Auto-accept edits"
  PermissionMode.Auto -> "Auto"
  PermissionMode.Full -> "Full access"
}

private fun ModelSelection?.description() = if (this == null) "None" else "$instanceId · $model"

@Composable
fun WorkspaceDefaultsSheet(
  host: AdminHost,
  project: ProjectId?,
  onDismiss: () -> Unit,
  onBack: () -> Unit = onDismiss,
  onSave: (WorkspaceDefaults, WorkspaceDefaults?) -> Unit,
) {
  val initial = remember(host.machine.owner, project) { host.defaultsFor(project) } ?: return
  var draft by remember(initial) { mutableStateOf(initial) }
  var choice by remember { mutableStateOf<Choice?>(null) }
  var days by remember(initial) { mutableStateOf(initial.inactiveDays?.toString() ?: "7") }
  val selected = choice
  val projectName = host.projects.find { it.ref.projectId == project }?.title
  val label = listOfNotNull(host.machine.label, projectName).joinToString(" · ")
  if (selected != null) {
    ActionSheet(selected.title, { choice = null }) {
      when (selected) {
        Choice.Workspace -> ChoiceCard {
          if (project == null) SectionRow("Automatic", onClick = { draft = draft.copy(workspace = null); choice = null })
          for ((index, mode) in WorkspaceMode.entries.withIndex()) {
            if (project == null || index > 0) SectionDivider()
            SectionRow(mode.name, onClick = { draft = draft.copy(workspace = mode); choice = null })
          }
        }
        Choice.Permission -> ChoiceCard {
          for ((index, mode) in PermissionMode.entries.withIndex()) {
            if (index > 0) SectionDivider()
            SectionRow(mode.label, onClick = { draft = draft.copy(permission = mode); choice = null })
          }
        }
        Choice.Model, Choice.Fallback -> {
          val fallback = selected == Choice.Fallback
          ModelChoices(host.machine.models, if (fallback) draft.fallback else draft.model) {
            draft = if (fallback) draft.copy(fallback = it) else draft.copy(model = it)
            choice = null
          }
        }
      }
    }
    return
  }

  EditorPage("Workspace defaults", onBack) {
    Txt(label, Fast.type.footnote, Fast.colors.foregroundMuted)
    SectionCard {
      SectionRow("Default model", subtitle = draft.model.description(), onClick = { choice = Choice.Model })
      SectionDivider()
      if (project == null) {
        SectionRow("Fallback model", subtitle = draft.fallback.description(), onClick = { choice = Choice.Fallback })
      } else {
        SectionRow("Fallback model", subtitle = "From machine · " + initial.fallback.description())
      }
      SectionDivider()
      SectionRow("Workspace", value = draft.workspace?.name ?: "Automatic", onClick = { choice = Choice.Workspace })
      SectionDivider()
      SectionRow("Permissions", subtitle = draft.permission.label, onClick = { choice = Choice.Permission })
    }
    Txt("Auto-settle conversations", Fast.type.bodyBold, Fast.colors.foreground)
    val enabled = draft.inactiveDays != null
    val validDays = days.toIntOrNull()?.takeIf { it in 1..90 }
    SectionCard {
      Toggle("After a merge", draft.settleMerged) { draft = draft.copy(settleMerged = it) }
      SectionDivider()
      Toggle("After inactivity", enabled) { draft = draft.copy(inactiveDays = if (it) validDays ?: 7 else null) }
      if (enabled) {
        SectionDivider()
        Toggle("Keep open pull requests", draft.keepPullRequests) { draft = draft.copy(keepPullRequests = it) }
      }
    }
    if (enabled) {
      TextEntry("Inactive days (1–90)", days) {
        if (it.length <= 2 && it.all(Char::isDigit)) {
          days = it
          it.toIntOrNull()?.takeIf { n -> n in 1..90 }?.let { n -> draft = draft.copy(inactiveDays = n) }
        }
      }
    }
    SheetButton("Save defaults", { onSave(initial, draft) },
      enabled = host.editable && (!enabled || validDays != null) && draft != initial)
    if (project != null && project in host.overrides) {
      SheetButton("Use machine defaults", { onSave(initial, null) }, ButtonTone.Secondary, host.editable)
    }
  }
}

@Composable
@NonRestartableComposable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
  SectionRow(label, trailing = { FastSwitch(checked, change, Modifier.semantics { contentDescription = label }) })
}

@Composable
@NonRestartableComposable
private fun ChoiceCard(content: @Composable ColumnScope.() -> Unit) {
  SectionCard(Modifier.border(Fast.size.hairline, Fast.colors.border, RoundedCornerShape(FastGeometry.groupRadius)), content = content)
}

@Composable
private fun ModelChoices(models: List<ModelSelection>, current: ModelSelection?, select: (ModelSelection?) -> Unit) {
  var provider by remember { mutableStateOf(current?.instanceId.orEmpty()) }
  var name by remember { mutableStateOf(current?.model.orEmpty()) }
  TextEntry("Provider instance", provider) { provider = it }
  TextEntry("Model ID", name) { name = it }
  SheetButton("Use model", { select(ModelSelection(provider.trim(), name.trim())) },
    enabled = validModel(provider.trim(), name))
  ChoiceCard {
    SectionRow("None", onClick = { select(null) })
    models.asSequence().filter {
      (name == current?.model || it.model.contains(name, true)) &&
        (provider == current?.instanceId || it.instanceId.orEmpty().contains(provider, true))
    }.take(12).toList().forEach { model ->
      SectionDivider()
      SectionRow(model.model, subtitle = model.instanceId, onClick = { select(model) })
    }
  }
}
