package dev.deepu.fast.app.newthread

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.files.*
import dev.deepu.fast.app.details.workspaceLabel
import dev.deepu.fast.app.home.checkouts
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.ProjectChip
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.files.*
import dev.deepu.fast.core.newthread.*
import dev.deepu.fast.core.projects.projectAdmin
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun DraftPicker(
  panel: DraftPanel, core: T3Core, model: NewThreadModel, hiddenHosts: Boolean, handle: NewThreadHandle,
  pickHost: (EnvironmentId) -> Unit, pickProject: (ProjectPick) -> Unit,
  show: (DraftPanel?) -> Unit,
) {
  val destination = model.projects.firstOrNull { it.pick == model.project }
  fun close() = show(null)
  fun select(host: EnvironmentId, project: ProjectPick) {
    pickHost(host)
    if (handle.model.value.host == host) pickProject(project)
    close()
  }
  if (panel == DraftPanel.Add) {
    val scope = rememberCoroutineScope()
    val store = remember(core) { core.projectAdmin(scope) }
    val state = store.visit(dev.deepu.fast.core.projects.AdminPage.Projects)
    AddProjectSheet(store, state.copy(hosts = state.hosts.filter { host -> model.hosts.any { it.id == host.machine.owner.env } }),
      ::close, model.host) { select(it.environmentId, ProjectPick.Existing(it.projectId)) }
    return
  }
  FastSheet(true, ::close) {
    val title = when (panel) {
      DraftPanel.Computer -> "Computer"
      DraftPanel.Project -> "Choose project"
      DraftPanel.Branch -> if (model.workspace == WorkspaceMode.NewWorktree) "Base branch" else "Branch"
      DraftPanel.Git -> "Git controls"
      DraftPanel.Checkout -> "Checkout"
      DraftPanel.Files -> "Files"
      else -> return@FastSheet
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt(title, Fast.type.headlineBold, Fast.colors.foreground, Modifier.semantics { heading() })
      if (hiddenHosts && (panel == DraftPanel.Project || panel == DraftPanel.Computer)) {
        Txt(HIDDEN_COMPUTERS, Fast.type.body, Fast.colors.foregroundMuted)
      } else when (panel) {
        DraftPanel.Project -> ProjectPicker(core, model, ::select) { show(DraftPanel.Add) }
        DraftPanel.Computer -> LazyColumn {
          items(model.hosts, key = { it.id.value }, contentType = { "computer" }) { host ->
            PickRow(host.label, null, host.id == model.host,
              { Icon(computerIcon(host.label), Fast.colors.iconMuted, 19.dp) }) {
              pickHost(host.id)
              close()
            }
          }
        }
        DraftPanel.Branch -> BranchPicker(model, handle, ::close)
        DraftPanel.Files -> {
          val host = model.host
          val path = destination?.path
          if (host != null && path != null) DraftFiles(core, Workspace(host, ThreadId(handle.draft), path))
        }
        DraftPanel.Git, DraftPanel.Checkout -> Column(Modifier.verticalScroll(rememberScrollState())) {
          for (mode in model.workspaces) {
            val current = mode == WorkspaceMode.Local
            PickRow(if (current) "Current checkout" else "New worktree", if (current) destination?.path else "Start on a separate branch",
              mode == model.settledWorkspace) {
              handle.pickWorkspace(mode)
              show(if (current) null else DraftPanel.Branch)
            }
          }
          if (panel == DraftPanel.Git) {
            SectionRow("Branch", value = model.branchLabel, onClick = { show(DraftPanel.Branch) })
          }
          if (model.canPlan || model.plan) PickRow("Plan first", null, model.plan) {
            handle.pickPlan(!model.plan)
            close()
          }
        }
        else -> Unit
      }
    }
  }
}

internal val NewThreadModel.branchLabel: String
  get() = if (workspace == WorkspaceMode.NewWorktree) base?.let { "From $it" } ?: "Base branch"
    else branches.firstOrNull { it.isCurrent }?.name ?: "Current branch"

@Composable
@NonRestartableComposable
private fun PickRow(
  label: String, detail: String?, active: Boolean, leading: (@Composable () -> Unit)? = null, click: () -> Unit,
) {
  SectionRow(label, Modifier.clip(RoundedCornerShape(18.dp)).semantics {
    contentDescription = listOfNotNull(label, detail).joinToString(", ")
    selected = active
  }, subtitle = detail, leading = leading, trailing = {
    if (active) Icon(Glyphs.Check, Fast.colors.foreground, 19.dp)
  }, onClick = click)
}

