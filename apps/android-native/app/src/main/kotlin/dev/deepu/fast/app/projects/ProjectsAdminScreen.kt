package dev.deepu.fast.app.projects

import androidx.compose.foundation.border
import dev.deepu.fast.app.settings.displayPath
import dev.deepu.fast.app.settings.DetailSheet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.present.LogicalProjectScope
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.present.ProjectRef
import dev.deepu.fast.core.projects.*

@Composable
internal fun ProjectAdminStore.visit(page: AdminPage): ProjectAdminState {
  DisposableEffect(this, page) {
    val token = open(page)
    onDispose { exit(token) }
  }
  return state.collectAsStateWithLifecycle().value
}

@Composable
internal fun AdminList(
  title: String,
  state: ProjectAdminState,
  store: ProjectAdminStore,
  onBack: () -> Unit,
  content: LazyListScope.() -> Unit,
) {
  SettingsPage(title, onBack, actions = {
      ToolbarButton(Glyphs.Refresh, "Refresh", { state.hosts.forEach { store.refresh(it.machine.owner) } },
        enabled = !state.changing && state.hosts.none { it.busy })
  }) {
    LazyColumn(
      Modifier.fillMaxSize().navigationBarsPadding(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      if (state.hosts.isEmpty()) item("empty", contentType = "empty") { EmptyState("No machines", "Pair a machine to manage it here.") }
      content()
    }
  }
}

@Composable
internal fun ActionSheet(title: String, close: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
  DetailSheet(title, close) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      body()
    }
  }
}

@Composable
@NonRestartableComposable
internal fun SheetButton(label: String, onClick: () -> Unit, tone: ButtonTone = ButtonTone.Primary, enabled: Boolean = true) {
  PillButton(label, tone, onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled)
}

@Composable
@NonRestartableComposable
internal fun TextEntry(label: String, value: String, change: (String) -> Unit) {
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground)
    ValueField(
      value, change, Modifier.fillMaxWidth().semantics { contentDescription = label },
      textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
      cursorBrush = SolidColor(Fast.colors.primaryText),
    ) { field ->
      Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(Fast.colors.choice, Fast.radius.fieldShape)
        .border(Fast.size.hairline, Fast.colors.border, Fast.radius.fieldShape).padding(12.dp), contentAlignment = Alignment.CenterStart) { field() }
    }
  }
}

@Composable
fun ProjectsAdminScreen(store: ProjectAdminStore, onBack: () -> Unit) {
  val state = store.visit(AdminPage.Projects)
  var adding by remember(store) { mutableStateOf(false) }
  var selected by remember(store) { mutableStateOf<String?>(null) }
  var checkout by remember(store) { mutableStateOf<ProjectRef?>(null) }
  val rows = remember(state.projects) { state.projects.associateBy { it.ref } }
  AdminList("Projects", state, store, onBack) {
    if (state.hosts.isNotEmpty()) item("add", contentType = "add") { SheetButton("Add project", { adding = true }) }
    items(
      state.hosts.filter { it.error != null || it.notice != null || !it.machine.online },
      key = { "issue:" + it.machine.owner.env.value },
      contentType = { "issue" },
    ) {
      SectionCard { SectionRow(it.machine.label, subtitle = if (it.machine.online) it.error ?: it.notice else "Offline") }
    }
    if (state.failures.isNotEmpty()) item("retry", contentType = "retry") {
      SectionCard {
        for (failure in state.failures) {
          val label = state.hosts.find { it.machine.owner == failure.owner }?.machine?.label ?: continue
          val hint = if (failure.canRetry) "" else " · Open the project to confirm removal again."
          SectionRow(label, subtitle = failure.path.displayPath() + " · " + failure.reason + hint)
        }
        if (state.failures.any { it.canRetry }) {
          SectionDivider()
          SectionRow("Retry failed edits", onClick = store::retryFailed)
        }
      }
    }
    if (state.hosts.isNotEmpty() && state.groups.isEmpty()) item("none", contentType = "none") {
      if (state.hosts.any { it.busy }) Txt("Loading projects…", Fast.type.body, Fast.colors.foreground)
      else EmptyState("No projects", "Projects on your paired machines appear here.")
    }
    for (archived in listOf(false, true)) {
      val groups = state.groups.filter { it.hasNonArchived != archived }
      if (groups.isEmpty()) continue
      item("heading:$archived", contentType = "heading") {
        Txt(if (archived) "Archived projects" else "Active projects", Fast.type.headlineBold, Fast.colors.foreground)
      }
      items(groups, key = { "project:" + it.key }, contentType = { "project" }) { group ->
        SectionCard {
          SectionRow(
            group.title,
            leading = { Icon(when { archived -> Glyphs.Archive; group.pinned -> Glyphs.Pin; else -> Glyphs.Folder }, Fast.colors.primaryText, 21.dp) },
            value = if (group.pinned) "Pinned" else null,
            onClick = { selected = group.key; checkout = null },
          )
          group.members.forEach { ref ->
            val member = rows.getValue(ref)
            val machine = state.host(ref).machine
            SectionDivider(43.dp)
            val status = when {
              !machine.online -> " · Offline"
              member.archived && !archived -> " · Archived"
              else -> ""
            }
            SectionRow(machine.label + status, subtitle = member.workspacePath?.displayPath(),
              leading = { Icon(computerIcon(machine.label), Fast.colors.iconMuted, 18.dp) },
              onClick = { selected = group.key; checkout = ref })
          }
        }
      }
    }
  }
  if (adding) AddProjectSheet(store, state, { adding = false })
  val groupKey = selected ?: return
  val group = state.groups.find { it.key == groupKey }
  val ref = checkout
  if (group == null || ref != null && ref !in group.members) {
    SideEffect { selected = null }
    return
  }
  val targets = if (ref == null) group.members else setOf(ref)
  key(groupKey, ref) {
    ProjectSheet(group, ref?.let(rows::getValue), targets, state, store) { selected = null }
  }
}

