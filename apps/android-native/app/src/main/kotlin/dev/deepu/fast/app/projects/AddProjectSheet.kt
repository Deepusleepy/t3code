package dev.deepu.fast.app.projects

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.ProjectRef
import dev.deepu.fast.core.projects.*
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

@Composable
fun AddProjectEntry(core: T3Core, environment: EnvironmentId, enabled: Boolean = true, onAdded: (ProjectRef) -> Unit = {}) {
  var visible by remember(core, environment) { mutableStateOf(false) }
  SheetButton("Add project", { visible = true }, enabled = enabled)
  if (visible) {
    val scope = rememberCoroutineScope()
    val store = remember(core) { core.projectAdmin(scope) }
    val state = store.visit(AdminPage.Projects)
    AddProjectSheet(store, state, { visible = false }, environment, onAdded)
  }
}

private enum class Mode(val label: String) { Folder("Folder"), New("New"), Clone("Clone") }

@Composable
fun AddProjectSheet(
  store: ProjectAdminStore,
  state: ProjectAdminState,
  close: () -> Unit,
  environment: EnvironmentId? = null,
  onAdded: (ProjectRef) -> Unit = {},
) {
  val hosts = state.hosts.filter { environment == null || it.machine.owner.env == environment }
  var chosen by remember(environment) { mutableStateOf(hosts.firstOrNull { it.machine.online && it.machine.operate }?.machine?.owner) }
  val host = hosts.find { it.machine.owner == chosen } ?: hosts.firstOrNull()
  if (host == null) {
    ActionSheet("Add project", close) { Txt("Waiting for computer…", Fast.type.body, Fast.colors.foreground) }
    return
  }
  key(host.machine.owner) {
    AddProjectForm(store, host, hosts, state.changing, { chosen = it.machine.owner }, close, onAdded)
  }
}

