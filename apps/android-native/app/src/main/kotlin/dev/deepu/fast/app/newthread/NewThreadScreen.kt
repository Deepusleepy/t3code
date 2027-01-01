package dev.deepu.fast.app.newthread

import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.projects.AddProjectEntry
import dev.deepu.fast.app.commands.Suggestions
import dev.deepu.fast.core.commands.draftCommands
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.deepu.fast.app.home.queueEligible
import dev.deepu.fast.app.home.checkouts
import dev.deepu.fast.app.home.launchSignature
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.home.rememberLaunchQueue
import dev.deepu.fast.app.speech.Dictation
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.newthread.matchDraftProject
import dev.deepu.fast.app.files.LineField
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.core.attach.attachmentLimits
import dev.deepu.fast.core.attach.isDocument
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.app.files.byteWords
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.app.images.rememberAttachmentPicker
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.picker.ModelPicker
import dev.deepu.fast.app.picker.PickerWords
import dev.deepu.fast.core.picker.*
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.modalBarrier
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.newthread.Branch
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.applySelection
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectChoice
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.WorkspaceMode
import dev.deepu.fast.core.newthread.holdsDraft
import dev.deepu.fast.core.newthread.joinWritten
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
    (context.applicationContext as? dev.deepu.fast.app.FastApp)?.firstFrame?.await()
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
  val model = remember(live, disabled, requireChoice, loaded) {
    if (!loaded) return@remember live.copy(hosts = emptyList(), host = null, projects = emptyList(), project = null, blockers = setOf(StartBlocker.NoHost))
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
  val enqueue: () -> Unit = {
    val text = field.text.toString()
    handle.edit(text)
    val now = handle.model.value
    val root = core.facts.value[now.host]?.scratchRoot
    val signature = now.launchSignature(now.text, root)
    if (now.canQueue && prefs.allows(now.host) && signature != null && signature == model.launchSignature(text, scratchRoot)) {
      if (now.settledWorkspace == null) handle.pickWorkspace(WorkspaceMode.Local)
      queue.enqueue(handle.draft, signature)
      onBack()
    }
  }
  val currentBack by rememberUpdatedState(onBack)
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
  val full = route.full || !LocalFastLabs.current.quickComposeEnabled
  LaunchedEffect(full) { if (full && !route.full) onFull() }
  val growth = remember(route.id) { Growth(full) }
  val focus = remember { FocusRequester() }
  LaunchedEffect(handle) { if (!full && !handle.model.value.locked) focus.requestFocus() }
  if (full) {
    val currentCovered by rememberUpdatedState(onCovered)
    LaunchedEffect(growth) {
      growth.to(1f)
      currentCovered()
    }
  }
  val host = model.host
  val destination = model.projects.firstOrNull { it.pick == model.project }
  var choosing by remember(handle, host, destination) { mutableStateOf(false) }
  NewThreadContent(core, model, field, handle, full, growth, focus, onTryShareAgain, onFull, onDiscard, onBack, pickHost, pickProject, enqueue) { choosing = true }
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

@Stable
private class Growth(full: Boolean) {
  private val grown = Animatable(if (full) 1f else 0f)
  private var sheetHeight = 0
  private var pageHeight = 1

  val shows: Boolean by derivedStateOf { grown.value > 0f }

  suspend fun to(target: Float) {
    grown.animateTo(target, tween(GROW_MS))
  }

  suspend fun drag(up: Float) = grown.snapTo((grown.value + up / (pageHeight - sheetHeight).coerceAtLeast(1)).coerceIn(0f, 1f))

  val isPastRelease: Boolean
    get() = grown.value > GROW_FROM

  val size =
    Modifier.layout { measurable, constraints ->
      val now = grown.value
      pageHeight = constraints.maxHeight
      val placed =
        if (now == 0f) measurable.measure(constraints.copy(minHeight = 0)).also { sheetHeight = it.height }
        else lerp(sheetHeight, pageHeight, now).let { height -> measurable.measure(constraints.copy(minHeight = height, maxHeight = height)) }
      layout(placed.width, placed.height) { placed.place(0, 0) }
    }

  private companion object {
    const val GROW_MS = 245
    const val GROW_FROM = 0.15f
  }
}

@Composable
private fun NewThreadContent(
  core: T3Core,
  model: NewThreadModel,
  field: TextFieldState,
  handle: NewThreadHandle,
  full: Boolean,
  growth: Growth,
  focus: FocusRequester,
  onTryShareAgain: (() -> Unit)?,
  onFull: () -> Unit,
  onDiscard: () -> Unit,
  onBack: () -> Unit,
  pickHost: (EnvironmentId) -> Unit,
  pickProject: (ProjectPick) -> Unit,
  enqueue: () -> Unit,
  onPicker: () -> Unit,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val enabled = !model.locked && model.phase != LaunchPhase.Starting
  Box(Modifier.fillMaxSize().then(if (full) Modifier else Modifier.background(colors.floatingFill.copy(alpha = SCRIM_ALPHA)).modalBarrier(onBack)), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
        .then(if (full) Modifier else Modifier.padding(12.dp).widthIn(max = theme.size.readableMaxWidth).clip(RoundedCornerShape(24.dp)))
        .then(growth.size)
        .fillMaxWidth()
        .then(if (full) Modifier else Modifier.modalBarrier().semantics { paneTitle = "New thread" })
        .background(if (full) colors.screen else colors.composerPanel),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      if (full) AppBar(title = "New thread", subtitle = model.hosts.firstOrNull { it.id == model.host }?.label, onBack = onBack)
      else SheetTop(model, pickHost, pickProject, enabled, growth, onFull, onBack)
      val host = model.host
      val addProject: @Composable () -> Unit = {
        if (host != null && model.projects.none { !it.isScratch }) {
          AddProjectEntry(core, host, enabled = enabled) { added ->
            if (handle.model.value.host == added.environmentId) pickProject(ProjectPick.Existing(added.projectId))
          }
        }
      }
      if (full || growth.shows) {
        NewThreadPickers(
          addProject = addProject,
          pickHost = pickHost,
          pickProject = pickProject,
          hosts = model.hosts,
          host = model.host,
          projects = model.projects,
          project = model.project,
          canPlan = model.canPlan,
          plan = model.plan,
          workspaces = model.workspaces,
          workspace = model.workspace,
          settledWorkspace = model.settledWorkspace,
          base = model.base,
          baseFromRemote = model.baseFromRemote,
          branches = model.branches,
          hasMoreBranches = model.hasMoreBranches,
          enabled = enabled,
          handle = handle,
          modifier = Modifier.weight(1f).widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().background(colors.screen),
        )
      } else {
        Box(Modifier.padding(horizontal = theme.space.gutter)) { addProject() }
      }
      if (enabled) model.host?.let { host ->
        Dictation(core, ThreadRef(host, ThreadId(handle.draft)), field)
      }
      if (enabled) Suggestions(field, {
        val root = model.projects.find { it.pick == model.project }?.path
        val instance = model.model?.instanceId
        val host = model.host
        remember(core, root, instance, host, model.hosts) {
          if (root != null && instance != null && host != null) core.draftCommands(host, root, instance) else null
        }
      }, onPicker)
      NewThreadComposer(core, model, field, handle, full, enabled, focus, onTryShareAgain, onPicker, onDiscard, enqueue)
    }
  }
}

