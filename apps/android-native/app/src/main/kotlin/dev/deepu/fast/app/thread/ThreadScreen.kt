package dev.deepu.fast.app.thread

import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.ChatOption
import dev.deepu.fast.app.theme.DevicePreferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalView
import dev.deepu.fast.core.present.AssistantMessageRow
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.platform.LocalDensity
import dev.deepu.fast.app.ui.chromeTween
import dev.deepu.fast.app.ui.AnchoredMenu
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.actions.ThreadChoicesMenu
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.ui.Format
import dev.deepu.fast.app.ui.LocalTicker
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.prompt.PromptSuggestionSource
import dev.deepu.fast.app.glass.Backdrop
import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.ActionBar
import dev.deepu.fast.app.actions.ForceStopOffer
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.actions.forceStopOffer
import dev.deepu.fast.app.actions.leadLabel
import dev.deepu.fast.app.commands.ProjectPulls
import dev.deepu.fast.app.commands.Suggestions
import dev.deepu.fast.app.details.FooterDivider
import dev.deepu.fast.app.details.UnpinGlyph
import dev.deepu.fast.app.details.ThreadDetailsPanel
import dev.deepu.fast.app.details.forDisplay
import dev.deepu.fast.app.details.visibleTools
import dev.deepu.fast.app.files.LocalFileLinks
import dev.deepu.fast.app.files.rememberThreadFiles
import dev.deepu.fast.app.git.GitSheet
import dev.deepu.fast.app.groups.GroupDestination
import dev.deepu.fast.app.handoff.HandoffSheet
import dev.deepu.fast.app.images.LocalImageHost
import dev.deepu.fast.app.images.rememberAttachmentPicker
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.picker.LiveModelControl
import dev.deepu.fast.app.picker.rememberLiveModelControl
import dev.deepu.fast.app.settings.AccessDestination
import dev.deepu.fast.app.sidechat.*
import dev.deepu.fast.app.speech.ReadAloudControl
import dev.deepu.fast.app.speech.reader
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ApprovalCardView
import dev.deepu.fast.app.ui.AskingChildren
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.ChildAnswerLine
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalIs24Hour
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.OperationLine
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.QuestionCardView
import dev.deepu.fast.app.ui.QueueActions
import dev.deepu.fast.app.ui.QueueView
import dev.deepu.fast.app.ui.QueuedRewrite
import dev.deepu.fast.app.ui.RecoveryLine
import dev.deepu.fast.app.ui.BackgroundWork
import dev.deepu.fast.app.ui.RunningSheet
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.StopNote
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.WaitingCardView
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.app.ui.countComposition
import dev.deepu.fast.app.ui.opensThread
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.commands.commandSource
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.git.git
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.picker.settings
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionAnswers
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QuestionDraft
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.RequestCard
import dev.deepu.fast.core.present.RunningWork
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadFamily
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.present.WaitingCard
import dev.deepu.fast.core.present.shown
import dev.deepu.fast.core.runtime.ChildRequests
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.sidechat.ForkPoint
import dev.deepu.fast.core.sidechat.conversation
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
private fun ThreadHandle.modelSlice(same: (ThreadModel, ThreadModel) -> Boolean) = key(this) {
  remember(this, same) { model.distinctUntilChanged(same) }.collectAsStateWithLifecycle(model.value)
}

