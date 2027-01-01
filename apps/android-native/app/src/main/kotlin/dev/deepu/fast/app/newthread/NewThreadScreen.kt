package dev.deepu.fast.app.newthread

import dev.deepu.fast.app.picker.DraftPickerHost
import dev.deepu.fast.app.picker.composerAnchor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.derivedStateOf
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.commands.Suggestions
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.files.byteWords
import dev.deepu.fast.app.home.checkouts
import dev.deepu.fast.app.home.launchSignature
import dev.deepu.fast.app.home.queueEligible
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.home.rememberLaunchQueue
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.app.images.rememberAttachmentPicker
import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.picker.ModelPicker
import dev.deepu.fast.app.picker.PickerWords
import dev.deepu.fast.app.picker.usageModes
import dev.deepu.fast.app.projects.PillButton
import dev.deepu.fast.app.projects.SectionRow
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.attachmentLimits
import dev.deepu.fast.core.attach.isDocument
import dev.deepu.fast.core.commands.draftCommands
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.WorkspaceMode
import dev.deepu.fast.core.newthread.applySelection
import dev.deepu.fast.core.newthread.holdsDraft
import dev.deepu.fast.core.newthread.joinWritten
import dev.deepu.fast.core.newthread.matchDraftProject
import dev.deepu.fast.core.picker.*
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** An open new-thread draft and its field, whose last text goes to the draft before the handle closes. */
class OpenNewThread(val handle: NewThreadHandle, val field: TextFieldState, private val isLeft: () -> Boolean) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() {
    handle.edit(field.text.toString())
    if (isLeft()) handle.leave() else handle.close()
  }

  override fun onAbandoned() = handle.close()
}

/**
 * Writes one new thread: a sheet over the screen below, or the whole screen once [Route.NewThread.full]. The sheet grows into the
 * page around the same field, so the text, the caret and the keyboard stay. [onCovered] says the page hides everything below it.
 * Start hands the draft to its row and leaves, and so does opening the draft in another window. [isLeft] tells the user leaving
 * from the system rebuilding the screen. [onTryShareAgain] is set while this phone could not store all of a share.
 */