@Composable
private fun NewThreadComposer(core: T3Core, model: NewThreadModel, field: TextFieldState, handle: NewThreadHandle, full: Boolean, enabled: Boolean, focus: FocusRequester, onTryShareAgain: (() -> Unit)?, onPicker: () -> Unit, onDiscard: () -> Unit, enqueue: () -> Unit) {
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
  val pick = model.host?.let { rememberAttachmentPicker(core, it, room, handle::attach) }
  val shape = theme.radius.fieldShape
  val holds = field.text.isNotBlank() || images.isNotEmpty()
  var givingUp by remember(model.phase) { mutableStateOf(false) }
  Column(
    Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().background(colors.composerPanel).padding(horizontal = theme.space.gutter).padding(top = if (full) theme.space.gutter else theme.space.unit, bottom = theme.space.gutter),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    (if (givingUp) GIVING_UP else fileProblem?.let { Note(it, failed = limits != null) } ?: noteOf(model))?.takeIf { full || it.failed || holds }?.let { Txt(it.text, theme.type.footnote, if (it.failed) colors.dangerForeground else colors.foregroundMuted) }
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
    if (model.locked) {
      Txt(model.text, theme.composerTextStyle, colors.foregroundMuted, Modifier.fillMaxWidth().background(colors.card, shape).padding(theme.space.cardPad), maxLines = 6)
    } else {
      BasicTextField(
        state = field,
        enabled = model.phase != LaunchPhase.Starting,
        modifier =
          Modifier.fillMaxWidth()
            .focusRequester(focus)
            .heightIn(min = theme.size.composerRow)
            .background(colors.composerSurface, shape)
            .border(theme.size.hairline, colors.composerBorder, shape)
            .padding(theme.space.cardPad),
        textStyle = theme.composerTextStyle,
        cursorBrush = theme.cursorBrush,
        lineLimits = TextFieldLineLimits.MultiLine(if (full) 2 else 1, if (full) theme.size.composerMaxLines else 4),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        decorator = { inner ->
          Box {
            if (field.text.isEmpty()) Txt("What should the agent do?", theme.type.body, colors.placeholder, maxLines = 1)
            inner()
          }
        },
      )
    }
    StartLine(model, enabled, onPicker)
    Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      val unreadable = (model.phase as? LaunchPhase.Failed)?.reason == LaunchFailure.DraftUnreadable
      if (full && model.phase != LaunchPhase.Starting && (holds || model.locked)) FastButton("Discard", ButtonTone.Secondary, onClick = onDiscard)
      if (model.locked && !unreadable && !model.phase.holdsDraft) FastButton(if (givingUp) "Edit anyway" else "Edit", ButtonTone.Secondary, onClick = { if (givingUp) handle.editAgain() else givingUp = true })
      pick?.let { FastButton("Attach", ButtonTone.Secondary, onClick = it) }
      if (unreadable) {
        FastButton("Copy", ButtonTone.Primary, onClick = { copyToClipboard(context, model.text) }, modifier = Modifier.weight(1f))
      } else {
        FastButton(
          when {
            model.phase.holdsDraft -> "Starting…"
            model.locked -> "Retry"
            model.canQueue -> "Queue"
            else -> "Start"
          },
          ButtonTone.Primary,
          enabled = fileProblem == null && (model.canQueue || model.blockers.all { it == StartBlocker.EmptyMessage || it == StartBlocker.ImagesLoading }) && !model.phase.holdsDraft && (model.locked || holds),
          modifier = Modifier.weight(1f),
          onClick = { if (model.canQueue) enqueue() else handle.start(model, field.text.toString()) },
        )
      }
    }
  }
}