@Composable
fun ThreadScreen(
  core: T3Core,
  warm: WarmHandles,
  route: Route.Thread,
  fronts: IntState,
  autoSend: String?,
  onAutoSendConsumed: () -> Unit,
  onBack: () -> Unit,
  onLeave: () -> Unit,
  onOpenThread: (ThreadRef) -> Unit,
  onPush: ((id: String) -> Route) -> Unit,
  onAnchorConsumed: () -> Unit = {},
  onClear: (() -> Unit)? = null,
  promptSource: PromptSuggestionSource? = null,
  visible: Boolean = true,
  onSideChat: (ThreadRef, String) -> Unit = { ref, question -> core.addToDraft(ref, question); onOpenThread(ref) },
) {
  val open = remember(route.id, route.ref) { OpenThread(warm.take(route.ref) ?: core.thread(route.ref), TextFieldState()) }
  val handle = open.handle
  val field = open.field
  val targets = LocalDraftTargets.current
  DisposableEffect(targets, open) {
    targets?.fields?.put(route.ref, field)
    onDispose { targets?.fields?.remove(route.ref, field) }
  }
  val model by handle.modelSlice { a, b ->
    a.header == b.header && a.confirmedSession === b.confirmedSession && a.stop == b.stop &&
      a.status == b.status && a.requests == b.requests && a.pendingSecret == b.pendingSecret &&
      a.rows.isEmpty() == b.rows.isEmpty()
  }
  val expanded = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val foldToggled = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val personalization by DevicePreferences.get(LocalContext.current).appearance.personalization.state.collectAsStateWithLifecycle()
  if (ChatOption.Haptics in personalization.chat) StreamingHaptics(handle)
  val transcript = rememberTranscriptHandle()
  val location = route.anchor?.let { locate(it, handle, transcript, foldToggled, expanded, onAnchorConsumed) }
  if (location == null) LaunchedEffect(handle) { snapshotFlow { foldToggled.value }.collect(handle::folds) }
  LaunchedEffect(handle) { snapshotFlow { field.text.toString() }.collect(handle::edit) }
  LaunchedEffect(handle) { handle.unclaimed.collect { open.claim() } }
  var reading by remember(handle) { mutableStateOf<Reading?>(null) }
  var menu by remember(handle) { mutableStateOf<MenuStep?>(null) }
  var details by key(route.id, route.ref) { rememberSaveable { mutableStateOf(false) } }
  val panel = remember(route.id, route.ref) { Animatable(if (details) 1f else 0f) }
  val anchors = remember(handle) { HeaderAnchors() }
  val focusManager = LocalFocusManager.current
  var drag by remember(panel) { mutableStateOf<Float?>(null) }
  val progress = remember(panel) { { drag ?: panel.value } }
  val mounted by remember(panel) { derivedStateOf { drag != null || panel.value > 0f } }
  val distance = with(LocalDensity.current) { 128.dp.toPx() }
  val pull = Modifier.draggable(
    rememberDraggableState { delta -> drag = (progress() + delta / distance).coerceIn(0f, 1f) },
    Orientation.Vertical, enabled = menu == null,
    onDragStarted = { focusManager.clearFocus(); drag = panel.value },
    onDragStopped = { velocity ->
      val fraction = progress()
      panel.snapTo(fraction)
      details = if (kotlin.math.abs(velocity) > distance * 3) velocity > 0 else fraction >= .5f
      drag = null
    },
  )
  LaunchedEffect(panel, details, drag != null) {
    if (drag == null) panel.animateTo(if (details) 1f else 0f, chromeTween(if (details) 185 else 150, exiting = !details))
  }
  val control = rememberLiveModelControl(core, handle, resolveUnlisted = true)
  var fork by remember(handle) { mutableStateOf<Pair<ForkPoint.Reply, String>?>(null) }
  fun closeDetails() {
    details = false
    menu = null
  }
  val usage = {
    closeDetails()
    focusManager.clearFocus()
    onPush { Route.Usage(it, route.ref.environmentId, returnToThread = true) }
  }
  val menuStop = { snapshot: ThreadModel ->
    snapshot.stop?.takeIf {
      snapshot.status == ThreadStatus.Current && !it.leftBehind && !it.isUnderWay && control.composerStop != it.run
    }
  }
  var showsRunning by remember(handle) { mutableStateOf(false) }
  var tool by remember(handle) { mutableStateOf<ThreadTool?>(null) }
  val scope = rememberCoroutineScope()
  val live = remember(core, handle, model.confirmedSession) { model.confirmedSession?.let { core.conversation(route.ref, it) } }
  val env = route.ref.environmentId
  val facts by remember(core, env) { core.facts.map { it[env] }.distinctUntilChanged() }
    .collectAsStateWithLifecycle(core.facts.value[env])
  val supported = facts?.confirmedSession === model.confirmedSession && facts?.abilities?.sideChats == true
  val onSide: (() -> Unit)? = if (model.header.canStartSideChat(live != null, supported)) ({ tool = ThreadTool.Side }) else null
  val speaker = reader(core, route.ref, model.confirmedSession)
  val actions =
    remember(handle, speaker, live, supported, onSide != null) {
      TranscriptActions(
        onSide = onSide,
        onToggle = expanded::toggle,
        onToggleFold = foldToggled::toggle,
        onLoadOlder = handle::loadOlder,
        onRetry = handle::retry,
        onDiscard = handle::discard,
        onViewport = handle::viewport,
        environment = route.ref.environmentId,
        open = { ref -> Modifier.opensThread(ref, warm, onOpenThread) },
        author = { author -> authorLine(core, route.ref.environmentId, author) },
        evidence = handle::evidence,
        onRead = { reading = it },
        covered = { reading != null || details },
        thread = route.ref,
        insert = { words ->
          field.setTextAndPlaceCursorAtEnd(listOf(field.text.toString(), words).filter { it.isNotBlank() }.joinToString("\n\n"))
        },
        fork = if (live == null) null else { point, preview -> fork = point to preview },
        playback = { row, text -> ReadAloudControl(row.messageId, text, speaker) },
        citations = { text ->
          Citations(text) { citation -> onPush { Route.Thread(it, citation.thread, ThreadAnchor.Message(citation.messageId)) } }
        },
      )
    }
  val theme = Fast.theme
  val context = LocalContext.current
  val is24Hour = remember(context, fronts.intValue) { android.text.format.DateFormat.is24HourFormat(context) }
  val files = rememberThreadFiles(core, route.ref, model.header, onPush)
  val destination = LocalDestination.current
  when (val target = destination?.target) {
    is DeepLink.Thread -> if (target.ref == route.ref && target.prompt != null) LaunchedEffect(target) {
      actions.insert?.invoke(target.prompt)
      destination.consume()
    }
    is DeepLink.Terminal, is DeepLink.Files -> {
      val ref = if (target is DeepLink.Terminal) target.ref else (target as DeepLink.Files).ref
      if (ref == route.ref && model.confirmedSession != null) LaunchedEffect(target, model.confirmedSession) {
        val tools = core.tools(env)
        val workspace = try {
          tools.takeIf { it.identity === model.confirmedSession }?.workspace(ref.threadId)
        } finally {
          tools.close()
        }
        val header = model.header
        destination.consume()
        when {
          workspace == null -> android.widget.Toast.makeText(context, "Workspace unavailable", android.widget.Toast.LENGTH_SHORT).show()
          target is DeepLink.Terminal -> onPush { Route.Terminal(it, workspace, header.worktreePath, target.terminalId ?: "term-1") }
          target is DeepLink.Files && target.path != null -> onPush { Route.File(it, workspace, target.path, header.project) }
          else -> onPush { Route.Files(it, workspace, header.project, header.branch) }
        }
      }
    }
    else -> Unit
  }
  CompositionLocalProvider(LocalIs24Hour provides is24Hour, LocalImageHost provides route.ref.environmentId, LocalFileLinks provides files.openLink) {
    ProvideTicker(if (model.stop == null) theme.motion.relativeTimeTickMs else theme.motion.timerTickMs) {
      ThreadChrome(
        detailsProgress = progress,
        top = {
          val header = model.header
          val request = model.requests.firstOrNull { it.answerable }
          val subtitle = statusWords(model.status, model.rows.isNotEmpty()) ?: when {
            header.workspace == ThreadWorkspace.WorktreeMissing -> Words.place(header.forDisplay(), null)
            request is ApprovalCard -> "Approval needed"
            request is QuestionCard && request.prompts.any { it.requirement == dev.deepu.fast.core.present.Requirement.Required } -> "Question"
            model.stop?.isUnderWay == true -> "Stopping"
            model.stop?.leftBehind == false -> "Working"
            header.family.parent != null -> header.family.parent?.let(Words::parentOf)
            else -> null
          }
          ThreadHeaderBar(header.title, subtitle, progress, details, if (mounted || menu != null) ::closeDetails else onBack,
            onDetails = { focusManager.clearFocus(); menu = null; details = !details },
            onActions = { details = false; menu = if (menu == null) MenuStep.Choose else null },
            anchors = anchors, pull = pull,
            startedAt = model.stop?.startedAtEpochMs?.takeIf { subtitle == "Working" },
          )
          ConversationBar(core, route.ref, model, live, onSide, tool, { tool = it }, onOpenThread, onSideChat)
        },
        bottom = {
          val dock by handle.modelSlice { a, b ->
            a.composer == b.composer && a.requests == b.requests && a.status == b.status &&
              a.operations == b.operations && a.queue == b.queue && a.stop == b.stop &&
              a.running == b.running && a.setup == b.setup && a.header.model == b.header.model &&
              a.header.family == b.header.family
          }
          Column {
            if (autoSend != null) InitialMessage(autoSend, onAutoSendConsumed) {
              val ready = handle.model.first { it.composer.offer != SendOffer.Unavailable }
              val offer = ready.composer.messageOffer(core.followUp.value)
              val sent = handle.send(autoSend, ready.composer, offer = offer, keepsDraft = true)
              if (sent != null) transcript.followNextAppend()
              sent
            }
            val stop = dock.stop?.takeIf { dock.status == ThreadStatus.Current }
            BottomPanels(
              dock.requests, dock.status, dock.operations, dock.queue, dock.composer, stop, dock.running, forceStopOffer(core, route.ref, stop), handle, field, open.claims, transcript,
              modelName = dock.header.model,
              control = control, onUsage = usage, onClear = onClear, promptSource = promptSource,
              onSide = onSide,
              onShowRunning = remember(handle) { { showsRunning = true } },
              attachments = facts?.abilities?.attachments == true,
              family = dock.header.family,
              core = core,
              warm = warm,
              author = actions.author,
              onOpenThread = onOpenThread,
              setup = dock.setup?.let { setup -> { maxHeight, modifier -> SetupCard(core, route.ref, handle, setup, maxHeight, modifier) } },
            )
          }
        },
        content = { top, bottom ->
          val feed by handle.modelSlice { a, b ->
            a.rows === b.rows && a.older == b.older && a.status == b.status && a.header.isLoaded == b.header.isLoaded
          }
          Backdrop(LocalGlassBackdrop.current) {
            if (feed.rows.isEmpty()) ThreadEmpty(feed.status, feed.header.isLoaded, Modifier.align(Alignment.Center).padding(top = top, bottom = bottom))
            val visible = location?.frozen ?: feed
            Transcript(
              visible.rows, visible.older, expanded.value, actions, transcript, Modifier.fillMaxSize(),
              core = core, isCurrent = visible.status == ThreadStatus.Current, locating = location != null, target = location?.target,
              topInset = top, bottomInset = bottom,
              showActions = ChatOption.Actions in personalization.chat,
              lastMessage = ChatOption.LastMessage in personalization.chat,
            )
          }
          if (location != null) LocationNotice(location, feed.older != OlderHistory.None, Modifier.align(Alignment.TopCenter).padding(top = top).padding(theme.space.gutter), onAnchorConsumed)
        },
        panels = {
          if (details || mounted || menu != null) {
            val toolsModel by handle.modelSlice { a, b ->
              a.header == b.header && a.confirmedSession === b.confirmedSession && a.status == b.status &&
                a.requests == b.requests && a.stop == b.stop && a.running == b.running
            }
            ThreadTools(
              core, route.ref, toolsModel, menu, details, progress, anchors, pull,
              onStop = menuStop(toolsModel)?.let { stop -> { handle.act(ThreadAction.Stop(stop)) } },
              sideChats = { ConversationLinks(core, route.ref, toolsModel.header, onSide, onOpenThread) },
              onFiles = {
                closeDetails()
                val header = toolsModel.header
                if (header.projectRoot != null || header.worktreePath != null || header.workspace != ThreadWorkspace.Checkout) {
                  files.browse()
                } else {
                  val tools = core.tools(route.ref.environmentId)
                  val workspace = try {
                    tools.takeIf { it.identity === toolsModel.confirmedSession }?.workspace(route.ref.threadId)
                  } finally {
                    tools.close()
                  }
                  if (workspace != null) onPush { id -> Route.Files(id, workspace, header.project, header.branch) }
                  else files.browse()
                }
              },
              onTerminal = { workspace -> closeDetails(); onPush { id -> Route.Terminal(id, workspace, toolsModel.header.worktreePath) } },
              onChanges = { workspace -> closeDetails(); onPush { id -> Route.Changes(id, workspace) } },
              onTool = { closeDetails(); tool = it },
              onAgents = { closeDetails(); showsRunning = true },
              onHost = { closeDetails(); onPush { Route.Host(it, env) } },
              onModel = { closeDetails(); control.open = true },
              onUsage = usage,
              onMenu = { details = false; menu = it },
              onLeave = onLeave,
              onClose = ::closeDetails,
            )
          }
        },
        reader = { reading?.let { Reader(it, onClose = { reading = null }) } },
        overlays = { bottom ->
          Column(Modifier.align(Alignment.BottomEnd).padding(bottom = bottom), horizontalAlignment = Alignment.End) {
            if (location == null) ScrollToEndButton(transcript)
            ActionBar(core, Modifier.padding(horizontal = theme.space.gutter, vertical = theme.space.panelGap), only = route.ref)
          }
        },
      ) {
        fork?.let { ReplyFork(route.ref, it, live, { fork = null }, onOpenThread) }
        if (showsRunning) {
          val work by handle.modelSlice { a, b -> a.stop == b.stop && a.running == b.running && a.status == b.status }
          RunningSheet(
            menuStop(work), work.running,
            threadOf = { work -> work.thread?.let { ThreadRef(route.ref.environmentId, it) } },
            warm = warm,
            onOpenThread = { ref ->
              showsRunning = false
              onOpenThread(ref)
            },
            onStop = { handle.act(ThreadAction.Stop(it)) },
            onClose = { showsRunning = false },
            stopAgent = { work ->
              val target = live?.stopTarget(work)
              if (target == null) null else ({
                scope.launch { if (!live.stop(target, UUID.randomUUID().toString())) android.widget.Toast.makeText(context, "Couldn’t confirm stop", android.widget.Toast.LENGTH_SHORT).show() }
                Unit
              })
            },
          )
        }
        val dismiss = { tool = null }
        when (tool) {
          ThreadTool.Handoff -> HandoffSheet(core, route.ref, dismiss) { dismiss(); onOpenThread(it) }
          ThreadTool.Group -> GroupDestination(core, route.ref, dismiss)
          ThreadTool.Share -> AccessDestination(core, dismiss, route.ref, model.header.title)
          ThreadTool.Git -> {
            val store = remember(handle, model.confirmedSession, model.header.worktreePath) {
              val tools = core.tools(route.ref.environmentId)
              try {
                tools.workspace(route.ref.threadId)?.let { core.git(it, model.header.worktreePath) }
              } finally {
                tools.close()
              }
            }
            if (store != null) GitSheet(store, true, dismiss)
            else LaunchedEffect(Unit) {
              android.widget.Toast.makeText(context, "Workspace unavailable", android.widget.Toast.LENGTH_SHORT).show()
              dismiss()
            }
          }
          else -> Unit
        }
        if (visible && location == null && reading == null && !details && !mounted && menu == null &&
          !showsRunning && tool == null && fork == null && !control.open) {
          PresentedMark(handle, fronts)
        }
      }
    }
  }
}