@Composable
fun NewThreadScreen(core: T3Core, route: Route.NewThread, isLeft: () -> Boolean, onTryShareAgain: (() -> Unit)?, onFull: () -> Unit, onCovered: () -> Unit, onDiscard: () -> Unit, onBack: () -> Unit) {
  val open = remember(route.id) { core.newThread(route.draft).let { OpenNewThread(it, TextFieldState(it.model.value.run { joinWritten(text, it.takeArrived()) }), isLeft) } }
  val handle = open.handle
  val field = open.field
  val live by handle.model.collectAsStateWithLifecycle()
  val prefs = rememberHomePrefs()
  val disabled = prefs.disabled(live.hosts)
  val queue = rememberLaunchQueue()
  val context = LocalContext.current.applicationContext
  var choices by remember(handle) { mutableStateOf<SharedPreferences?>(null) }
  var needsProject by remember(handle) { mutableStateOf(false) }
  LaunchedEffect(handle) {
    val (store, pending) = withContext(Dispatchers.IO) {
      val store = context.getSharedPreferences("pending-project", Context.MODE_PRIVATE)
      store to (store.all[handle.draft] ?: false)
    }
    needsProject = pending != false
    choices = store
  }
  val loaded = choices != null && queue.loaded && prefs.loaded
  val scratchRoot = if (live.project == ProjectPick.Scratch) core.facts.collectAsStateWithLifecycle().value[live.host]?.scratchRoot else null
  val requireChoice = needsProject || live.project == ProjectPick.Scratch && scratchRoot.isNullOrBlank()
  fun requireProject(required: Boolean) {
    needsProject = required
    val edit = choices?.edit() ?: return
    if (required) edit.putBoolean(handle.draft, true) else edit.remove(handle.draft)
    edit.apply()
  }
  LaunchedEffect(handle, loaded, disabled, live.host) {
    if (loaded && live.host?.value in disabled && !live.locked && live.text.isBlank() && live.images.isEmpty()) {
      live.hosts.firstOrNull { it.id.value !in disabled }?.let {
        handle.pickHost(it.id)
        requireProject(true)
      }
    }
  }
  val model = remember(live, disabled, requireChoice) {
    if (disabled.isEmpty() && !requireChoice) return@remember live
    val hidden = live.host?.value in disabled
    val allowed = live.hosts.filterNot { it.id.value in disabled }
    when {
      hidden -> live.copy(hosts = allowed, host = null, project = null, projects = emptyList(), blockers = setOf(StartBlocker.NoHost))
      requireChoice -> live.copy(hosts = allowed, project = null, blockers = setOf(StartBlocker.NoProject))
      else -> live.copy(hosts = allowed)
    }
  }
  val pickHost: (EnvironmentId) -> Unit = { target ->
    if (target != model.host && target.value !in disabled) {
      val facts = core.facts.value
      val projects = live.hosts.flatMap { host -> core.shell(host.id)?.value?.state?.checkouts(host.id, facts[host.id]?.scratchRoot).orEmpty() }
      val source = projects.firstOrNull { it.ref.environmentId == live.host && it.ref.projectId == (model.project as? ProjectPick.Existing)?.id }
      val match = source?.let { matchDraftProject(it, target, projects, disabled) }
      handle.pickHost(target)
      val destination = handle.model.value
      if (destination.host == target) {
        val pick = when {
          match != null -> ProjectPick.Existing(match.ref.projectId)
          model.project == ProjectPick.Scratch || source?.isScratch == true -> destination.projects.firstOrNull { it.isScratch }?.pick
          else -> null
        }
        requireProject(pick == null)
        if (pick != null) handle.pickProject(pick)
      }
    }
  }
  val pickProject: (ProjectPick) -> Unit = { pick ->
    handle.pickProject(pick)
    requireProject(false)
  }
  val full = route.full || !LocalFastLabs.current.quickComposeEnabled
  var quickExit by remember(handle) { mutableStateOf<(() -> Unit)?>(null) }
  fun leave(action: () -> Unit) {
    if (full) action() else if (quickExit == null) quickExit = action
  }
  val enqueue: () -> Unit = {
    val text = field.text.toString()
    handle.edit(text)
    val now = handle.model.value
    val root = core.facts.value[now.host]?.scratchRoot
    val signature = now.launchSignature(now.text, root)
    if (now.canQueue && prefs.allows(now.host) && signature != null && signature == model.launchSignature(text, scratchRoot)) {
      if (now.settledWorkspace == null) handle.pickWorkspace(WorkspaceMode.Local)
      queue.enqueue(handle.draft, signature)
      leave(onBack)
    }
  }
  val currentBack by rememberUpdatedState { leave(onBack) }
  LaunchedEffect(handle) { snapshotFlow { field.text.toString() }.collect(handle::edit) }
  LaunchedEffect(handle) {
    var locked = handle.model.value.locked
    handle.model.collect { now ->
      if (locked && !now.locked) field.setTextAndPlaceCursorAtEnd(now.text)
      locked = now.locked
      if (now.arrived.isNotEmpty()) field.setTextAndPlaceCursorAtEnd(joinWritten(field.text.toString(), handle.takeArrived()))
    }
  }
  LaunchedEffect(handle) {
    handle.model.first { it.phase.holdsDraft || it.elsewhere }
    currentBack()
  }
  LaunchedEffect(full) { if (full && !route.full) onFull() }
  val beganQuick = remember(route.id) { !full }
  val focus = remember { FocusRequester() }
  val currentCovered by rememberUpdatedState(onCovered)
  LaunchedEffect(full) { if (full) currentCovered() }
  val host = model.host
  val destination = model.projects.firstOrNull { it.pick == model.project }
  var choosing by remember(handle, host, destination) { mutableStateOf(false) }
  val focusManager = LocalFocusManager.current
  DraftPickerHost(quick = !full) {
    FastDesign.Theme(FastSurface.NewThread, Fast.colors.isDark) {
      NewThreadContent(core, model, loaded, loaded && live.hosts.isNotEmpty() && model.hosts.isEmpty(), field, handle, full, beganQuick, focus, onTryShareAgain, onFull, { leave(onDiscard) }, onBack, quickExit, pickHost, pickProject, enqueue) {
        if (model.project != null) {
          focusManager.clearFocus()
          choosing = true
        }
      }
    }
    if (choosing && !requireChoice && host != null && !model.locked && !model.phase.holdsDraft) {
      val project = (model.project as? ProjectPick.Existing)?.id
      ModelPicker(core, host, project, destination?.path, RunSettings(model.model, model.runtime), { choosing = false }) { tools, base, target, catalog ->
        val now = handle.model.value
        if (now.host != host || now.project != model.project || now.projects.firstOrNull { it.pick == now.project } != destination ||
          base != RunSettings(now.model, now.runtime) || tools.identity !== core.shell(host)?.value?.confirmedSession) SwitchResult(SwitchIssue.Changed)
        else {
          handle.applySelection(catalog, target)
          SwitchResult()
        }
      }
    }
  }
}