/** What Start will do, in one line. The access comes last and is never cut, and Full access stands out. */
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
  Row(Modifier.fillMaxWidth().clickable(interactionSource = null, indication = null, enabled = enabled, onClickLabel = PickerWords.MODEL, role = Role.Button, onClick = onPicker).padding(vertical = theme.space.unit), verticalAlignment = Alignment.Bottom) {
    Txt(how.joinToString(" · "), theme.type.footnote, colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 2)
    Txt(" · ", theme.type.footnote, colors.foregroundMuted, maxLines = 1)
    val isFull = model.runtime == RuntimeMode.FullAccess
    Txt(PickerWords.access(model.runtime), if (isFull) theme.type.footnoteBold else theme.type.footnote, if (isFull) colors.foreground else colors.foregroundMuted, maxLines = 1)
  }
}

private enum class Place { Host, Project }

@Composable
private fun SheetTop(model: NewThreadModel, pickHost: (EnvironmentId) -> Unit, pickProject: (ProjectPick) -> Unit, enabled: Boolean, growth: Growth, onFull: () -> Unit, onBack: () -> Unit) {
  val theme = Fast.theme
  val scope = rememberCoroutineScope()
  var picking by remember { mutableStateOf<Place?>(null) }
  var pulledDown by remember { mutableFloatStateOf(0f) }
  val closeFrom = with(LocalDensity.current) { theme.size.touch.toPx() }
  Column(Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth()) {
    Row(
      Modifier
        .fillMaxWidth()
        .draggable(
          rememberDraggableState { delta ->
            pulledDown = if (growth.shows) 0f else (pulledDown + delta).coerceAtLeast(0f)
            if (pulledDown == 0f) scope.launch { growth.drag(-delta) }
          },
          Orientation.Vertical,
          onDragStopped = { velocity ->
            when {
              growth.isPastRelease || velocity < -FLING -> onFull()
              pulledDown > closeFrom || velocity > FLING -> onBack()
              else -> growth.to(0f)
            }
            pulledDown = 0f
          },
        )
        .padding(start = theme.space.gutter, end = theme.space.unit),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
        if (model.hosts.size > 1 || model.host == null) {
          PlaceChip(model.hosts.firstOrNull { it.id == model.host }?.label ?: "Pick a host", null, picking == Place.Host, enabled) { picking = if (picking == Place.Host) null else Place.Host }
        }
        val project = model.projects.firstOrNull { it.pick == model.project }
        PlaceChip(project?.title ?: "Pick a project", project?.folder, picking == Place.Project, enabled) { picking = if (picking == Place.Project) null else Place.Project }
      }
      IconButton(Glyphs.ChevronUp, "Open the whole page", onClick = onFull, tint = theme.colors.foregroundMuted)
      IconButton(Glyphs.Close, "Close and keep the draft", onClick = onBack, tint = theme.colors.foregroundMuted)
    }
    val place = picking.takeIf { enabled } ?: return@Column
    LazyColumn(
      Modifier.fillMaxWidth().heightIn(max = theme.size.detailMaxHeight).padding(horizontal = theme.space.gutter),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f),
    ) {
      when (place) {
        Place.Host ->
          items(model.hosts, key = { it.id.value }) { each ->
            PlaceRow(each.label, null, each.id == model.host, enabled) {
              pickHost(each.id)
              picking = null
            }
          }
        Place.Project ->
          items(model.projects) { each ->
            PlaceRow(each.title, each.path, each.pick == model.project, enabled) {
              pickProject(each.pick)
              picking = null
            }
          }
      }
    }
  }
}