@Composable
internal fun ThreadTools(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  menu: MenuStep?,
  detailsOpen: Boolean,
  progress: () -> Float,
  anchors: HeaderAnchors,
  pull: Modifier,
  onStop: (() -> Unit)?,
  sideChats: @Composable () -> Unit,
  onFiles: () -> Unit,
  onTerminal: (Workspace) -> Unit,
  onChanges: (Workspace) -> Unit,
  onTool: (ThreadTool) -> Unit,
  onAgents: () -> Unit,
  onHost: () -> Unit,
  onModel: () -> Unit,
  onUsage: () -> Unit,
  onMenu: (MenuStep) -> Unit,
  onLeave: () -> Unit,
  onClose: () -> Unit,
) {
  val header = model.header
  val inside = header.family.parent != null
  val choices = if (inside) null else core.choices(ref)
  fun perform(command: ThreadCommand) {
    val id = core.perform(ref, command, choices)
    onClose()
    if (id != null && command.leavesTheThread && core.actions.value.of(id)?.phase !is ActionPhase.Failed) onLeave()
  }
  if (menu == null) {
    ThreadDetailsPanel(core, ref, model, onFiles, onChanges, onClose, onTerminal,
      open = detailsOpen, progress = progress, sideChats = sideChats,
      anchorBottom = anchors.title, pull = pull, canStop = onStop != null,
      onGroup = { onTool(ThreadTool.Group) },
      onHandoff = { onTool(ThreadTool.Handoff) },
      onShare = { onTool(ThreadTool.Share) },
      onGit = { onTool(ThreadTool.Git) },
      onFork = { onTool(ThreadTool.Fork) },
      onAgents = onAgents, onHost = onHost, onModel = onModel, onUsage = onUsage,
    ) {
      if (choices != null) {
        val wake = choices.lead == ThreadCommand.Wake
        val confirm = choices.leadStakes.isNotEmpty()
        Row(Modifier.fillMaxWidth()) {
          FooterCell(if (wake) "Unsnooze" else "Snooze…", wake || choices.snooze && choices.snoozeBlock == null) {
            if (wake) perform(ThreadCommand.Wake) else onMenu(MenuStep.Snooze)
          }
          FooterDivider()
          FooterCell(if (choices.lead == ThreadCommand.Unsettle) "Reopen" else "Settle" + if (confirm) "…" else "", !wake && choices.leadBlock == null) {
            if (confirm) onMenu(MenuStep.ConfirmLead) else perform(choices.lead)
          }
          FooterDivider()
          FooterCell(if (choices.pin == ThreadCommand.Pin) "Pin" else "Unpin") { perform(choices.pin) }
        }
      }
    }
    return
  }
  val tools = visibleTools(core, ref, model.confirmedSession).tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless {
    header.workspace == ThreadWorkspace.WorktreeComing || header.workspace == ThreadWorkspace.WorktreeMissing
  }
  val context = LocalContext.current
  var finish by remember { mutableStateOf<(() -> Unit)?>(null) }
  fun afterClose(action: () -> Unit) {
    if (finish == null) finish = action
  }
  if (menu == MenuStep.Choose) {
    AnchoredMenu(276.dp, 20.dp, { afterClose(onClose) }, anchorBottom = anchors.actions,
      open = finish == null, onClosed = { finish?.invoke() }) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(header.title, Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f).padding(start = 8.dp), maxLines = 2)
        IconButton(Glyphs.Copy, "Copy title", { afterClose { copyToClipboard(context, header.title); onClose() } })
      }
      if (onStop != null) {
        dev.deepu.fast.app.ui.FastMenuItem("Stop", leading = { Icon(Glyphs.Stop, Fast.colors.dangerForeground, 18.dp) }) {
          afterClose { onStop(); onClose() }
        }
      }
      ThreadChoicesMenu(choices, { afterClose { perform(it) } }, { afterClose { onMenu(it) } }, ::afterClose,
        changes = !inside, onGroup = { onTool(ThreadTool.Group) }, onHandoff = { onTool(ThreadTool.Handoff) },
        onFiles = onFiles, changesAvailable = workspace != null,
        onChanges = {
          if (workspace != null && tools.workspace(ref.threadId) == workspace) onChanges(workspace) else onClose()
        })
    }
    return
  }
  RowMenu(header.title, header.title, choices, ::perform, onClose, first = menu, changes = !inside)
}