@Composable
private fun NewThreadContent(
  core: T3Core,
  model: NewThreadModel,
  loaded: Boolean,
  hiddenHosts: Boolean,
  field: TextFieldState,
  handle: NewThreadHandle,
  full: Boolean,
  beganQuick: Boolean,
  focus: FocusRequester,
  onTryShareAgain: (() -> Unit)?,
  onFull: () -> Unit,
  onDiscard: () -> Unit,
  onBack: () -> Unit,
  quickExit: (() -> Unit)?,
  pickHost: (EnvironmentId) -> Unit,
  pickProject: (ProjectPick) -> Unit,
  enqueue: () -> Unit,
  onPicker: () -> Unit,
) {
  val enabled = loaded && !model.locked && model.phase != LaunchPhase.Starting
  val host = model.host
  val project = model.projects.firstOrNull { it.pick == model.project }
  val computer = model.hosts.firstOrNull { it.id == host }?.label
  var panel by remember(handle) { mutableStateOf<DraftPanel?>(null) }
  val show: (DraftPanel?) -> Unit = { panel = it }
  val composer: @Composable () -> Unit = {
    if (beganQuick && enabled) LaunchedEffect(focus, full) {
      if (full) androidx.compose.runtime.withFrameNanos { }
      focus.requestFocus()
    }
    if (enabled) Suggestions(field, {
      val root = project?.path
      val instance = model.model?.instanceId
      remember(core, root, instance, host, model.hosts) {
        if (root != null && instance != null && host != null) core.draftCommands(host, root, instance) else null
      }
    }, onPicker)
    if (enabled && host != null && model.projects.none { !it.isScratch }) {
      SectionRow("Add project", onClick = { show(DraftPanel.Add) })
    }
    if (full && project != null && !project.isScratch) {
      CheckoutRow(when (model.settledWorkspace) {
        WorkspaceMode.NewWorktree -> "New worktree"
        WorkspaceMode.Local -> "Current checkout"
        null -> "Checkout"
      }, model.branchLabel, enabled, show)
    }
    NewThreadComposer(core, model, hiddenHosts, field, handle, full, enabled, focus, onTryShareAgain,
      { if (project == null) show(DraftPanel.Project) else onPicker() }, onDiscard, enqueue)
  }
  if (full) FullDraft(project?.title, computer, project?.path != null && !project.isScratch, enabled, onBack, show, composer)
  else QuickComposeSheet(project?.title ?: "Choose project", enabled, { show(DraftPanel.Project) }, onFull, onBack, composer, quickExit)
  val active = panel
  if (enabled && active != null) key(active) { DraftPicker(active, core, model, hiddenHosts, handle, pickHost, pickProject, show) }
}