private enum class Panel { Actions, Rename, Remove, Defaults }

@Composable
private fun ProjectSheet(
  group: LogicalProjectScope,
  single: ProjectCheckout?,
  targets: Set<ProjectRef>,
  state: ProjectAdminState,
  store: ProjectAdminStore,
  close: () -> Unit,
) {
  var panel by remember { mutableStateOf(Panel.Actions) }
  if (panel == Panel.Remove) {
    val checkouts = targets.associateWith { ref ->
      val host = state.host(ref)
      host.machine.owner to host.sequence
    }
    if (remember { checkouts } != checkouts) {
      SideEffect { panel = Panel.Actions }
      return
    }
  }
  val host = single?.let { state.host(it.ref) }
  val removable = targets.all { ref ->
    val target = state.host(ref)
    target.hasClassifiedSnapshot && target.machine.online && target.machine.operate
  }
  val title = single?.title ?: group.title
  val remove = if (single == null) "Remove project" else "Remove checkout"
  val available = !state.changing && targets.none { state.host(it).busy }
  val writable = available && targets.any { state.host(it).machine.operate && state.host(it).machine.online }
  fun apply(change: ProjectChange) {
    store.change(targets, change)
    close()
  }
  fun back() {
    if (panel == Panel.Actions) close() else panel = Panel.Actions
  }
  if (panel == Panel.Defaults && host != null) {
    WorkspaceDefaultsSheet(host, single.ref.projectId, ::back) { before, after ->
      store.save(host.machine.owner, single.ref.projectId, before, after)
      close()
    }
    return
  }
  ActionSheet(when (panel) {
    Panel.Remove -> "$remove?"
    Panel.Rename -> "Rename project"
    else -> title
  }, ::back) {
    val summary = if (single == null) targets.joinToString(" · ") { state.host(it).machine.label }
      else listOfNotNull(host?.machine?.label, single.workspacePath?.displayPath()).joinToString(" · ")
    Txt(summary, Fast.type.footnote, Fast.colors.foregroundMuted)
    when (panel) {
      Panel.Actions -> {
        val archived = single?.archived ?: !group.hasNonArchived
        val pinned = single?.pinned ?: group.pinned
        SectionCard {
          if (single == null && writable) {
            SectionRow("Rename", onClick = { panel = Panel.Rename })
            SectionDivider()
            SectionRow(if (pinned) "Unpin" else "Pin", onClick = { apply(ProjectChange.Pin(!pinned)) })
            SectionDivider()
          }
          if (host != null && host.editable && available) {
            SectionRow("Workspace defaults", subtitle = "For this checkout", onClick = { panel = Panel.Defaults })
          }
          if (writable) SectionRow(if (archived) "Unarchive" else "Archive", subtitle = "Keeps files and conversations",
            onClick = { apply(ProjectChange.Archive(!archived)) })
          else SectionRow(if (available) "Read only" else "Loading…")
        }
        if (available && removable) {
          SheetButton(remove, { panel = Panel.Remove }, ButtonTone.Danger)
        }
      }
      Panel.Rename -> {
        var name by remember { mutableStateOf(title) }
        TextEntry("Project name", name) { name = it }
        SheetButton("Save name", { apply(ProjectChange.Rename(name)) }, enabled = writable && name.isNotBlank())
      }
      Panel.Remove -> {
        Txt("This permanently deletes all conversations in the selected checkouts, including archived ones. Files stay on disk.",
          Fast.type.body, Fast.colors.foreground)
        targets.forEach { ref ->
          Txt(listOfNotNull(state.host(ref).machine.label, state.projects.first { it.ref == ref }.workspacePath?.displayPath()).joinToString(" · "),
            Fast.type.footnote, Fast.colors.foreground)
        }
        SheetButton("Delete conversations and remove", { apply(ProjectChange.Remove) }, ButtonTone.Danger, available && removable)
      }
      Panel.Defaults -> Unit
    }
  }
}