@Composable
internal fun RowScope.FooterCell(label: String, enabled: Boolean = true, onClick: () -> Unit) {
  val icon = when (label) {
    "Pin" -> Glyphs.Pin
    "Unpin" -> UnpinGlyph
    "Unsnooze", "Snooze", "Snooze…" -> Glyphs.Clock
    "Reopen" -> Glyphs.ArrowBackUp
    else -> Glyphs.Check
  }
  val tint = when {
    !enabled -> Fast.colors.foregroundTertiary
    label == "Unpin" -> Fast.colors.primaryText
    else -> Fast.colors.foreground
  }
  Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(PanelShape(19.dp))
    .fastClickable(FastPressFeedback.Split, enabled, onClick),
    Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
    Icon(icon, tint, 19.dp)
    Txt(label, Fast.type.footnoteMedium.copy(fontSize = 14.sp), tint, maxLines = 1)
  }
}

private val ThreadCommand.leavesTheThread: Boolean
  get() =
    when (this) {
      ThreadCommand.Settle, is ThreadCommand.Snooze, ThreadCommand.MarkUnread, ThreadCommand.Archive, ThreadCommand.Delete -> true
      else -> false
    }

@Composable
private fun authorLine(core: T3Core, here: EnvironmentId, author: MessageAuthor): AuthorLine =
  when (author) {
    is MessageAuthor.Guest -> AuthorLine(Words.guest(author.name), null)
    MessageAuthor.Automation -> AuthorLine("Automation", null)
    MessageAuthor.T3Code -> AuthorLine("Sent by T3 Code", null)
    is MessageAuthor.Agent -> {
      val environment = author.environment ?: here
      val ref = author.thread?.let { ThreadRef(environment, it) }
      val listed by remember(core, ref) { core.threads.map { ref?.let(core::threadTitle) }.distinctUntilChanged() }.collectAsStateWithLifecycle(ref?.let(core::threadTitle))
      val paired by remember(core, environment) { core.environments.map { all -> all.any { it.id == environment } }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(core.environments.value.any { it.id == environment })
      AuthorLine(Words.agent(listed?.ifBlank { null } ?: author.title), ref.takeIf { paired })
    }
  }

/** What the thread says about being in step with its host. With a conversation on screen it says so only once catching up takes long enough to matter. */
@Composable
internal fun statusWords(status: ThreadStatus, hasContent: Boolean): String? {
  val catchesUp = hasContent && status in CATCHING_UP
  var isLate by remember(catchesUp) { mutableStateOf(false) }
  if (catchesUp) {
    LaunchedEffect(Unit) {
      delay(CATCHES_UP_SILENTLY_MS)
      isLate = true
    }
  }
  return if (catchesUp && !isLate) null else Words.status(status)
}

private val CATCHING_UP = setOf(ThreadStatus.Opening, ThreadStatus.Syncing, ThreadStatus.Recovering, ThreadStatus.Retrying)

internal const val CATCHES_UP_SILENTLY_MS = 1_500L

@Composable
private fun ThreadEmpty(status: ThreadStatus, isLoaded: Boolean, modifier: Modifier) {
  when (status) {
    ThreadStatus.Opening, ThreadStatus.Syncing, ThreadStatus.Retrying, ThreadStatus.Recovering ->
      SteppedShimmer("Loading messages", Fast.type.bodyMedium, modifier)
    ThreadStatus.Current, ThreadStatus.Paused, ThreadStatus.Offline ->
      if (isLoaded) EmptyState("No conversation yet", "Ask the agent to inspect the repo, run a command, or continue the active thread.", modifier)
      else EmptyState("Messages not cached", "Reconnect this environment to load the conversation.", modifier)
    ThreadStatus.Deleted, ThreadStatus.Forbidden, ThreadStatus.Failed, ThreadStatus.Unpaired ->
      EmptyState(Words.status(status).orEmpty(), "Go back to the thread list.", modifier)
  }
}

@Composable
private fun ScrollToEndButton(handle: TranscriptHandle) {
  if (!handle.atEnd) {
    val theme = Fast.theme
    Pressable(
      onClick = handle::scrollToEnd,
      label = "Scroll to latest",
      modifier =
        Modifier
          .padding(end = theme.space.gutter)
          .size(theme.size.touch)
          .clip(CircleShape)
          .glassSurface(GlassStyle.Control, 50.dp),
    ) {
      Icon(Glyphs.ChevronDown, theme.colors.icon, theme.size.icon)
    }
  }
}

@Composable
private fun BottomPanels(
  requests: List<RequestCard>,
  status: ThreadStatus,
  operations: List<OperationModel>,
  queue: QueueModel,
  composer: ComposerModel,
  stop: StopControl?,
  running: List<RunningWork>,
  forceStop: ForceStopOffer,
  handle: ThreadHandle,
  field: TextFieldState,
  claims: IntState,
  transcript: TranscriptHandle,
  modelName: String?,
  control: LiveModelControl,
  onUsage: () -> Unit,
  onClear: (() -> Unit)?,
  promptSource: PromptSuggestionSource?,
  onShowRunning: () -> Unit,
  onSide: (() -> Unit)?,
  attachments: Boolean,
  family: ThreadFamily,
  core: T3Core,
  warm: WarmHandles,
  author: @Composable (MessageAuthor) -> AuthorLine,
  onOpenThread: (ThreadRef) -> Unit,
  setup: (@Composable (maxHeight: Dp, modifier: Modifier) -> Unit)?,
) {
  countComposition("BottomPanels")
  val theme = Fast.theme
  var selected by rememberSaveable { mutableStateOf<String?>(null) }
  val card = requests.shown(selected?.let(::RuntimeRequestId))
  SideEffect { if (card != null && card.answerable) selected = card.request.value }
  val cardStates = rememberPendingCardStates(requests, card, status == ThreadStatus.Current)
  val asking = family.asking
  val inline = rememberInlineApproval(core, handle.ref, asking, wanted = card == null)
  val answered by core.childAnswers.collectAsStateWithLifecycle()
  val outcomes = answered.filter { it.parent == handle.ref && it.needsSaying && it.operation.id != inline?.card?.operation?.id }
  val maxPanel = (LocalConfiguration.current.screenHeightDp * if (card is QuestionCard) theme.size.questionPanelMaxHeightFraction else theme.size.panelMaxHeightFraction).dp
  Column(
    Modifier
      .fillMaxWidth()
      .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
  ) {
    setup?.invoke(
      if (card != null || inline != null) maxPanel * theme.size.panelOperationsMaxShare else maxPanel,
      Modifier.padding(horizontal = theme.space.gutter).padding(top = theme.space.panelGap),
    )
    val boxWidth = Modifier.align(Alignment.CenterHorizontally).widthIn(max = theme.size.readableMaxWidth + theme.space.composerBandH * 2).fillMaxWidth().padding(horizontal = theme.space.composerBandH)
    Box(boxWidth) { BackgroundWork(stop?.takeIf { it.leftBehind }, running, onStop = { handle.act(ThreadAction.Stop(it)) }, onOpen = onShowRunning, Modifier.padding(top = theme.space.composerBandTop)) }
    StopNote(stop, forceStop, boxWidth.padding(top = theme.space.composerBandTop).padding(start = theme.space.unit * 3))
    val editing by remember(handle) { handle.editing.map { it?.withoutWords() }.distinctUntilChanged() }.collectAsStateWithLifecycle(handle.editing.value?.withoutWords())
    val focus = remember { FocusRequester() }
    var focusNow by remember { mutableStateOf<RunId?>(null) }
    val queued = queue.messages.isNotEmpty() || queue.resume != null
    val returned by handle.returnedAnswers.collectAsStateWithLifecycle()
    var submitted by remember(handle) { mutableStateOf<OperationId?>(null) }
    LaunchedEffect(submitted, returned) {
      val id = submitted ?: return@LaunchedEffect
      val text = returned[id] ?: return@LaunchedEffect
      if (field.text.isEmpty()) {
        field.setTextAndPlaceCursorAtEnd(text)
        handle.dismissAnswer(id)
      }
      submitted = null
    }
    val hasOperations = operations.isNotEmpty() || outcomes.isNotEmpty() || returned.isNotEmpty()
    if (card != null || hasOperations || queued || asking.isNotEmpty()) {
      val hasCard = card != null || inline != null
      val hasLists = asking.isNotEmpty() || queued || hasOperations
      val screen = LocalConfiguration.current
      val split = hasCard && hasLists && screen.screenWidthDp > screen.screenHeightDp && screen.screenWidthDp.dp >= theme.size.readableMaxWidth
      val sharedMax = if (split) maxPanel else maxPanel * theme.size.panelOperationsMaxShare
      val listsMax = if (hasCard && !split) maxPanel * theme.size.panelListsMaxShare else maxPanel
      val lists: @Composable () -> Unit = {
        if (hasLists) {
          Column(Modifier.heightIn(max = listsMax).glassSurface(GlassStyle.Panel, 24.dp).clip(RoundedCornerShape(24.dp)).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(theme.space.panelGap)) {
            if (asking.isNotEmpty()) AskingChildren(asking, sharedMax, warm, onOpenThread)
            if (queued) {
              QueueView(
                queue,
                listMaxHeight = if (hasCard || hasOperations) sharedMax else maxPanel,
                author = author,
                actions =
                  QueueActions(
                    onResume = { handle.act(ThreadAction.ResumeQueue(queue)) },
                    onEdit = if (editing != null) null else { message ->
                      handle.revise(message.rewrite())
                      focusNow = message.run
                    },
                    onSendNow = { message -> handle.act(ThreadAction.SendQueued(queue, message)) },
                    onRemove = { message -> handle.act(ThreadAction.CancelQueued(message)) },
                    onMove = { message, before ->
                      handle.act(ThreadAction.MoveQueued(message, before))
                      status == ThreadStatus.Current
                    },
                    onRetry = handle::retry,
                    onDiscard = handle::discard,
                  ),
              )
            }
            if (hasOperations) {
              Column(
                Modifier
                  .heightIn(max = if (hasCard) sharedMax else maxPanel)
                  .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(theme.space.panelGap),
              ) {
                for ((id, text) in returned) key("answer", id) {
                  RecoveryLine("Saved answer", text, { handle.dismissAnswer(id) }) {
                    field.setTextAndPlaceCursorAtEnd(listOf(text, field.text.toString()).filter { it.isNotEmpty() }.joinToString("\n\n"))
                    handle.dismissAnswer(id)
                  }
                }
                for (operation in operations) {
                  key(operation.id) {
                    val late = operation.decision as? DecisionSummary.EditQueued
                    if (late == null || !operation.canDiscard) OperationLine(operation, handle::retry, handle::discard)
                    else {
                      RecoveryLine(Words.phase(operation), late.text, { handle.discard(operation) }, if (editing != null) null else {
                        { if (handle.recoverEdit(operation)) focusNow = late.run }
                      })
                    }
                  }
                }
                for (answer in outcomes) key(answer.operation.id) { ChildAnswerLine(answer, core::retryAnswer, core::dismissAnswer) }
              }
            }
          }
        }
      }
      val cards: @Composable ColumnScope.() -> Unit = {
        if (card != null) {
          PinnedRequest(requests, card, cardStates, if (asking.isEmpty()) null else Words.FROM_THIS_THREAD, status, handle, composer) {
            selected = it.request.value
          }
        } else if (inline != null) {
          key(inline.card.key) {
            Column(Modifier.weight(1f, false).glassSurface(GlassStyle.Panel, 24.dp).clip(RoundedCornerShape(24.dp)).padding(10.dp)) {
              Txt(Words.approvalFrom(inline.child), Fast.type.labelMedium, Fast.colors.foregroundMuted)
              ApprovalBody(inline.card, inline.status, false, inline.requests::respond, inline.requests::retry, inline.requests::discard)
            }
          }
        }
      }
      val placeCards = remember {
        movableContentOf<ColumnScope, @Composable ColumnScope.() -> Unit> { column, content -> column.content() }
      }
      val panels = Modifier.weight(1f, fill = false).heightIn(max = maxPanel)
        .padding(horizontal = 12.dp).padding(top = 6.dp)
      val gap = Arrangement.spacedBy(theme.space.panelGap)
      if (split) {
        Row(panels.fillMaxWidth(), horizontalArrangement = gap) {
          Box(Modifier.weight(1f)) { lists() }
          Column(Modifier.weight(2f), verticalArrangement = gap) { placeCards(this, cards) }
        }
      } else {
        Column(panels, verticalArrangement = gap) {
          lists()
          placeCards(this, cards)
        }
      }
    }
    val images by handle.images.collectAsStateWithLifecycle()
    val pick = rememberAttachmentPicker(core, handle.ref.environmentId, handle.ref.threadId.value, images.room,
      images.stored != dev.deepu.fast.core.attach.StoredRead.Reading, handle::attach)
    val followUp by core.followUp.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var redirecting by remember(handle) { mutableStateOf(false) }
    val approval = card as? ApprovalCard
    if (family.takesMessages && editing == null) Suggestions(field, {
      val current by handle.modelSlice { a, b -> a.header == b.header && a.confirmedSession === b.confirmedSession }
      val header = current.header
      remember(handle, current.confirmedSession, header) {
        val tools = core.tools(handle.ref.environmentId)
        try {
          tools.workspace(handle.ref.threadId)?.let { core.commandSource(it, header.selection?.instanceId ?: header.providerInstanceId.orEmpty()) }
        } finally {
          tools.close()
        }
      }
    }, { control.open = true }, onSide, clear = onClear, usage = onUsage,
      pulls = { ProjectPulls(core, handle.ref) })
    val suggestions = remember(promptSource, handle) { promptSource?.composer(scope, handle.ref.threadId) }
    Composer(
      text = field,
      claims = claims,
      composer = composer,
      offer = composer.offerFor(followUp),
      suggestions = suggestions.takeIf { status == ThreadStatus.Current && card == null && stop == null && !queued },
      draftEmpty = { !pick.preparing && field.text.isEmpty() && handle.images.value == HeldImages.NONE && handle.editing.value == null },
      sendSuggestion = { text ->
        val sent = handle.send(text, composer, offer = SendOffer.Send, keepsDraft = true)
        if (sent != null) transcript.followNextAppend()
        sent != null
      },
      redirecting = redirecting,
      approvalKey = approval?.key,
      feedback = composer.offer == SendOffer.Redirect && approval?.takesFeedback == true,
      onSend = send@{ offer ->
        if (pick.preparing || handle.images.value.preparing > 0 || handle.images.value.images != images.images) return@send
        val text = field.text.toString()
        val question = composer.answers
        if (offer == SendOffer.Answer && question != null) {
          question.inWords(text)?.let { answers ->
            handle.answerFromBox(ThreadAction.Answer(question, answers), text)?.let {
              submitted = it
              field.clearText()
            }
          }
        } else if (offer == SendOffer.Redirect) {
          if (approval != null && !redirecting) {
            val version = claims.intValue
            val photos = images.images
            fun unchanged() = claims.intValue == version && field.text.contentEquals(text)
            redirecting = true
            scope.launch {
              try {
                if (handle.redirect(text, composer, approval, photos, ::unchanged) && unchanged()) {
                  field.clearText()
                  if (!approval.takesFeedback) transcript.followNextAppend()
                }
              } finally {
                redirecting = false
              }
            }
          }
        } else {
          transcript.followNextAppend()
          val suggested = suggestions?.suggestion?.value
          handle.send(text, composer, images.images, offer)?.let {
            if (suggested != null) suggestions.sentOverSuggestion(suggested.runId)
            field.clearText()
          }
        }
      },
      modelName = modelName,
      liveModel = control,
      images = if (pick.preparing && images.preparing == 0) images.copy(preparing = 1) else images,
      onAttach = pick.open.takeIf { attachments && composer.offer != SendOffer.Unavailable },
      onRemoveImage = handle::detach,
      onRetryImages = handle::retryImages,
      takesImages = attachments,
      takesMessages = family.takesMessages,
      rewrite = rememberQueuedRewrite(editing, queue, status, control, composer, composer.messageOffer(followUp), transcript),
      focus = focus,
    )
    LaunchedEffect(focusNow, editing?.run) {
      if (focusNow != null && focusNow == editing?.run) {
        focus.requestFocus()
        focusNow = null
      }
    }
  }
}

private fun QueuedEdit.withoutWords() = copy(text = "")

@Composable
private fun rememberQueuedRewrite(editing: QueuedEdit?, queue: QueueModel, status: ThreadStatus, control: LiveModelControl, composer: ComposerModel, offer: SendOffer, transcript: TranscriptHandle): QueuedRewrite? {
  val run = editing?.run ?: return null
  val handle = control.handle
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  var saving by remember(run) { mutableStateOf(false) }
  var selected by rememberSaveable(run.value, stateSaver = queuedModelSaver) { mutableStateOf<ModelPick?>(null) }
  val text = remember(handle, run) { TextFieldState(handle.editing.value?.takeIf { it.run == run }?.text.orEmpty()) }
  LaunchedEffect(handle, run) {
    snapshotFlow { text.text.toString() }.collect { words -> handle.editing.value?.takeIf { it.run == run && it.text != words }?.let { handle.revise(it.copy(text = words)) } }
  }
  val message = queue.messages.firstOrNull { it.run == run }
  val taken = message == null && status == ThreadStatus.Current
  val current = handle.model.value.settings().model
  val original = remember(run, message?.model, current) {
    val name = message?.model
    if (name == null || name == current?.model) current else {
      val providers = control.core.facts.value[handle.ref.environmentId]?.providers.orEmpty()
      providers.singleOrNull { it.modelFor(name) != null }?.let { ModelPick(it.instanceId, name) }
    }
  }
  return QueuedRewrite(
    text,
    messageId = message?.messageId,
    images = message?.images.orEmpty().filter { it.id !in editing.dropped },
    taken = taken,
    offer = offer,
    unavailable = when (status) {
      ThreadStatus.Current -> null
      ThreadStatus.Offline, ThreadStatus.Retrying -> "Offline. Reconnect to save this edit."
      else -> "Wait for the queue to reconnect before saving."
    },
    onDropImage = { id -> if (!saving) handle.revise(editing.copy(text = text.text.toString(), dropped = editing.dropped + id)) },
    onSave = {
      if (message != null && !saving && message.canEdit && !message.isLeaving && handle.editing.value?.run == run) {
        val edit = QueuedEdit(run, text.text.toString(), editing.dropped)
        val pick = selected
        if (pick != null) {
          val snapshot = handle.model.value
          val live = snapshot.confirmedSession?.let { control.core.conversation(handle.ref, it) }
          saving = true
          scope.launch {
            try {
              val valid = snapshot.status == ThreadStatus.Current && message in snapshot.queue.messages && message.operation == null
              if (valid && live?.send(message.modelEdit(handle.ref, edit, pick)) == true) {
                if (handle.editing.value?.run == run) handle.revise(null)
              } else android.widget.Toast.makeText(context, "Couldn’t save the queued model. Check the queue and try again.", android.widget.Toast.LENGTH_SHORT).show()
            } finally {
              saving = false
            }
          }
        } else if (edit == QueuedEdit(run, message.text)) handle.revise(null)
        else {
          handle.revise(edit)
          handle.act(ThreadAction.EditQueued(message, edit))
        }
      }
    },
    onSend = {
      transcript.followNextAppend()
      if (handle.send(text.text.toString(), composer, offer = offer, keepsDraft = true) != null) handle.revise(null)
    },
    onClose = { handle.revise(null) },
    model = selected ?: original,
    onPick = if (message == null || message.operation != null) null else { pick -> selected = pick.takeUnless { it == original } },
    saving = saving,
  )
}

private fun QuestionCard.inWords(text: String): Map<String, AnswerValue>? {
  val prompt = prompts.singleOrNull() ?: return null
  return QuestionAnswers.build(prompts, mapOf(prompt.id to QuestionAnswers.setCustom(prompt, QuestionDraft(emptyList(), null), text.trim())))
}

private class InlineApproval(val child: AskingChild, val requests: ChildRequests, val card: ApprovalCard, val status: ThreadStatus)

@Composable
private fun rememberInlineApproval(core: T3Core, parent: ThreadRef, asking: List<AskingChild>, wanted: Boolean): InlineApproval? {
  val child = rememberApprovingChild(asking)
  if (child == null || !wanted) return null
  return key(child.ref) { childApproval(core, parent, child) }
}

@Composable
private fun rememberApprovingChild(asking: List<AskingChild>): AskingChild? {
  var held by rememberSaveable { mutableStateOf<String?>(null) }
  val approvals = asking.filter { it.ask == ChildAsk.Approval }
  val shown = approvals.firstOrNull { it.ref.threadId.value == held } ?: approvals.firstOrNull()
  SideEffect { if (shown != null) held = shown.ref.threadId.value }
  return shown
}

@Composable
private fun childApproval(core: T3Core, parent: ThreadRef, child: AskingChild): InlineApproval? {
  val requests = remember(core) { LeasedRequests(core.childRequests(parent, child)) }.requests ?: return null
  val model by remember(requests) { requests.model.distinctUntilChanged { a, b -> a.requests === b.requests && a.status == b.status } }.collectAsStateWithLifecycle(requests.model.value)
  var selected by rememberSaveable { mutableStateOf<String?>(null) }
  val card = model.requests.filterIsInstance<ApprovalCard>().shown(selected?.let(::RuntimeRequestId)) as ApprovalCard?
  SideEffect { if (card != null && card.answerable) selected = card.request.value }
  return card?.let { InlineApproval(child, requests, it, model.status) }
}

private class LeasedRequests(val requests: ChildRequests?) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() = close()

  override fun onAbandoned() = close()

  private fun close() {
    requests?.close()
  }
}