@Composable
private fun PlaceChip(label: String, folder: String?, open: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  Row(
    Modifier
      .clickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
      .heightIn(min = theme.size.touch)
      .semantics { stateDescription = if (open) "Open" else "Closed" },
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(Modifier.background(colors.card, theme.radius.buttonShape).border(theme.size.hairline, colors.border, theme.radius.buttonShape).padding(horizontal = theme.space.unit * 3, vertical = theme.space.unit * 1.5f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
      Txt(label, theme.type.footnoteMedium, colors.foreground, Modifier.widthIn(max = CHIP_MAX_WIDTH), maxLines = 1)
      folder?.let { Txt(it, theme.type.footnote, colors.foregroundMuted, Modifier.widthIn(max = CHIP_MAX_WIDTH), maxLines = 1, overflow = TextOverflow.StartEllipsis) }
      Icon(if (open) Glyphs.ChevronUp else Glyphs.ChevronDown, colors.foregroundMuted, theme.size.iconSmall)
    }
  }
}

@Composable
private fun TextButton(label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(label, theme.type.footnoteBold, theme.colors.primaryText, Modifier.clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick).padding(vertical = theme.space.unit * 2), maxLines = 1)
}

private const val SCRIM_ALPHA = 0.5f
private const val FLING = 1_000f
private val CHIP_MAX_WIDTH = 180.dp

@Composable
private fun NewThreadPickers(
  addProject: @Composable () -> Unit,
  pickHost: (EnvironmentId) -> Unit,
  pickProject: (ProjectPick) -> Unit,
  hosts: List<dev.deepu.fast.core.runtime.EnvironmentModel>,
  host: dev.deepu.fast.core.EnvironmentId?,
  projects: List<ProjectChoice>,
  project: dev.deepu.fast.core.newthread.ProjectPick?,
  canPlan: Boolean,
  plan: Boolean,
  workspaces: List<WorkspaceMode>,
  workspace: WorkspaceMode,
  settledWorkspace: WorkspaceMode?,
  base: String?,
  baseFromRemote: Boolean,
  branches: List<Branch>,
  hasMoreBranches: Boolean,
  enabled: Boolean,
  handle: NewThreadHandle,
  modifier: Modifier,
) {
  val theme = Fast.theme
  val colors = theme.colors
  Column(
    modifier.verticalScroll(rememberScrollState()).padding(theme.space.gutter),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap * 1.5f),
  ) {
    if (hosts.isNotEmpty()) {
      Section("Computer") { for (each in hosts) Choice(each.label, each.id == host, enabled) { pickHost(each.id) } }
    }
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
      Txt("Project", theme.type.labelMedium, colors.foregroundMuted, maxLines = 1)
      for (each in projects) PlaceRow(each.title, each.path, each.pick == project, enabled) { pickProject(each.pick) }
      addProject()
    }
    if (canPlan || plan) Section("Plan first") {
      Choice("Off", !plan, enabled) { handle.pickPlan(false) }
      Choice("On", plan, enabled && canPlan) { handle.pickPlan(true) }
    }
    if (project != null) {
      Section("Checkout") {
        for (mode in WorkspaceMode.entries) {
          if (mode in workspaces || mode == workspace) Choice(if (mode == WorkspaceMode.Local) "Current checkout" else "New worktree", mode == settledWorkspace, enabled && mode in workspaces) { handle.pickWorkspace(mode) }
        }
      }
    }
    if (settledWorkspace == WorkspaceMode.Local && project != null && project != ProjectPick.Scratch) {
      val branch = branches.firstOrNull { it.isCurrent }?.name ?: "Current branch"
      Txt("Branch · $branch", theme.type.footnote, colors.foregroundMuted)
    }
    if (settledWorkspace == WorkspaceMode.NewWorktree && branches.isNotEmpty()) key(host, project, projects.firstOrNull { it.pick == project }?.path, branches) { BranchPicker(base, baseFromRemote, branches, hasMoreBranches, enabled, handle) }
  }
}

