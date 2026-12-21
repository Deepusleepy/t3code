package dev.deepu.fast.app.newthread

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.app.images.rememberImagePicker
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectChoice
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.WorkspaceMode
import dev.deepu.fast.core.newthread.holdsDraft
import dev.deepu.fast.core.newthread.joinWritten
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.first

/**
 * The new-thread draft and its field. When the screen leaves, the field's last text goes to the
 * draft before the handle closes, unless the draft was just launched and is a fresh one or is being cleared.
 */
class OpenNewThread(val handle: NewThreadHandle, val field: TextFieldState) : RememberObserver {
  var launched = false
  var clearing = false

  override fun onRemembered() = Unit

  override fun onForgotten() {
    if (!launched && !clearing && !handle.model.value.locked) handle.edit(field.text.toString())
    handle.close()
  }

  override fun onAbandoned() = handle.close()
}

@Composable
fun NewThreadScreen(core: T3Core, warm: WarmHandles, route: Route.NewThread, shares: SharedText, onBack: () -> Unit, onStarted: (ThreadRef) -> Unit) {
  val open = remember(route.id) { core.newThread().let { OpenNewThread(it, TextFieldState(it.model.value.text)) } }
  val handle = open.handle
  val field = open.field
  val model by handle.model.collectAsStateWithLifecycle()
  val currentStarted by rememberUpdatedState(onStarted)
  LaunchedEffect(handle) { snapshotFlow { field.text.toString() }.collect(handle::edit) }
  LaunchedEffect(handle) {
    var busy = handle.model.value.busy
    handle.model.collect { now ->
      if ((busy || open.clearing) && !now.busy && now.phase !is LaunchPhase.Started) {
        field.setTextAndPlaceCursorAtEnd(now.text)
        open.clearing = false
      }
      busy = now.busy
    }
  }
  LaunchedEffect(handle) {
    shares.take().collect { shared ->
      val now = handle.model.value
      if (now.busy) handle.receive(shared) else field.setTextAndPlaceCursorAtEnd(joinWritten(field.text.toString(), shared))
    }
  }
  LaunchedEffect(handle) {
    val done = handle.model.first { it.phase is LaunchPhase.Started }
    val started = done.phase as LaunchPhase.Started
    open.launched = true
    field.setTextAndPlaceCursorAtEnd(done.text)
    warm.press(started.ref)
    currentStarted(started.ref)
  }
  NewThreadContent(model, field, handle, onBack, onClear = {
    open.clearing = true
    handle.discard()
  })
}