@Composable
private fun NewThreadComposer(core: T3Core, model: NewThreadModel, hiddenHosts: Boolean, field: TextFieldState, handle: NewThreadHandle, full: Boolean, enabled: Boolean, focus: FocusRequester, onTryShareAgain: (() -> Unit)?, onPicker: () -> Unit, onDiscard: () -> Unit, enqueue: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val images = model.images
  val context = LocalContext.current
  val room = if (enabled && model.takesImages) (ImageRules.MAX_PER_MESSAGE - images.size - model.preparing).coerceAtLeast(0) else 0
  val fileHost = model.host?.takeIf { !model.locked && model.factsLive && images.any { it.isDocument } }
  var limits by remember(fileHost) { mutableStateOf<AttachmentLimits?>(null) }
  if (fileHost != null) LaunchedEffect(core, fileHost) { limits = core.attachmentLimits(fileHost) }
  val fileProblem = if (fileHost == null) null else when (val max = limits?.fileBytes) {
    null -> if (limits == null) "Checking file support…" else "This host cannot accept files. Remove them or pick another host."
    else -> if (images.any { it.isDocument && it.sizeBytes > max }) "This host accepts files up to ${byteWords(max)}. Remove larger files or pick another host." else null
  }
  val pick = model.host?.let { rememberAttachmentPicker(core, it, handle.draft, room, model.factsLive && (enabled || model.locked), handle::attach) }
  val preparing = pick?.preparing == true || model.preparing > 0
  val shape = theme.radius.fieldShape
  val holds by remember(field, images) { derivedStateOf { field.text.isNotBlank() || images.isNotEmpty() } }
  var givingUp by remember(model.phase) { mutableStateOf(false) }
  Column(
    Modifier.fillMaxWidth().composerAnchor(),
  ) {
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      (if (givingUp) GIVING_UP else fileProblem?.let { Note(it, failed = limits != null) } ?: noteOf(model, hiddenHosts))?.takeIf { full || it.failed || holds || hiddenHosts }?.let { Txt(it.text, theme.type.footnote, if (it.failed) colors.dangerForeground else colors.foregroundMuted) }
      if (model.unsaved) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4)) {
          Txt("This phone could not save this draft. It is gone if the app closes.", theme.type.footnote, colors.dangerForeground, Modifier.weight(1f))
          TextButton("Save again", handle::saveAgain)
          TextButton("Copy") { copyToClipboard(context, field.text.toString()) }
        }
      }
      if (onTryShareAgain != null && !model.unsaved) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4)) {
          Txt(SHARE_STUCK, theme.type.footnote, colors.dangerForeground, Modifier.weight(1f))
          TextButton("Try again", onTryShareAgain)
        }
      }
      if (model.imagesUnread && !model.locked) UnreadImages(handle::retryImages)
      ImageTray(images, if (model.locked) 0 else model.preparing, onRemove = { id -> if (enabled) handle.detach(id) })
      if (!model.locked && (!full || holds || model.plan)) StartLine(model, enabled, onPicker)
    }
    val unreadable = (model.phase as? LaunchPhase.Failed)?.reason == LaunchFailure.DraftUnreadable
    if (model.locked) {
      Txt(model.text, theme.composerTextStyle, colors.foregroundMuted, Modifier.fillMaxWidth().background(colors.card, shape).padding(theme.space.cardPad), maxLines = 6)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton("Discard", ButtonTone.Secondary, onDiscard, Modifier.weight(1f))
        if (unreadable) PillButton("Copy", ButtonTone.Primary, { copyToClipboard(context, model.text) }, Modifier.weight(1f))
        else if (!model.phase.holdsDraft) {
          PillButton(if (givingUp) "Edit anyway" else "Edit", ButtonTone.Secondary,
            { if (givingUp) handle.editAgain() else givingUp = true }, Modifier.weight(1f))
          PillButton("Retry", ButtonTone.Primary, { handle.start(model, field.text.toString()) }, Modifier.weight(1f),
            fileProblem == null && model.blockers.all { it == StartBlocker.EmptyMessage || it == StartBlocker.ImagesLoading })
        }
      }
      return@Column
    }
    val selected = model.model
    val provider = model.providers.provider(selected)
    val row = selected?.let { provider?.modelFor(it.model) }
    val driver = provider?.driver ?: selected?.instanceId.orEmpty()
    val modes = remember(selected, row, driver) { selected.usageModes(row, driver) }
    val modelName = row?.shortLabel ?: row?.label ?: selected?.model ?: PickerWords.MODEL
    val label = listOfNotNull(modelName,
      selected?.effortLabel(row), PickerWords.access(model.runtime)).joinToString(", ")
    val dictate = if (enabled && model.host != null) DraftDictation(core, ThreadRef(checkNotNull(model.host), ThreadId(handle.draft)), field) else null
    var options by remember { mutableStateOf(false) }
    val action = when {
      model.canQueue && holds -> "Queue"
      holds -> "Start"
      else -> null
    }
    DraftCapsule(field, focus, enabled, full, driver, modes, label, onPicker, { options = true }, dictate,
      action, enabled && !preparing && fileProblem == null && (model.canQueue || model.blockers.all {
        it == StartBlocker.EmptyMessage || it == StartBlocker.ImagesLoading
      }), hasAttachments = images.isNotEmpty() || preparing, modelName = modelName, send = {
      val latest = handle.model.value
      if (pick?.preparing != true && latest.preparing == 0 && latest.images == images) {
        if (model.canQueue) enqueue() else handle.start(model, field.text.toString())
      }
    })
    if (options) FastSheet(true, { options = false }) {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
        if (pick?.open != null) SectionRow("Attach", leading = { Icon(Glyphs.Plus, colors.foreground, 19.dp) }, onClick = {
          options = false
          pick.open()
        })
        SectionRow("Model and access", value = PickerWords.access(model.runtime), onClick = { options = false; onPicker() })
        if (model.canPlan || model.plan) SectionRow("Plan first", value = if (model.plan) "On" else "Off", onClick = {
          options = false
          handle.pickPlan(!model.plan)
        })
        if (holds) SectionRow("Discard draft", leading = { Icon(Glyphs.Trash, colors.dangerForeground, 19.dp) }, onClick = {
          options = false
          onDiscard()
        })
      }
    }
  }
}