/** Where the new worktree starts. A repository with many branches also gets a search, which its host answers. */
@Composable
private fun BranchPicker(base: String?, fromRemote: Boolean, branches: List<Branch>, hasMore: Boolean, enabled: Boolean, handle: NewThreadHandle) {
  val theme = Fast.theme
  val query = rememberTextFieldState()
  var search by remember { mutableStateOf<BranchSearch>(BranchSearch.None) }
  LaunchedEffect(handle) {
    snapshotFlow { query.text.trim().toString() }.collectLatest { asked ->
      if (asked.isEmpty()) {
        search = BranchSearch.None
        return@collectLatest
      }
      delay(SEARCH_PAUSE_MS)
      val question = handle.findBranches(asked)
      try {
        search = question.await()?.let(BranchSearch::Found) ?: BranchSearch.Failed
      } finally {
        question.cancel()
      }
    }
  }
  val shown = (search as? BranchSearch.Found)?.branches ?: branches
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
    Section("Base branch") {
      for (each in shown) {
        Choice(each.name + if (each.isCurrent) " · current" else if (each.isDefault) " · default" else "", each.name == base, enabled) {
          handle.pickBase(each.name)
          query.clearText()
        }
      }
    }
    if (search == BranchSearch.Failed) Txt("The host could not search its branches.", theme.type.footnote, theme.colors.foregroundMuted)
    if (shown.isEmpty()) Txt("No branch has that in its name.", theme.type.footnote, theme.colors.foregroundMuted)
    if (hasMore || branches.size > FEW_BRANCHES) LineField(query, "Search branches", glyph = Glyphs.Search)
    if (fromRemote) Txt("Starts from the remote's newest commits.", theme.type.footnote, theme.colors.foregroundMuted)
  }
}

private sealed interface BranchSearch {
  data object None : BranchSearch

  data object Failed : BranchSearch

  data class Found(val branches: List<Branch>) : BranchSearch
}

private const val SEARCH_PAUSE_MS = 200L
private const val FEW_BRANCHES = 8
private val CHOICE_MAX_WIDTH = 280.dp

@Composable
private fun Section(title: String, choices: @Composable () -> Unit) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) {
    Txt(title, theme.type.labelMedium, theme.colors.foregroundMuted, maxLines = 1)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f)) { choices() }
  }
}

@Composable
private fun PlaceRow(title: String, path: String?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.buttonShape
  Pressable(
    onClick = onClick,
    enabled = enabled,
    label = listOfNotNull(title, path).joinToString(", "),
    modifier =
      Modifier.semantics { this.selected = selected }
        .fillMaxWidth()
        .heightIn(min = theme.size.buttonMinHeight)
        .background(if (selected) colors.groupedCard else colors.card, shape)
        .border(theme.size.hairline, if (selected) colors.iconMuted else colors.border, shape)
        .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 1.5f),
  ) {
    Column(Modifier.fillMaxWidth()) {
      Txt(title, theme.type.footnoteMedium, if (enabled) colors.foreground else colors.foregroundTertiary, maxLines = 1)
      path?.let { Txt(it, theme.type.label, colors.foregroundTertiary, maxLines = 2) }
    }
  }
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.buttonShape
  Pressable(
    onClick = onClick,
    enabled = enabled,
    label = label,
    modifier =
      Modifier.semantics { this.selected = selected }
        .widthIn(max = CHOICE_MAX_WIDTH)
        .heightIn(min = theme.size.buttonMinHeight)
        .background(if (selected) colors.groupedCard else colors.card, shape)
        .border(theme.size.hairline, if (selected) colors.iconMuted else colors.border, shape)
        .padding(horizontal = theme.space.cardPad),
  ) {
    Txt(label, theme.type.footnoteMedium, if (enabled) colors.foreground else colors.foregroundTertiary, maxLines = 1)
  }
}

private val GIVING_UP = Note("The thread may already be running. If you edit this, Start makes another one.", failed = true)

internal const val SHARE_STUCK = "This phone could not save all you shared. Free up space."

internal data class Note(val text: String, val failed: Boolean)

internal fun noteOf(model: NewThreadModel): Note? {
  val failure =
    when (val phase = model.phase) {
      is LaunchPhase.Failed -> phase
      LaunchPhase.Starting, is LaunchPhase.Started -> return null
      LaunchPhase.Editing -> null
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