@Composable
internal fun rememberPendingCardStates(requests: List<RequestCard>, shown: RequestCard?, requestsAreLive: Boolean): SaveableStateHolder {
  val holder = rememberSaveableStateHolder()
  val held = rememberSaveable(saver = requestByKeySaver) { mutableMapOf() }
  SideEffect {
    if (shown != null) held[shown.key] = shown.request.value
    if (!requestsAreLive) return@SideEffect
    val gone = held.filter { (key, request) -> requests.none { it.key == key || (it is WaitingCard && it.request.value == request) } }.keys
    for (key in gone) {
      holder.removeState(key)
      held -= key
    }
  }
  return holder
}

private val requestByKeySaver =
  listSaver<MutableMap<String, String>, String>({ it.flatMap { (key, request) -> listOf(key, request) } }, { it.chunked(2).associateTo(mutableMapOf()) { (key, request) -> key to request } })

@Composable
internal fun CardStepper(requests: List<RequestCard>, shown: RequestCard, onSelect: (RequestCard) -> Unit) {
  val theme = Fast.theme
  val at = requests.indexOf(shown)
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
    IconButton(Glyphs.ChevronLeft, "Previous request", onClick = { requests.getOrNull(at - 1)?.let(onSelect) }, tint = theme.colors.icon, enabled = at > 0)
    Txt("${at + 1} of ${requests.size}", theme.type.label, theme.colors.foregroundMuted, maxLines = 1)
    IconButton(Glyphs.ChevronRight, "Next request", onClick = { requests.getOrNull(at + 1)?.let(onSelect) }, tint = theme.colors.icon, enabled = at < requests.lastIndex)
  }
}