@Composable
private fun ColumnScope.ProjectPicker(
  core: T3Core, model: NewThreadModel, select: (EnvironmentId, ProjectPick) -> Unit, add: () -> Unit,
) {
  val query = rememberTextFieldState()
  LineField(query, "Search projects", glyph = Glyphs.Search)
  val term = query.text.toString().trim()
  val facts by core.facts.collectAsState()
  val groups = model.hosts.map { host ->
    key(host.id) {
      val projects = if (host.id == model.host) model.projects else {
        val shell = core.shell(host.id)?.collectAsState()?.value?.state
        val scratch = facts[host.id]?.scratchRoot
        remember(shell?.projects, scratch) {
          shell?.checkouts(host.id, scratch).orEmpty().filterNot { it.archived }.map {
            ProjectChoice(ProjectPick.Existing(it.ref.projectId), it.title, it.workspacePath, it.isScratch)
          }
        }
      }
      host to remember(projects, host.label, term) {
        val names = projects.groupingBy { it.title.lowercase() }.eachCount()
        projects.filter { host.label.contains(term, true) || it.title.contains(term, true) || it.path?.contains(term, true) == true }
          .map { project ->
            val duplicate = names.getValue(project.title.lowercase()) > 1
            project.copy(path = if (duplicate) project.path?.let(::workspaceLabel) else null)
          }
      }
    }
  }
  LazyColumn(Modifier.weight(1f, fill = false)) {
    for ((host, projects) in groups) {
      if (projects.isEmpty()) continue
      item("host:${host.id.value}", "host") { Txt(host.label, Fast.type.footnoteMedium, Fast.colors.foregroundMuted, Modifier.padding(12.dp)) }
      items(projects, key = { "project:${host.id.value}:${(it.pick as? ProjectPick.Existing)?.id?.value ?: "scratch"}" }, contentType = { "project" }) { project ->
        PickRow(project.title, project.path, model.host == host.id && project.pick == model.project,
          { ProjectChip(project.title) }) { select(host.id, project.pick) }
      }
    }
    if (groups.all { it.second.isEmpty() }) item("empty", "empty") { SectionRow("No matching projects") }
  }
  SectionRow("Add project", leading = { Icon(Glyphs.Plus, Fast.colors.foreground, 20.dp) }, onClick = add)
}

@Composable
private fun BranchPicker(model: NewThreadModel, handle: NewThreadHandle, close: () -> Unit) {
  val query = rememberTextFieldState()
  var found by remember { mutableStateOf<List<Branch>?>(null) }
  var failed by remember { mutableStateOf(false) }
  LaunchedEffect(handle, model.host, model.project) {
    snapshotFlow { query.text.trim().toString() }.collectLatest { term ->
      found = null
      failed = false
      if (term.isEmpty()) return@collectLatest
      delay(200)
      val search = handle.findBranches(term)
      try {
        found = search.await()
        failed = found == null
      } finally {
        search.cancel()
      }
    }
  }
  val local = model.workspace == WorkspaceMode.Local
  val worktree = WorkspaceMode.NewWorktree in model.workspaces
  val needle = query.text.toString().trim()
  val shown = remember(found, model.branches, needle) {
    found ?: model.branches.filter { it.name.contains(needle, true) }
  }
  if (local && worktree) Txt("Choosing another branch starts a new worktree.", Fast.type.footnote, Fast.colors.foregroundMuted)
  if (model.baseFromRemote) Txt("Starts from the remote’s newest commits.", Fast.type.footnote, Fast.colors.foregroundMuted)
  if (model.hasMoreBranches || model.branches.size > 8) LineField(query, "Search branches", glyph = Glyphs.Search)
  if (failed || shown.isEmpty()) Txt(when {
    failed -> "The host could not search its branches."
    model.branches.isEmpty() -> "No branches available."
    else -> "No matching branches."
  }, Fast.type.footnote, Fast.colors.foregroundMuted)
  LazyColumn {
    items(shown, key = { it.name }, contentType = { "branch" }) { branch ->
      val label = branch.name + when {
        branch.isCurrent -> " · current"
        branch.isDefault -> " · default"
        else -> ""
      }
      if (!worktree && !branch.isCurrent) SectionRow(label)
      else PickRow(label, null, if (local) branch.isCurrent else branch.name == model.base) {
        if (worktree && !(local && branch.isCurrent)) handle.pickBase(branch.name)
        close()
      }
    }
  }
}

@Composable
private fun DraftFiles(core: T3Core, workspace: Workspace) {
  val files = rememberFiles(core, workspace)
  var path by remember(workspace) { mutableStateOf("") }
  val folders by files.folders.collectAsState()
  val folder = folders[path]
  LaunchedEffect(files, path) { files.read(path) }
  if (path.isNotEmpty()) SectionRow("Up one level", value = path, onClick = { path = path.substringBeforeLast('/', "") })
  if (folder?.problem != null) SectionRow(folder.problem!!.words(true), value = "Retry", onClick = { files.read(path) })
  if (folder?.reading == true) Txt("Loading files…", Fast.type.footnote, Fast.colors.foregroundMuted)
  if (folder?.entries?.isEmpty() == true) SectionRow("Empty folder")
  val context = androidx.compose.ui.platform.LocalContext.current
  LazyColumn {
    items(folder?.entries.orEmpty(), key = { it.path }, contentType = { "file" }) { entry ->
      SectionRow(entry.name, leading = {
        Icon(if (entry.isFolder) FolderIcon else FileGlyphs.File, Fast.colors.foregroundMuted, 18.dp)
      }, trailing = {
        Icon(if (entry.isFolder) Glyphs.ChevronRight else Glyphs.Copy, Fast.colors.iconMuted, 17.dp)
      }, onClick = {
        if (entry.isFolder) path = entry.path else dev.deepu.fast.app.ui.copyToClipboard(context, entry.path)
      })
    }
  }
}
