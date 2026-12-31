package dev.deepu.fast.app.thread

import dev.deepu.fast.app.commands.Suggestions
import dev.deepu.fast.core.commands.commandSource
import dev.deepu.fast.app.sidechat.*
import dev.deepu.fast.core.sidechat.conversation
import dev.deepu.fast.app.speech.reader
import dev.deepu.fast.app.speech.ReadAloudControl
import dev.deepu.fast.app.groups.GroupDestination
import dev.deepu.fast.app.handoff.HandoffSheet
import dev.deepu.fast.app.settings.AccessDestination
import dev.deepu.fast.app.git.GitSheet
import dev.deepu.fast.core.git.git
import dev.deepu.fast.app.nav.ThreadAnchor
import java.util.UUID
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.ActionBar
import dev.deepu.fast.app.actions.ForceStopOffer
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.actions.forceStopOffer
import dev.deepu.fast.app.actions.leadLabel
import dev.deepu.fast.app.details.ThreadDetailsPanel
import dev.deepu.fast.app.details.forDisplay
import dev.deepu.fast.app.details.visibleTools
import dev.deepu.fast.app.files.LocalFileLinks
import dev.deepu.fast.app.files.rememberThreadFiles
import dev.deepu.fast.app.images.LocalImageHost
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.images.rememberImagePicker
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.picker.rememberLiveModelControl
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ApprovalCardView
import dev.deepu.fast.app.ui.AskingChildren
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.ChildAnswerLine
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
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
import dev.deepu.fast.app.ui.RunCapsule
import dev.deepu.fast.app.ui.RunningSheet
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.StopNote
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.WaitingCardView
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.app.ui.appBarTop
import dev.deepu.fast.app.ui.countComposition
import dev.deepu.fast.app.ui.opensThread
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.persist.OperationId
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
import dev.deepu.fast.core.present.mayHaveLanded
import dev.deepu.fast.core.present.shown
import dev.deepu.fast.core.runtime.ChildRequests
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
  onSideChat: (ThreadRef, String) -> Unit = { ref, question -> core.addToDraft(ref, question); onOpenThread(ref) },
) {
  val open = remember(route.id) { OpenThread(warm.take(route.ref) ?: core.thread(route.ref), TextFieldState()) }
  val handle = open.handle
  val field = open.field
  val model by handle.model.collectAsState()
  val expanded = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val foldToggled = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val transcript = rememberTranscriptHandle()
  val location = route.anchor?.let { locate(it, handle, transcript, foldToggled, expanded, onAnchorConsumed) }
  if (location == null) LaunchedEffect(handle) { snapshotFlow { foldToggled.value }.collect(handle::folds) }
  LaunchedEffect(handle) { snapshotFlow { field.text.toString() }.collect(handle::edit) }
  LaunchedEffect(handle) { handle.unclaimed.collect { open.claim() } }
  var reading by remember(handle) { mutableStateOf<Reading?>(null) }
  var menu by remember(handle) { mutableStateOf<MenuStep?>(null) }
  var details by remember(handle) { mutableStateOf(false) }
  var showsRunning by remember(handle) { mutableStateOf(false) }
  var tool by remember(handle) { mutableStateOf<ThreadTool?>(null) }
  val scope = rememberCoroutineScope()
  val live = remember(core, handle, model.confirmedSession) { model.confirmedSession?.let { core.conversation(route.ref, it) } }
  val env = route.ref.environmentId
  val facts by remember(core, env) { core.facts.map { it[env] }.distinctUntilChanged() }
    .collectAsState(core.facts.value[env])
  val supported = facts?.confirmedSession === model.confirmedSession && facts?.abilities?.sideChats == true
  val onSide: (() -> Unit)? = if (model.header.canStartSideChat(live != null, supported)) ({ tool = ThreadTool.Side }) else null
  val speaker = reader(core, route.ref, model.confirmedSession)
  val actions =
    remember(handle, speaker) {
      TranscriptActions(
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
        covered = { reading != null },
        afterReply = { row ->
          ReadAloudControl(row.messageId, row.text.toString(), speaker)
        },
        citations = { text ->
          Citations(text) { citation -> onPush { Route.Thread(it, citation.thread, ThreadAnchor.Message(citation.messageId)) } }
        },
      )
    }
  val theme = Fast.theme
  val context = LocalContext.current
  val is24Hour = remember(context, fronts.intValue) { android.text.format.DateFormat.is24HourFormat(context) }
  val files = rememberThreadFiles(core, route.ref, model.header, onPush)
  CompositionLocalProvider(LocalIs24Hour provides is24Hour, LocalImageHost provides route.ref.environmentId, LocalFileLinks provides files.openLink) {
    ProvideTicker(if (model.stop == null) theme.motion.relativeTimeTickMs else theme.motion.timerTickMs) {
      Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(theme.colors.screen)) {
          Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
              ThreadHeaderBar(
                model.header, model.status, hasContent = model.rows.isNotEmpty(),
                onBack = onBack,
                onDetails = { details = true },
                onActions = { menu = MenuStep.Choose },
                onGit = { tool = ThreadTool.Git },
              )
              ConversationBar(core, route.ref, model, live, onSide, tool, { tool = it }, onOpenThread, onSideChat)
              Box(Modifier.weight(1f).fillMaxWidth()) {
                if (model.rows.isEmpty()) ThreadEmpty(model.status, isLoaded = model.header.isLoaded, Modifier.align(Alignment.Center))
                val visible = location?.frozen ?: model
                Transcript(
                  visible.rows, visible.older, expanded.value, actions, transcript, Modifier.fillMaxSize(),
                  core = core, isCurrent = visible.status == ThreadStatus.Current, locating = location != null, target = location?.target,
                )
                if (location == null) ScrollToEndButton(transcript, Modifier.align(Alignment.BottomCenter))
                else LocationNotice(location, model.older != OlderHistory.None, Modifier.align(Alignment.TopCenter).padding(theme.space.gutter), onAnchorConsumed)
                ActionBar(core, Modifier.align(Alignment.BottomCenter).padding(horizontal = theme.space.gutter, vertical = theme.space.panelGap), only = route.ref)
              }
            }
            reading?.let { Reader(it, onClose = { reading = null }) }
          }
          if (autoSend != null) InitialMessage(autoSend, onAutoSendConsumed) {
            val ready = handle.model.first { it.composer.offer != SendOffer.Unavailable }
            val offer = ready.composer.messageOffer(core.followUp.value)
            val sent = handle.send(autoSend, ready.composer, offer = offer, keepsDraft = true)
            if (sent != null) transcript.followNextAppend()
            sent
          }
          val stop = model.stop?.takeIf { model.status == ThreadStatus.Current }
          BottomPanels(
            model.requests, model.status, model.operations, model.queue, model.composer, stop, model.running, forceStopOffer(core, route.ref, stop), handle, field, open.claims, transcript,
            modelName = model.header.model,
            onSide = onSide,
            onShowRunning = remember { { showsRunning = true } },
            attachments = facts?.abilities?.attachments == true,
            family = model.header.family,
            core = core,
            warm = warm,
            author = actions.author,
            onOpenThread = onOpenThread,
            setup = model.setup?.let { setup -> { maxHeight, modifier -> SetupCard(core, route.ref, handle, setup, maxHeight, modifier) } },
          )
        }
        if (location == null) PresentedMark(handle, model, fronts)
        if (showsRunning) {
          RunningSheet(
            model.stop?.takeIf { model.status == ThreadStatus.Current }, model.running,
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
        if (details || menu != null) {
          ThreadTools(
            core, route.ref, model, menu,
            onFiles = {
              val header = model.header
              if (header.projectRoot != null || header.worktreePath != null || header.workspace != ThreadWorkspace.Checkout) {
                files.browse()
              } else {
                val tools = core.tools(route.ref.environmentId)
                val workspace = try {
                  tools.takeIf { it.identity === model.confirmedSession }?.workspace(route.ref.threadId)
                } finally {
                  tools.close()
                }
                if (workspace != null) onPush { id -> Route.Files(id, workspace, header.project, header.branch) }
                else files.browse()
              }
            },
            onTerminal = { workspace -> onPush { id -> Route.Terminal(id, workspace, model.header.worktreePath) } },
            onChanges = { workspace -> onPush { id -> Route.Changes(id, workspace) } },
            onTool = { details = false; menu = null; tool = it },
            onMenu = { details = false; menu = it },
            onLeave = onLeave,
            onClose = { details = false; menu = null },
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThreadTools(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  menu: MenuStep?,
  onFiles: () -> Unit,
  onTerminal: (Workspace) -> Unit,
  onChanges: (Workspace) -> Unit,
  onTool: (ThreadTool) -> Unit,
  onMenu: (MenuStep) -> Unit,
  onLeave: () -> Unit,
  onClose: () -> Unit,
) {
  val header = model.header
  val inside = header.family.parent != null
  val choices = remember(core, ref, inside) { if (inside) null else core.choices(ref) }
  fun perform(command: ThreadCommand) {
    val id = core.perform(ref, command, choices)
    onClose()
    if (id != null && command.leavesTheThread && core.actions.value.of(id)?.phase !is ActionPhase.Failed) onLeave()
  }
  if (menu == null) {
    ThreadDetailsPanel(core, ref, model, onFiles, onChanges, onClose, onTerminal,
      onGroup = { onTool(ThreadTool.Group) },
      onHandoff = { onTool(ThreadTool.Handoff) },
      onShare = { onTool(ThreadTool.Share) },
      onGit = { onTool(ThreadTool.Git) },
      onFork = { onTool(ThreadTool.Fork) },
    ) { sheet ->
      if (choices != null) {
        val gap = Arrangement.spacedBy(Fast.space.unit * 2)
        FlowRow(
          Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.cardShape).padding(Fast.space.unit * 2),
          horizontalArrangement = gap,
          verticalArrangement = gap,
        ) {
          if (choices.snooze) {
            FastButton("Snooze…", ButtonTone.Secondary, { sheet.finish { onMenu(MenuStep.Snooze) } }, enabled = choices.snoozeBlock == null)
          }
          val confirm = choices.leadStakes.isNotEmpty()
          FastButton(leadLabel(choices.lead) + if (confirm) "…" else "", ButtonTone.Secondary, {
            sheet.finish { if (confirm) onMenu(MenuStep.ConfirmLead) else perform(choices.lead) }
          }, enabled = choices.leadBlock == null)
          FastButton(if (choices.pin == ThreadCommand.Pin) "Pin" else "Unpin", ButtonTone.Secondary, { sheet.finish { perform(choices.pin) } })
        }
      }
    }
    return
  }
  val tools = visibleTools(core, ref, model.confirmedSession).tools?.takeIf { it.identity === model.confirmedSession }
  val workspace = tools?.workspace(ref.threadId)?.takeUnless {
    header.workspace == ThreadWorkspace.WorktreeComing || header.workspace == ThreadWorkspace.WorktreeMissing
  }
  RowMenu(
    header.title, header.title, choices, ::perform, onClose,
    first = menu,
    onGroup = { onTool(ThreadTool.Group) },
    onHandoff = { onTool(ThreadTool.Handoff) },
    changes = !inside,
    onFiles = { onClose(); onFiles() },
    changesAvailable = workspace != null,
    onChanges = {
      onClose()
      if (workspace != null && tools.workspace(ref.threadId) == workspace) onChanges(workspace)
    },
  )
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
      val listed by remember(core, ref) { core.threads.map { ref?.let(core::threadTitle) }.distinctUntilChanged() }.collectAsState(ref?.let(core::threadTitle))
      val paired by remember(core, environment) { core.environments.map { all -> all.any { it.id == environment } }.distinctUntilChanged() }
        .collectAsState(core.environments.value.any { it.id == environment })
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
private fun ThreadHeaderBar(header: ThreadHeader, status: ThreadStatus, hasContent: Boolean, onBack: () -> Unit, onDetails: () -> Unit, onActions: () -> Unit, onGit: () -> Unit) {
  val theme = Fast.theme
  val unit = theme.space.unit
  val statusLabel = statusWords(status, hasContent)
  val subtitle = remember(header, statusLabel) {
    statusLabel ?: when {
      header.workspace == ThreadWorkspace.WorktreeMissing -> Words.place(header.forDisplay(), null)
      header.family.parent != null -> header.family.parent?.let(Words::parentOf)
      else -> listOfNotNull(header.project, header.forDisplay().branch).joinToString(" · ")
    }
  }
  Row(
    Modifier.fillMaxWidth().background(theme.colors.header)
      .padding(start = unit, end = unit, top = appBarTop(), bottom = theme.size.appBarBottomPad)
      .heightIn(min = theme.size.appBarHeight),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    IconButton(Glyphs.ArrowLeft, "Back", onBack)
    Pressable(
      onDetails,
      Modifier.weight(1f, fill = false).widthIn(min = theme.size.touch).heightIn(min = theme.size.touch).clip(theme.radius.fieldShape),
      label = "Open thread details for ${header.title}",
    ) {
      Column(Modifier.padding(horizontal = unit * 2), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(unit)) {
          Txt(header.title, theme.type.titleBold, theme.colors.headerForeground, Modifier.weight(1f, fill = false), maxLines = 1)
          Icon(Glyphs.ChevronDown, theme.colors.icon, theme.size.iconSmall)
        }
        if (!subtitle.isNullOrBlank()) {
          val color = when {
            statusLabel == null || status == ThreadStatus.Offline || status == ThreadStatus.Paused -> theme.colors.foregroundMuted
            status in CATCHING_UP -> theme.colors.primaryText
            else -> theme.colors.dangerForeground
          }
          Txt(subtitle, theme.type.label, color, maxLines = 1)
        }
      }
    }
    if (header.branch != null || header.worktreePath != null) IconButton(Glyphs.PullRequest, "Git branches", onGit)
    IconButton(Glyphs.Dots, "Thread actions", onActions)
  }
}

@Composable
private fun ScrollToEndButton(handle: TranscriptHandle, modifier: Modifier) {
  if (!handle.atEnd) {
    val theme = Fast.theme
    Pressable(
      onClick = handle::scrollToEnd,
      label = "Scroll to latest",
      modifier =
        modifier
          .padding(bottom = theme.space.panelGap)
          .size(theme.size.scrollButton)
          .clip(CircleShape)
          .background(theme.colors.floatingFill, CircleShape)
          .border(theme.size.hairline, theme.colors.border, CircleShape),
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
  val answered by core.childAnswers.collectAsState()
  val outcomes = answered.filter { it.parent == handle.ref && it.needsSaying && it.operation.id != inline?.card?.operation?.id }
  val maxPanel = (LocalConfiguration.current.screenHeightDp * if (card is QuestionCard) theme.size.questionPanelMaxHeightFraction else theme.size.panelMaxHeightFraction).dp
  Column(
    Modifier
      .fillMaxWidth()
      .background(theme.colors.composerPanel)
      .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
  ) {
    setup?.invoke(
      if (card != null || inline != null) maxPanel * theme.size.panelOperationsMaxShare else maxPanel,
      Modifier.padding(horizontal = theme.space.gutter).padding(top = theme.space.panelGap),
    )
    val boxWidth = Modifier.align(Alignment.CenterHorizontally).widthIn(max = theme.size.readableMaxWidth + theme.space.composerBandH * 2).fillMaxWidth().padding(horizontal = theme.space.composerBandH)
    Box(boxWidth) { RunCapsule(stop, running, waitsForUser = card?.answerable == true, onStop = { handle.act(ThreadAction.Stop(it)) }, onOpen = onShowRunning, Modifier.padding(top = theme.space.composerBandTop)) }
    StopNote(stop, forceStop, boxWidth.padding(top = theme.space.composerBandTop).padding(start = theme.space.unit * 3))
    val editing by remember(handle) { handle.editing.map { it?.withoutWords() }.distinctUntilChanged() }.collectAsState(handle.editing.value?.withoutWords())
    val focus = remember { FocusRequester() }
    var focusNow by remember { mutableStateOf<RunId?>(null) }
    val queued = queue.messages.isNotEmpty() || queue.resume != null
    val returned by handle.returnedAnswers.collectAsState()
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
          Column(Modifier.heightIn(max = listsMax).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(theme.space.panelGap)) {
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
          if (requests.size > 1) CardStepper(requests, card, onSelect = { selected = it.request.value })
          key(card.key) {
            cardStates.SaveableStateProvider(card.key) {
              Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { RequestCardView(card, status, owner = if (asking.isEmpty()) null else Words.FROM_THIS_THREAD, handle, composer) }
            }
          }
        } else if (inline != null) {
          key(inline.card.key) {
            Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
              ApprovalCardView(inline.card, Words.approvalFrom(inline.child), inline.status, inline.requests::respond, inline.requests::retry, inline.requests::discard)
            }
          }
        }
      }
      val panels = Modifier.weight(1f, fill = false).heightIn(max = maxPanel)
        .padding(horizontal = theme.space.gutter).padding(top = theme.space.panelGap)
      val gap = Arrangement.spacedBy(theme.space.panelGap)
      if (split) {
        Row(panels.fillMaxWidth(), horizontalArrangement = gap) {
          Box(Modifier.weight(1f)) { lists() }
          Column(Modifier.weight(2f), verticalArrangement = gap, content = cards)
        }
      } else {
        Column(panels, verticalArrangement = gap) {
          lists()
          cards()
        }
      }
    }
    val images by handle.images.collectAsState()
    val pictures = LocalPictures.current
    val pick = rememberImagePicker(images.room) { uris -> pictures?.take(uris, handle::attach) }
    val followUp by core.followUp.collectAsState()
    val scope = rememberCoroutineScope()
    var redirecting by remember(handle) { mutableStateOf(false) }
    val approval = card as? ApprovalCard
    val control = rememberLiveModelControl(core, handle, resolveUnlisted = true)
    if (family.takesMessages && editing == null) Suggestions(field, {
      val current by handle.model.collectAsState()
      val header = current.header
      remember(handle, current.confirmedSession, header) {
        val tools = core.tools(handle.ref.environmentId)
        try {
          tools.workspace(handle.ref.threadId)?.let { core.commandSource(it, header.selection?.instanceId ?: header.providerInstanceId.orEmpty()) }
        } finally {
          tools.close()
        }
      }
    }, { control.open = true }, onSide)
    Composer(
      text = field,
      claims = claims,
      composer = composer,
      offer = composer.offerFor(followUp),
      redirecting = redirecting,
      approvalKey = approval?.key,
      feedback = composer.offer == SendOffer.Redirect && approval?.takesFeedback == true,
      onSend = { offer ->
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
          handle.send(text, composer, images.images, offer)?.let { field.clearText() }
        }
      },
      modelName = modelName,
      liveModel = control,
      images = images,
      onAttach = pick.takeIf { attachments && composer.offer != SendOffer.Unavailable },
      onRemoveImage = handle::detach,
      onRetryImages = handle::retryImages,
      takesImages = attachments,
      takesMessages = family.takesMessages,
      rewrite = rememberQueuedRewrite(editing, queue, status, handle, composer, composer.messageOffer(followUp), transcript),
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
private fun rememberQueuedRewrite(editing: QueuedEdit?, queue: QueueModel, status: ThreadStatus, handle: ThreadHandle, composer: ComposerModel, offer: SendOffer, transcript: TranscriptHandle): QueuedRewrite? {
  val run = editing?.run ?: return null
  val text = remember(handle, run) { TextFieldState(handle.editing.value?.takeIf { it.run == run }?.text.orEmpty()) }
  LaunchedEffect(handle, run) {
    snapshotFlow { text.text.toString() }.collect { words -> handle.editing.value?.takeIf { it.run == run && it.text != words }?.let { handle.revise(it.copy(text = words)) } }
  }
  val message = queue.messages.firstOrNull { it.run == run }
  val taken = message == null && status == ThreadStatus.Current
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
    onDropImage = { id -> handle.revise(editing.copy(text = text.text.toString(), dropped = editing.dropped + id)) },
    onSave = {
      if (message != null) {
        val edit = QueuedEdit(run, text.text.toString(), editing.dropped)
        if (edit == QueuedEdit(run, message.text)) handle.revise(null)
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
  val model by remember(requests) { requests.model.distinctUntilChanged { a, b -> a.requests === b.requests && a.status == b.status } }.collectAsState(requests.model.value)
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