@Composable
private fun AddProjectForm(
  store: ProjectAdminStore,
  host: AdminHost,
  hosts: List<AdminHost>,
  changing: Boolean,
  select: (AdminHost) -> Unit,
  close: () -> Unit,
  onAdded: (ProjectRef) -> Unit,
) {
  val machine = host.machine
  var mode by remember { mutableStateOf(Mode.Folder) }
  var folder by remember { mutableStateOf("") }
  var name by remember { mutableStateOf("") }
  var remote by remember { mutableStateOf("") }
  var browsing by remember { mutableStateOf(false) }
  var choosing by remember { mutableStateOf(false) }
  var submitted by remember { mutableStateOf(false) }
  var request by remember(store) { mutableStateOf<Job?>(null) }
  DisposableEffect(store) { onDispose { request?.cancel() } }
  fun dismiss() {
    request?.cancel()
    close()
  }
  if (browsing && machine.online && machine.filesRead) {
    FolderBrowser(store, machine, folder, { browsing = false }) {
      folder = it
      browsing = false
    }
    return
  }
  if (choosing) {
    ActionSheet("Choose computer", { choosing = false }) {
      GroupedCard {
        hosts.forEach {
          GroupedRow(it.machine.label, subtitle = if (it.machine.online) null else "Offline",
            onClick = { select(it); choosing = false })
        }
      }
    }
    return
  }
  val url = remember(remote) { normalizeCloneUrl(remote) }
  val destination = remember(folder, url) {
    if (url == null || folder.isBlank()) "" else cloneDestination(folder, url)
  }
  val input = when (mode) {
    Mode.Folder -> AddProject.Folder(folder)
    Mode.New -> AddProject.New(name)
    Mode.Clone -> AddProject.Clone(remote, destination)
  }
  val problem = remember(input, machine) { input.problem(machine) }
  val busy = host.busy || changing
  ActionSheet("Add project", ::dismiss) {
    if (submitted && busy) {
      Txt("Working…", Fast.type.body, Fast.colors.foreground, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
      return@ActionSheet
    }
    GroupedCard {
      GroupedRow("Computer", value = machine.label, onClick = if (hosts.size > 1) ({ choosing = true }) else null)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Mode.entries.forEach { option ->
        FastButton(option.label, if (mode == option) ButtonTone.Primary else ButtonTone.Secondary,
          { mode = option; submitted = false }, Modifier.weight(1f).heightIn(min = 48.dp).semantics { selected = mode == option })
      }
    }
    if (mode == Mode.New) {
      TextEntry("Project name", name) { name = it; submitted = false }
      Txt("Creates a folder in this computer’s projects directory.", Fast.type.footnote, Fast.colors.foregroundMuted)
    } else {
      if (mode == Mode.Clone) TextEntry("Git repository URL", remote) { remote = it; submitted = false }
      TextEntry(if (mode == Mode.Clone) "Parent folder" else "Folder path", folder) { folder = it; submitted = false }
      if (machine.filesRead && machine.online) {
        SheetButton("Browse folders", { browsing = true; submitted = false }, ButtonTone.Secondary)
      }
      val hint = if (mode == Mode.Folder) "Missing folders will be created on this computer."
        else destination.takeIf { it.isNotBlank() }?.let { "Clone into $it" }
      if (hint != null) Txt(hint, Fast.type.footnote, Fast.colors.foregroundMuted)
    }
    val editing = when (mode) {
      Mode.New -> name.isNotEmpty()
      Mode.Folder -> folder.isNotEmpty()
      Mode.Clone -> remote.isNotEmpty() && (url == null || folder.isNotEmpty())
    }
    val message = if (submitted) host.error else problem?.takeIf { editing || !machine.online ||
      (if (mode == Mode.Clone) !machine.sourceWrite else !machine.operate) }
    if (message != null) Txt(message, Fast.type.footnote, Fast.colors.foreground,
      Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val action = when (mode) {
      Mode.New -> "Create project"
      Mode.Clone -> "Clone repository"
      Mode.Folder -> "Add folder"
    }
    SheetButton(action, {
      submitted = true
      store.add(machine.owner, input) { close(); onAdded(it) }?.let { request = it }
    }, enabled = !busy && problem == null)
  }
}

@Composable
private fun FolderBrowser(
  store: ProjectAdminStore, machine: AdminMachine, initial: String, close: () -> Unit, choose: (String) -> Unit,
) {
  var path by remember { mutableStateOf(initial.trim().takeIf { validHostPath(it, machine) } ?: "~/") }
  var listing by remember(path) { mutableStateOf<FolderListing?>(null) }
  var failed by remember(path) { mutableStateOf(false) }
  LaunchedEffect(path) {
    try {
      listing = store.browse(machine.owner, path)
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      failed = true
    }
  }
  fun enter(folder: String) {
    path = folder.trimEnd('/', '\\') + if ('\\' in folder) "\\" else "/"
  }
  FastSheet(true, close) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt(machine.label, Fast.type.titleBold, Fast.colors.foreground)
      val result = listing
      if (result == null) {
        Txt(if (failed) "Couldn’t open this folder. Check the path and access." else "Loading folders…",
          Fast.type.body, Fast.colors.foreground)
      } else {
        Txt(result.path, Fast.type.footnoteMono, Fast.colors.foregroundMuted)
        val current = result.path.trimEnd('/', '\\')
        val split = current.lastIndexOfAny(charArrayOf('/', '\\'))
        LazyColumn(Modifier.weight(1f, fill = false)) {
          if (split >= 0) item("up", contentType = "up") { GroupedRow("Up one level", onClick = { enter(current.take(split + 1)) }) }
          items(result.folders, key = { it.path }, contentType = { "folder" }) { folder ->
            GroupedRow(folder.name, onClick = { enter(folder.path) })
          }
        }
        SheetButton("Use this folder", { choose(result.path) })
      }
      SheetButton("Cancel", close, ButtonTone.Secondary)
    }
  }
}
