package dev.deepu.fast.app.projects

import dev.deepu.fast.app.settings.displayPath
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Icon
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

private enum class Mode { Folder, New, Clone }

@Composable
fun AddProjectSheet(
  store: ProjectAdminStore,
  state: ProjectAdminState,
  close: () -> Unit,
  environment: EnvironmentId? = null,
  onAdded: (ProjectRef) -> Unit = {},
) {
  val hosts = state.hosts
  var chosen by remember(environment) { mutableStateOf(environment) }
  val host = hosts.find { it.machine.owner.env == chosen }
    ?: hosts.firstOrNull { it.machine.online && it.machine.operate } ?: hosts.firstOrNull()
  var source by remember(host?.machine?.owner) { mutableStateOf<ProjectSource?>(null) }
  fun back() {
    if (source != null) source = null else close()
  }
  Dialog(::back, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val option = source
    if (option == null || host == null) {
      ProjectSources(hosts.map { it.machine }, host?.machine, close, { chosen = it.owner.env }, { source = it })
    } else key(host.machine.owner, option) {
      FastSheetHost { AddProjectForm(store, host, option, state.changing, ::back, close, onAdded) }
    }
  }
}

@Composable
private fun AddProjectForm(
  store: ProjectAdminStore,
  host: AdminHost,
  source: ProjectSource,
  changing: Boolean,
  back: () -> Unit,
  close: () -> Unit,
  onAdded: (ProjectRef) -> Unit,
) {
  val machine = host.machine
  val mode = when (source) {
    ProjectSource.New -> Mode.New
    ProjectSource.Folder -> Mode.Folder
    else -> Mode.Clone
  }
  var folder by remember { mutableStateOf("") }
  var name by remember { mutableStateOf("") }
  var remote by remember { mutableStateOf("") }
  var browsing by remember { mutableStateOf(false) }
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
  val repository = remember(source, remote) { source.remote(remote) }
  val url = remember(repository) { normalizeCloneUrl(repository) }
  val destination = remember(folder, url) {
    if (url == null || folder.isBlank()) "" else cloneDestination(folder, url)
  }
  val input = when (mode) {
    Mode.Folder -> AddProject.Folder(folder)
    Mode.New -> AddProject.New(name)
    Mode.Clone -> AddProject.Clone(repository, destination)
  }
  val problem = remember(input, machine) { input.problem(machine) }
  val busy = host.busy || changing
  SettingsPage(source.label, back) {
    Column(Modifier.widthIn(max = Fast.size.readableMaxWidth).fillMaxWidth().imePadding().navigationBarsPadding()
      .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
      SectionCard {
        SectionRow(machine.label, leading = { Icon(computerIcon(machine.label), Fast.colors.iconMuted, 17.dp) })
      }
      if (submitted && busy) {
        Txt("Working…", Fast.type.body, Fast.colors.foreground, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        SheetButton("Cancel", ::dismiss, ButtonTone.Secondary)
        return@Column
      }
      if (mode == Mode.New) {
        TextEntry("Project name", name) { name = it; submitted = false }
        Txt("Creates a folder in this computer’s projects directory.", Fast.type.footnote, Fast.colors.foregroundMuted)
      } else {
        if (mode == Mode.Clone) TextEntry(when {
          source == ProjectSource.Azure -> "Organization/project/repo or URL"
          source.domain != null -> "Owner/repo or URL"
          else -> "Git repository URL"
        }, remote) { remote = it; submitted = false }
        TextEntry(if (mode == Mode.Clone) "Parent folder" else "Folder path", folder) { folder = it; submitted = false }
        if (machine.filesRead && machine.online && (if (mode == Mode.Clone) machine.sourceWrite else machine.operate)) {
          SheetButton("Browse folders", { browsing = true; submitted = false }, ButtonTone.Secondary)
        }
        val hint = if (mode == Mode.Folder) "Missing folders will be created on this computer."
          else destination.takeIf { it.isNotBlank() }?.let { "Clone into ${it.displayPath()}" }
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
  androidx.activity.compose.BackHandler(onBack = close)
  SettingsPage("Choose a folder", close) {
    Column(Modifier.fillMaxSize().imePadding().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt(machine.label, Fast.type.titleBold, Fast.colors.foreground)
      val result = listing
      if (result == null) {
        Txt(if (failed) "Couldn’t open this folder. Check the path and access." else "Loading folders…",
          Fast.type.body, Fast.colors.foreground)
      } else {
        Txt(result.path.displayPath(), Fast.type.footnoteMono, Fast.colors.foregroundMuted)
        val current = result.path.trimEnd('/', '\\')
        val split = current.lastIndexOfAny(charArrayOf('/', '\\'))
        SectionCard(Modifier.weight(1f, fill = false)) {
          LazyColumn {
            if (split >= 0) item("up", contentType = "up") { SectionRow("Up one level", onClick = { enter(current.take(split + 1)) }) }
            items(result.folders, key = { it.path }, contentType = { "folder" }) { folder ->
              SectionDivider()
              SectionRow(folder.name, onClick = { enter(folder.path) })
            }
          }
        }
        SheetButton("Use this folder", { choose(result.path) })
      }
    }
  }
}