@Composable
internal fun RequestCardView(card: RequestCard, status: ThreadStatus, owner: String?, handle: ThreadHandle, composer: ComposerModel?) {
  when (card) {
    is ApprovalCard ->
      ApprovalCardView(
        card,
        owner,
        status,
        onRespond = { choice, feedback -> handle.act(ThreadAction.Respond(choice, feedback)) },
        onRetry = handle::retry,
        onDiscard = handle::discard,
        boxRedirects = composer?.redirects.orEmpty().any { it.key == card.key },
      )
    is QuestionCard -> {
      QuestionCardView(
        card,
        owner,
        status,
        onSubmit = { answers -> handle.act(ThreadAction.Answer(card, answers)) },
        onDismiss = { handle.act(ThreadAction.Dismiss(card)) },
        onRetry = handle::retry,
        onDiscard = handle::discard,
        boxAnswers = composer?.answers?.key == card.key,
      )
    }
    is WaitingCard -> WaitingCardView(card, owner, onRetry = handle::retry, onDiscard = handle::discard)
  }
}

@Composable
private fun StreamingHaptics(handle: ThreadHandle) {
  val view = LocalView.current
  val owner = LocalLifecycleOwner.current
  LaunchedEffect(handle, view, owner) {
    owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      var previous = 0
      var lastPulse = 0L
      handle.model.collect { model ->
        val message = model.rows.lastOrNull() as? AssistantMessageRow
        val length = if (message?.streaming == true) message.text.length else 0
        val now = android.os.SystemClock.uptimeMillis()
        if (previous > 0 && length > previous && now - lastPulse >= 100 && view.hasWindowFocus()) {
          view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
          lastPulse = now
        }
        previous = length
      }
    }
  }
}