@Composable
private fun StartLine(model: NewThreadModel, enabled: Boolean, onPicker: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  if (model.project == null) return
  val pick = model.model
  val host = model.hosts.firstOrNull { it.id == model.host }?.label ?: return
  val row = pick?.let { model.providers.provider(it)?.modelFor(it.model) }
  val runs = row?.shortLabel ?: row?.label ?: pick?.model ?: PickerWords.MODEL
  val how = listOfNotNull(runs, pick?.effortLabel(row), host, "Plan first".takeIf { model.plan }, ("New worktree" + model.base?.let { " from $it" }.orEmpty()).takeIf { model.settledWorkspace == WorkspaceMode.NewWorktree })
  Column(Modifier.fillMaxWidth().clickable(interactionSource = null, indication = null, enabled = enabled, onClickLabel = PickerWords.MODEL, role = Role.Button, onClick = onPicker).padding(vertical = theme.space.unit)) {
    Txt(how.joinToString(" · "), theme.type.footnote, colors.foregroundMuted, maxLines = 2)
    val isFull = model.runtime == RuntimeMode.FullAccess
    Txt(PickerWords.access(model.runtime), if (isFull) theme.type.footnoteBold else theme.type.footnote, if (isFull) colors.foreground else colors.foregroundMuted, maxLines = 1)
  }
}

@Composable
private fun TextButton(label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(label, theme.type.footnoteBold, theme.colors.primaryText, Modifier.clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick).padding(vertical = theme.space.unit * 2), maxLines = 1)
}

private val GIVING_UP = Note("The thread may already be running. If you edit this, Start makes another one.", failed = true)

internal const val HIDDEN_COMPUTERS = "Your computers are hidden from Chats. Show a computer in Settings to start a thread."

internal const val SHARE_STUCK = "This phone could not save all you shared. Free up space."

internal data class Note(val text: String, val failed: Boolean)

internal fun noteOf(model: NewThreadModel, hiddenHosts: Boolean = false): Note? {
  val failure =
    when (val phase = model.phase) {
      is LaunchPhase.Failed -> phase
      LaunchPhase.Starting, is LaunchPhase.Started -> return null
      LaunchPhase.Editing -> null
    }
  val blocker = if (hiddenHosts) HIDDEN_COMPUTERS else blockerText(model)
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
    LaunchFailure.Changed -> failure.message?.let(PickerWords::folderRestriction) ?: "Your choices changed just before Start. Nothing was sent. Check them and tap Start again."
    LaunchFailure.NotSaved -> "This phone could not save the draft, so nothing was sent. Your text is kept. Tap Start to try again."
    LaunchFailure.NotCleared -> "This phone could not discard the draft, so all of it is still here."
    LaunchFailure.ImagesFound -> "This draft has attachments you had not seen yet, so nothing was sent. Check them and tap Start again."
    LaunchFailure.ImagesUnread -> "This draft's attachments could not be read, so nothing was sent. Tap Start again to send only your text."
    LaunchFailure.NotPermitted -> "This device may not start threads on this host. Pair it again."
    LaunchFailure.Refused -> (failure.message ?: "The host refused to start the thread.") + " Change it, or tap Start to try again."
    LaunchFailure.BaseRefused -> failure.message?.let { "The host has no branch $it to start from, so pick another one." } ?: "The host needs a branch to start from, so pick one."
    LaunchFailure.Unconfirmed ->
      if (failure.message != null) "The host answered with an error, but the thread may already be running. Retry sends the same request, so it never runs twice."
      else "No answer came. The thread may already exist. Retry sends the same request, so it is never made twice."
    LaunchFailure.Unreadable -> "The host answered in a way this app cannot read. The thread may already exist."
    LaunchFailure.ImageRefused -> "The host refused an attachment. Nothing was sent. Check file support and size limits or remove the attachment."
    LaunchFailure.DraftUnreadable -> "Another version of this app wrote this draft and this one cannot read all of it. It is kept as it is. Copy it, or discard it."
    LaunchFailure.ImagesNotUploaded -> "The attachments could not be uploaded yet. Nothing was sent. Tap Start to try again."
  }