@Composable
private fun NewThreadContent(model: NewThreadModel, field: TextFieldState, handle: NewThreadHandle, onBack: () -> Unit, onClear: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val host = model.hosts.firstOrNull { it.id == model.host }
  val enabled = !model.busy
  val images = model.images
  val note = noteOf(model)
  val pictures = LocalPictures.current
  val room = if (enabled && model.takesImages) (ImageRules.MAX_PER_MESSAGE - images.size - model.preparing).coerceAtLeast(0) else 0
  val pick = rememberImagePicker(room) { uris -> pictures?.take(uris, handle::attach) }
  Column(Modifier.fillMaxSize().background(colors.header)) {
    AppBar(title = "New thread", subtitle = host?.label, onBack = onBack)
    Box(
      Modifier.weight(1f).fillMaxWidth().background(colors.screen).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth()) {
        NewThreadPickers(
          hosts = model.hosts,
          host = model.host,
          projects = model.projects,
          project = model.project,
          providers = model.providers,
          selectedModel = model.model,
          runtimes = model.runtimes,
          runtime = model.runtime,
          canPlan = model.canPlan,
          plan = model.plan,
          workspaces = model.workspaces,
          workspace = model.workspace,
          settledWorkspace = model.settledWorkspace,
          enabled = enabled,
          note = note,
          handle = handle,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Column(Modifier.fillMaxWidth().background(colors.composerPanel).padding(theme.space.gutter), verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
          val shape = theme.radius.fieldShape
          if (model.imagesUnread && !model.locked) UnreadImages(handle::retryImages)
          ImageTray(images, if (model.locked) 0 else model.preparing, onRemove = { id -> if (enabled) handle.detach(id) })
          if (model.locked) {
            Txt(model.text, theme.composerTextStyle, colors.foregroundMuted, Modifier.fillMaxWidth().background(colors.card, shape).padding(theme.space.cardPad), maxLines = 6)
            keptNote(model)?.let { Txt(it, type.footnote, colors.foregroundMuted, maxLines = 2) }
          } else {
            BasicTextField(
              state = field,
              enabled = model.phase != LaunchPhase.Starting,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = theme.size.composerRow)
                  .background(colors.composerSurface, shape)
                  .border(theme.size.hairline, colors.composerBorder, shape)
                  .padding(theme.space.cardPad),
              textStyle = theme.composerTextStyle,
              cursorBrush = theme.cursorBrush,
              lineLimits = TextFieldLineLimits.MultiLine(2, theme.size.composerMaxLines),
              keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
              decorator = { inner ->
                Box {
                  if (field.text.isEmpty()) Txt("What should the agent do?", type.body, colors.placeholder, maxLines = 1)
                  inner()
                }
              },
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
            if (model.locked && !model.phase.holdsDraft) {
              FastButton("Edit", ButtonTone.Secondary, onClick = handle::editAgain)
            } else if (!model.locked && (field.text.isNotEmpty() || images.isNotEmpty()) && model.phase != LaunchPhase.Starting) {
              FastButton("Clear", ButtonTone.Secondary, enabled = enabled, onClick = onClear)
            }
            pick?.let { FastButton("Image", ButtonTone.Secondary, onClick = it) }
            val startable = model.blockers.all { it == StartBlocker.EmptyMessage || it == StartBlocker.ImagesLoading } && !model.phase.holdsDraft && (model.locked || field.text.isNotBlank() || images.isNotEmpty())
            FastButton(
              when {
                model.phase == LaunchPhase.Starting || model.phase is LaunchPhase.Started -> "Starting…"
                model.locked -> "Try again"
                else -> "Start"
              },
              ButtonTone.Primary,
              enabled = startable,
              modifier = Modifier.weight(1f),
              onClick = { handle.start(model, field.text.toString()) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun NewThreadPickers(
  hosts: List<dev.deepu.fast.core.runtime.EnvironmentModel>,
  host: dev.deepu.fast.core.EnvironmentId?,
  projects: List<ProjectChoice>,
  project: dev.deepu.fast.core.newthread.ProjectPick?,
  providers: List<dev.deepu.fast.core.facts.ProviderFacts>,
  selectedModel: ModelPick?,
  runtimes: List<RuntimeMode>,
  runtime: RuntimeMode,
  canPlan: Boolean,
  plan: Boolean,
  workspaces: List<WorkspaceMode>,
  workspace: WorkspaceMode,
  settledWorkspace: WorkspaceMode?,
  enabled: Boolean,
  note: Note?,
  handle: NewThreadHandle,
  modifier: Modifier,
) {
  val theme = Fast.theme
  val colors = theme.colors
  Column(
    modifier.verticalScroll(rememberScrollState()).padding(theme.space.gutter),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap * 1.5f),
  ) {
    if (hosts.size > 1 || (host == null && hosts.isNotEmpty())) {
      Section("Host") { for (each in hosts) Choice(each.label, each.id == host, enabled) { handle.pickHost(each.id) } }
    }
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
      Txt("Project", theme.type.labelMedium, colors.foregroundMuted, maxLines = 1)
      for (each in projects) ProjectRow(each, each.pick == project, enabled) { handle.pickProject(each.pick) }
    }
    for (provider in providers) {
      Section(provider.label + if (provider.usable) "" else " · " + (provider.unavailableReason ?: "unavailable")) {
        val selected = selectedModel?.takeIf { it.instanceId == provider.instanceId }?.let { provider.modelFor(it.model) }
        for (each in provider.models) {
          Choice(each.shortLabel ?: each.label, each === selected, enabled && provider.usable) {
            handle.pickModel(if (each === selected && selectedModel != null) selectedModel else ModelPick(provider.instanceId, each.slug))
          }
        }
      }
    }
    Section("Access") {
      if (runtime !in runtimes) Choice(Words.access(runtime), selected = true, enabled = false) {}
      for (mode in runtimes) Choice(Words.access(mode), mode == runtime, enabled) { handle.pickRuntime(mode) }
    }
    if (canPlan || plan) Section("Plan first") {
      Choice("Off", !plan, enabled) { handle.pickPlan(false) }
      Choice("On", plan, enabled && canPlan) { handle.pickPlan(true) }
    }
    if (workspaces.size > 1 || workspace !in workspaces) {
      Section("Workspace") {
        for (mode in WorkspaceMode.entries) {
          if (mode in workspaces || mode == workspace) Choice(if (mode == WorkspaceMode.Local) "Project folder" else "New worktree", mode == settledWorkspace, enabled && mode in workspaces) { handle.pickWorkspace(mode) }
        }
      }
    }
    if (note != null) Txt(note.text, theme.type.footnote, if (note.failed) colors.dangerForeground else colors.foregroundMuted)
  }
}

@Composable
private fun Section(title: String, choices: @Composable () -> Unit) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
    Txt(title, theme.type.labelMedium, theme.colors.foregroundMuted, maxLines = 1)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) { choices() }
  }
}

@Composable
private fun ProjectRow(choice: ProjectChoice, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.buttonShape
  PressFade(
    onClick = onClick,
    enabled = enabled,
    label = listOfNotNull(choice.title, choice.path).joinToString(", "),
    modifier =
      Modifier.semantics { this.selected = selected }
        .fillMaxWidth()
        .heightIn(min = theme.size.buttonMinHeight)
        .background(if (selected) colors.primary else colors.card, shape)
        .border(theme.size.hairline, if (selected) colors.primary else colors.border, shape)
        .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 1.5f),
  ) {
    Column(Modifier.fillMaxWidth()) {
      Txt(choice.title, theme.type.footnoteMedium, if (selected) colors.primaryForeground else if (enabled) colors.foreground else colors.foregroundTertiary, maxLines = 1)
      choice.path?.let { Txt(it, theme.type.label, if (selected) colors.primaryForeground else colors.foregroundTertiary, maxLines = 2) }
    }
  }
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.buttonShape
  PressFade(
    onClick = onClick,
    enabled = enabled,
    label = label,
    modifier =
      Modifier.semantics { this.selected = selected }
        .heightIn(min = theme.size.buttonMinHeight)
        .background(if (selected) colors.primary else colors.card, shape)
        .border(theme.size.hairline, if (selected) colors.primary else colors.border, shape)
        .padding(horizontal = theme.space.cardPad),
  ) {
    Txt(label, theme.type.footnoteMedium, if (selected) colors.primaryForeground else if (enabled) colors.foreground else colors.foregroundTertiary, maxLines = 1)
  }
}

internal data class Note(val text: String, val failed: Boolean)

internal fun noteOf(model: NewThreadModel): Note? {
  val failure =
    when (val phase = model.phase) {
      is LaunchPhase.Failed -> phase
      LaunchPhase.Starting, is LaunchPhase.Started -> return null
      LaunchPhase.Editing, LaunchPhase.Clearing -> null
    }
  val blocker = blockerText(model)
  return when {
    failure != null && (model.locked || blocker == null) -> Note(failureText(failure), failed = true)
    blocker != null -> Note(blocker, failed = false)
    !model.factsLive && model.providers.isNotEmpty() -> Note("Models as the host last listed them.", failed = false)
    else -> null
  }
}

private fun failureText(failure: LaunchPhase.Failed): String =
  when (failure.reason) {
    LaunchFailure.Offline -> "The host could not be reached. Nothing was sent."
    LaunchFailure.Changed -> "Your choices changed just before Start. Nothing was sent. Check them and tap Start again."
    LaunchFailure.NotSaved -> "This phone could not save the draft, so nothing was sent. Your text is kept. Tap Start to try again."
    LaunchFailure.NotCleared -> "This phone could not clear the draft, so nothing was removed. Tap Clear to try again."
    LaunchFailure.ImagesFound -> "This draft has images you had not seen yet, so nothing was sent. Check them and tap Start again."
    LaunchFailure.ImagesUnread -> "This draft's images could not be read, so nothing was sent. Tap Start again to send only your text."
    LaunchFailure.NotPermitted -> "This device may not start threads on this host. Pair it again."
    LaunchFailure.Refused -> (failure.message ?: "The host refused to start the thread.") + " Try again sends the same request."
    LaunchFailure.Unconfirmed -> "No answer came. The thread may already exist. Try again sends the same request, so it is never made twice."
    LaunchFailure.Unreadable -> "The host answered in a way this app cannot read. The thread may already exist."
    LaunchFailure.ImageRefused -> "The host did not take an image (${failure.message ?: "refused"}). Nothing was sent. Remove it or tap Start to try again."
    LaunchFailure.ImagesNotUploaded -> "The images could not be uploaded yet. Nothing was sent. Tap Start to try again."
  }

private fun blockerText(model: NewThreadModel): String? {
  val blocker = StartBlocker.entries.firstOrNull { it != StartBlocker.EmptyMessage && it != StartBlocker.ImagesLoading && it in model.blockers } ?: return null
  return when (blocker) {
    StartBlocker.NoHost -> if (model.hosts.isEmpty()) "Pair a host to start threads." else "Pick a host for this thread."
    StartBlocker.HostOffline -> "The host is offline. Your draft is kept."
    StartBlocker.NeedsPairing -> "This host needs pairing again. Your draft is kept."
    StartBlocker.NoProject -> if (model.projects.isEmpty()) "This host has no projects yet." else "That project is gone. Pick a project."
    StartBlocker.NoModel -> if (model.providers.none { it.usable }) "No usable model on this host yet." else "The model you picked can't be used now. Pick a model."
    StartBlocker.RuntimeUnsupported -> "This model no longer offers the access you picked. Pick the access to start with."
    StartBlocker.PlanUnsupported -> "This model no longer offers Plan first. Turn it off to start."
    StartBlocker.WorkspaceUnsupported -> "New worktree isn't available for this project now. Pick a workspace to start."
    StartBlocker.WorkspaceDefaultReading -> "Checking where this project starts threads. Pick a workspace to start now."
    StartBlocker.WorkspaceDefaultUnreadable -> "Couldn't read this project's t3.json to learn where threads start. Pick a workspace to start, or tap the project to read it again."
    StartBlocker.ImagesUnsupported -> "This host does not take images. Remove them or pick another host."
    StartBlocker.ImagesPreparing -> if (model.preparing == 1) "Preparing an image…" else "Preparing ${model.preparing} images…"
    StartBlocker.ImagesTooLarge -> "These images are over 80 MB together. Remove some to start."
    StartBlocker.TooManyImages -> "A message holds 10 images. Remove some to start."
    StartBlocker.ImagesLoading, StartBlocker.EmptyMessage -> null
  }
}

private fun keptNote(model: NewThreadModel): String? {
  val text = model.kept.isNotBlank()
  val images = model.keptImages
  return when {
    text && images > 0 -> "Shared text and ${imagesWord(images)} are kept for your next thread. Edit adds them to this one."
    text -> "Shared text is kept for your next thread. Edit adds it to this one."
    images > 0 -> "${imagesWord(images).replaceFirstChar(Char::uppercase)} ${if (images == 1) "is" else "are"} kept for your next thread. Edit adds ${if (images == 1) "it" else "them"} to this one."
    else -> null
  }
}

private fun imagesWord(count: Int): String = if (count == 1) "a shared image" else "$count shared images"

/** Text another app shared, waiting for the open new-thread screen. Each piece is handed out once. */
class SharedText {
  private val pending = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)

  fun offer(text: String) {
    pending.trySend(text)
  }

  fun take(): kotlinx.coroutines.flow.Flow<String> = kotlinx.coroutines.flow.flow { for (text in pending) emit(text) }
}

private val NewThreadModel.busy: Boolean
  get() = locked || phase.holdsDraft