private val NewThreadModel.canQueue: Boolean
  get() = queueEligible &&
    StartBlocker.HostOffline in blockers && blockers.all {
      it == StartBlocker.HostOffline || it == StartBlocker.EmptyMessage ||
        it == StartBlocker.WorkspaceDefaultReading || it == StartBlocker.WorkspaceDefaultUnreadable
    }

private fun blockerText(model: NewThreadModel): String? {
  if (model.canQueue) return if (model.settledWorkspace == null)
    "Offline. Queue in the project folder when this computer reconnects and the app is open."
  else "Offline. Queue to start when this computer reconnects and the app is open."
  val blocker = StartBlocker.entries.firstOrNull { it != StartBlocker.EmptyMessage && it != StartBlocker.ImagesLoading && (it != StartBlocker.HostOffline || model.blockers.size == 1) && it in model.blockers } ?: return null
  return when (blocker) {
    StartBlocker.NoHost -> if (model.hosts.isEmpty()) "Pair a host to start threads." else "Pick a host for this thread."
    StartBlocker.HostOffline -> "The host is offline. Your draft is kept."
    StartBlocker.NeedsPairing -> "This host needs pairing again. Your draft is kept."
    StartBlocker.NoProject -> if (model.projects.isEmpty()) "This host has no projects yet." else "Pick a project on this computer."
    StartBlocker.NoModel -> if (model.providers.none { it.usable }) "No usable model on this host yet." else "The model you picked can't be used now. Pick a model."
    StartBlocker.RuntimeUnsupported -> "This model no longer offers the access you picked. Pick the access to start with."
    StartBlocker.PlanUnsupported -> "This model no longer offers Plan first. Turn it off to start."
    StartBlocker.WorkspaceUnsupported -> "New worktree isn't available for this project now. Pick a workspace to start."
    StartBlocker.WorkspaceDefaultReading -> "Checking where this project starts threads. Pick a workspace to start now."
    StartBlocker.WorkspaceDefaultUnreadable -> "Couldn't read this project's t3.json to learn where threads start. Pick a workspace to start, or tap the project to read it again."
    StartBlocker.BranchesReading -> "Reading this project's branches…"
    StartBlocker.BranchesUnreadable -> "Couldn't read this project's branches, so tap the project to try again or start in its folder."
    StartBlocker.NoCommits -> "This project has no commits for a new worktree to start from, so start in its folder."
    StartBlocker.NoBase -> "Pick the branch the new worktree starts from."
    StartBlocker.ImagesUnsupported -> "This host does not take attachments. Remove them or pick another host."
    StartBlocker.ImagesPreparing -> if (model.preparing == 1) "Preparing an attachment…" else "Preparing ${model.preparing} attachments…"
    StartBlocker.ImagesTooLarge -> "Attachments exceed the 80 MiB photo or 100 MiB file limit. Remove some to start."
    StartBlocker.TooManyImages -> "A message holds 100 attachments. Remove some to start."
    StartBlocker.MessageTooLong -> Words.MESSAGE_TOO_LONG
    StartBlocker.ImagesLoading, StartBlocker.EmptyMessage -> null
  }
}
