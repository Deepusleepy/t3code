package dev.deepu.fast.app

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.app.thread.DraftTargets
import dev.deepu.fast.app.thread.LocalDraftTargets
import dev.deepu.fast.app.home.rememberLaunchQueue
import dev.deepu.fast.app.home.ResumeLaunches
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.glass.WindowGlassHost
import dev.deepu.fast.app.labs.LabsHost
import dev.deepu.fast.app.labs.LabsScreen
import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.LocalLiquidGlassEnabled
import dev.deepu.fast.core.projects.adminMachines
import dev.deepu.fast.core.prompt.PromptSuggestionSource
import dev.deepu.fast.core.prompt.promptSuggestions
import dev.deepu.fast.app.palette.*
import dev.deepu.fast.app.palette.PaletteEntry.Command
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.focus.focusRequester
import dev.deepu.fast.app.home.HomeControls
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.app.nav.LinkDestination
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.prepareDraft
import dev.deepu.fast.app.ui.anySheetOpen
import dev.deepu.fast.app.nav.AdminPage
import dev.deepu.fast.app.settings.AdminDestination
import dev.deepu.fast.app.theme.ThemeMode
import android.graphics.drawable.ColorDrawable
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.safeDrawing
import dev.deepu.fast.app.home.checkouts
import kotlinx.coroutines.flow.combine
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.app.ui.SheetScaffold
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.actions.ArchivedScreen
import dev.deepu.fast.app.actions.Bar
import dev.deepu.fast.app.actions.BarButton
import dev.deepu.fast.app.changes.ChangesScreen
import dev.deepu.fast.app.cloud.ConnectDestination
import dev.deepu.fast.app.files.FileScreen
import dev.deepu.fast.app.files.FilesScreen
import dev.deepu.fast.app.home.HideDiscarded
import dev.deepu.fast.app.home.HomeScreen
import dev.deepu.fast.app.home.UnsentThreads
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.ReleaseWarmOnRouteChange
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.newthread.NewThreadScreen
import dev.deepu.fast.app.newthread.SHARE_STUCK
import dev.deepu.fast.app.newthread.ShareWindow
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pulls.LocalPullsModel
import dev.deepu.fast.app.pulls.rememberRootPulls
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.settings.HostScreen
import dev.deepu.fast.app.settings.LicensesScreen
import dev.deepu.fast.app.settings.LinkedComputers
import dev.deepu.fast.core.peers.peerLinksStore
import dev.deepu.fast.app.settings.SettingsScreen
import dev.deepu.fast.app.terminal.TerminalDestination
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.app.ui.PageScaffold
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.ScreenStack
import dev.deepu.fast.app.ui.LocalConnectingHosts
import dev.deepu.fast.app.ui.connectingHosts
import dev.deepu.fast.app.ui.PageBackdrop
import dev.deepu.fast.app.usage.UsageTab
import dev.deepu.fast.core.runtime.connectSelections
import dev.deepu.fast.core.runtime.startupHasConnectSelections
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.unsupported.UnsupportedScreen
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.StartupFailure
import dev.deepu.fast.core.runtime.T3Core
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
internal fun olderThreadConfirmed(core: T3Core, workspace: Workspace): Boolean {
  val confirmation = remember(core, workspace) {
    core.shell(workspace.environment)?.map { view ->
      val state = view.state
      view.confirmedSession != null && state?.olderSettled != null && workspace.thread.value !in state.threads
    }?.distinctUntilChanged()?.flatMapLatest { older ->
      if (older) core.threadConfirmed(ThreadRef(workspace.environment, workspace.thread)) else flowOf(false)
    }
  }
  return confirmation?.collectAsStateWithLifecycle(false)?.value == true
}

@Composable
fun FastAppRoot(
  core: T3Core,
  pairings: Pairings,
  shares: Shares,
  fronts: IntState,
  launches: StateFlow<LaunchRequest>,
  automation: Boolean = BuildConfig.LAUNCH_AUTOMATION,
  window: ShareWindow = remember { ShareWindow() },
  systemDark: Boolean = Fast.colors.isDark,
  activeThread: MutableStateFlow<ThreadRef?>? = null,
  onFirstUiReady: () -> Unit = {},
) {
  val context = LocalContext.current.applicationContext
  val app = context as? FastApp
  FastAppTheme(systemDark) {
    val reset = if (app?.core === core) app::resetLocalData else core::reset
    RootContent(core, pairings, shares, fronts, launches, automation, window, app, activeThread ?: app?.activeThread, reset, onFirstUiReady)
  }
}

@Composable
internal fun FastAppTheme(systemDark: Boolean, content: @Composable () -> Unit) {
  val appearance by DevicePreferences.get(LocalContext.current).appearance.state.collectAsState()
  FastThemeProvider(dark = systemDark, appearance = appearance) {
    val activityWindow = LocalActivity.current?.window
    if (activityWindow != null) {
      val controller = remember(activityWindow, LocalConfiguration.current) { WindowCompat.getInsetsController(activityWindow, activityWindow.decorView) }
      val screen = if (appearance.palette == ThemePalette.Default) FastSurface.Chats.canvas(Fast.colors.isDark) else Fast.colors.screen
      val background = remember(screen) { ColorDrawable(screen.toArgb()) }
      val light = !Fast.colors.isDark
      SideEffect {
        if (activityWindow.decorView.background !== background) activityWindow.setBackgroundDrawable(background)
        controller.isAppearanceLightStatusBars = light
        controller.isAppearanceLightNavigationBars = light
      }
    }
    CompositionLocalProvider(LocalFastLabs provides appearance.labs, LocalLiquidGlassEnabled provides appearance.liquidGlass) {
      WindowGlassHost(LocalLiquidGlassEnabled.current, Modifier.background(Fast.colors.screen), content)
    }
  }
}

@Composable
private fun RootContent(
  core: T3Core,
  pairings: Pairings,
  shares: Shares,
  fronts: IntState,
  launches: StateFlow<LaunchRequest>,
  automation: Boolean,
  window: ShareWindow,
  app: FastApp?,
  activeThread: MutableStateFlow<ThreadRef?>?,
  reset: suspend () -> Unit,
  onFirstUiReady: () -> Unit,
) {
  val startup by core.startup.collectAsState()
  ReportDrawnWhen { startup !is Startup.Loading }
  val scope = rememberCoroutineScope()
  when (val current = startup) {
    is Startup.Ready -> SideEffect(onFirstUiReady)
    Startup.Loading -> return
    is Startup.Failed -> {
      SideEffect(onFirstUiReady)
      StartupFailed(current.reason, onRetry = { scope.launch { core.retry() } }, onReset = { scope.launch { reset() } })
      return
    }
  }
  var failed by remember(core) { mutableStateOf(false) }
  var restoringConnect by remember(core) {
    mutableStateOf(
      if (core.environments.value.isNotEmpty()) false
      else try {
        core.startupHasConnectSelections()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        failed = true
        null
      }
    )
  }
  if (restoringConnect == null) {
    if (failed) {
      Box(Modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.safeDrawing)) {
        EmptyState("Could not read saved connections", "Check local storage and try again.", Modifier.align(Alignment.Center).verticalScroll(rememberScrollState())) {
          FastButton("Try again", ButtonTone.Primary, onClick = { failed = false })
        }
      }
    } else LaunchedEffect(core) {
      try {
        restoringConnect = core.startupHasConnectSelections() ?: withContext(Dispatchers.IO) { core.connectSelections().isNotEmpty() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        failed = true
      }
    }
    return
  }
  val homePrefs = app?.homePrefs ?: rememberHomePrefs()
  val tabs = rememberTabLayoutPrefs()
  val queue = rememberLaunchQueue()
  ResumeLaunches(core, queue, homePrefs)
  val labs = LocalFastLabs.current
  val appearance = DevicePreferences.get(LocalContext.current).appearance
  val sources = remember(core) { mutableMapOf<EnvironmentId, Pair<Job, PromptSuggestionSource>>() }
  LaunchedEffect(core) {
    core.environments.collect { hosts ->
      sources.entries.removeAll { (id, entry) ->
        val removed = hosts.none { it.id == id }
        if (removed) entry.first.cancel()
        removed
      }
    }
  }
  fun prompts(id: EnvironmentId): PromptSuggestionSource? {
    if (core.environments.value.none { it.id == id }) return null
    return sources.getOrPut(id) {
      val job = Job(scope.coroutineContext.job)
      job to core.promptSuggestions(scope + job, id)
    }.second
  }
  val warm = remember(core) { WarmHandles(core) }
  val controls = remember { HomeControls() }
  val destination = rememberSaveable(saver = LinkDestination.saver) { LinkDestination() }
  val initial = remember { launches.value }
  val startThread = remember { if (initial.pairingUrl == null && (initial.link == null || initial.link is DeepLink.Thread && initial.link.prompt == null)) AwaitedThread.of(initial)?.destination(core.environments.value) else null }
  val initialHandled = remember {
    if (startThread != null || (initial.link == null && !initial.newChat && initial.pairingUrl == null && AwaitedThread.of(initial) == null)) initial.seq else NO_LAUNCH_HANDLED
  }
  var handled by rememberSaveable { mutableLongStateOf(initialHandled) }
  val stack =
    rememberSaveable(saver = BackStack.Saver) {
      val base = if (core.environments.value.isEmpty() && restoringConnect != true) Route.Pair("0") else Route.Home("0")
      val opened = listOfNotNull(base, startThread?.let { Route.Thread("1", it, (initial.link as? DeepLink.Thread)?.anchor) })
      BackStack(opened, opened.size.toLong())
    }
  var pendingSend by rememberSaveable(saver = PendingSend.Saver) { mutableStateOf(startThread?.let { PendingSend.of(it, initial.autoSend) }) }
  var awaited by rememberSaveable(saver = AwaitedThread.Saver) { mutableStateOf(null) }
  var latestDestination by rememberSaveable { mutableLongStateOf(initialHandled) }
  var unavailable by rememberSaveable { mutableStateOf<String?>(null) }
  var pendingChat by rememberSaveable { mutableStateOf<String?>(null) }
  var pendingReview by rememberSaveable { mutableStateOf(false) }
  var draftAfterPair by rememberSaveable { mutableStateOf<String?>(null) }
  val intakeContext = LocalContext.current
  val holder = rememberSaveableStateHolder()
  val replaceAll: (make: (String) -> Route) -> Unit = { make ->
    stack.replaceAll(make)
    pairings.leave()
  }
  val pop: () -> Unit = {
    val leaving = stack.top
    if (stack.pop()) {
      val home = stack.top as? Route.Home
      if (home != null && leaving is Route.Thread) stack.change(home.copy(selected = leaving.ref))
      if (stack.routes.none { it is Route.Pair }) pairings.leave()
    }
  }
  fun showThread(ref: ThreadRef, anchor: ThreadAnchor? = null) {
    val existing = stack.routes.lastOrNull { it is Route.Thread && it.ref == ref } as? Route.Thread
    if (existing != null) {
      while (stack.top != existing) pop()
      if (anchor != null) stack.change(existing.copy(anchor = anchor))
    } else {
      warm.press(ref)
      stack.push { Route.Thread(it, ref, anchor) }
    }
  }
  val openThread: (ThreadRef) -> Unit = { showThread(it) }
  fun openPairing(address: String, waiting: ThreadRef? = null) {
    pairings.begin(address)
    stack.push { id -> Route.Pair(id, waiting) }
  }
  fun write(draft: String, chat: DeepLink.NewChat? = null) {
    val top = stack.top
    if (top is Route.NewThread) {
      if (top.draft == draft) return
      pop()
    }
    if (chat != null) {
      core.prepareDraft(draft, chat)
      destination.consume()
    }
    stack.push { id -> Route.NewThread(id, draft) }
  }
  fun openLink(thread: ThreadRef, autoSend: String?) {
    pendingSend = PendingSend.of(thread, autoSend)
    val top = stack.top
    val link = (destination.target as? DeepLink.Thread)?.takeIf { it.ref == thread }
    val anchor = link?.anchor
    if (link != null && link.prompt == null) destination.consume()
    if (top is Route.Thread && top.ref == thread) {
      if (anchor != null) stack.change(top.copy(anchor = anchor))
      return
    }
    if (stack.routes.first() !is Route.Home) replaceAll { id -> Route.Home(id) }
    showThread(thread, anchor)
  }
  fun paired(environment: EnvironmentId) {
    if (!pairings.isBlank) {
      if (stack.routes.first() is Route.Pair) stack.putUnder { id -> Route.Home(id) }
      return
    }
    val waiting = (stack.top as? Route.Pair)?.thread
    if (waiting != null) {
      pop()
      if (waiting.environmentId == environment) {
        if (stack.top is Route.HostNotPaired) pop()
        openLink(waiting, null)
      }
      return
    }
    replaceAll { id -> Route.Home(id) }
    draftAfterPair?.let { draft ->
      draftAfterPair = null
      if (destination.target is DeepLink.NewChat) pendingChat = draft else write(draft)
    }
  }
  ReleaseWarmOnRouteChange(warm, stack.top.id)
  val visibleThread = (stack.top as? Route.Thread)?.ref
  if (activeThread != null) LifecycleStartEffect(activeThread, visibleThread) {
    activeThread.value = visibleThread
    onStopOrDispose { activeThread.compareAndSet(visibleThread, null) }
  }
  if (stack.routes.size == 1 && stack.top is Route.Pair) {
    LaunchedEffect(Unit) {
      val first = core.environments.first { it.isNotEmpty() }.first()
      if (stack.routes.size == 1 && stack.top is Route.Pair && pairings.isSettled) paired(first.id)
    }
  }
  val linked = stack.top
  if (linked is Route.HostNotPaired) {
    LaunchedEffect(linked) {
      core.environments.first { all -> all.any { it.id == linked.thread.environmentId } }
      if (stack.top == linked) {
        pop()
        openLink(linked.thread, null)
      }
    }
  }
  val ended = pairings.outcome
  if (ended != null) {
    LaunchedEffect(ended) {
      pairings.outcomeSeen()
      val form = stack.top as? Route.Pair
      val watching = form != null
      when (ended) {
        is PairResult.Paired -> {
          val label = core.environments.value.firstOrNull { it.id == ended.environment }?.label ?: "the host"
          val stillWaiting = form?.thread?.let { it.environmentId != ended.environment } == true
          if (!watching || stillWaiting || !pairings.isBlank) Toast.makeText(intakeContext, "Paired with $label", Toast.LENGTH_LONG).show()
          if (watching) paired(ended.environment)
        }
        is PairResult.Failed -> if (!watching || pairings.error != ended.message) Toast.makeText(intakeContext, "Pairing did not finish. ${ended.message}", Toast.LENGTH_LONG).show()
      }
      if (stack.routes.none { it is Route.Pair }) pairings.leave()
    }
  }
  var editingTabs by rememberSaveable(stack.top.id) { mutableStateOf(false) }
  fun dismissTabEditor() {
    editingTabs = false
    if ((stack.top as? Route.Settings)?.page == Route.SettingsPage.CustomizeTabs) pop()
  }
  val dark = Fast.colors.isDark
  fun showTab(tab: RootTab) {
    while (stack.routes.size > 1) pop()
    val home = stack.top as? Route.Home ?: return
    stack.change(home.copy(tab = if (tab == RootTab.Inbox && !labs.inboxEnabled) RootTab.Chats else tab))
  }
  fun admin(page: AdminPage) = stack.push { Route.Admin(it, page) }
  fun command(action: Command) {
    when (action) {
      Command.NewChat -> write(UUID.randomUUID().toString())
      Command.CustomizeTabs -> editingTabs = true
      Command.Settings -> stack.push { Route.Settings(it) }
      Command.Appearance -> stack.push { Route.Settings(it, Route.SettingsPage.Appearance) }
      Command.Connect -> stack.push { Route.Connect(it) }
      Command.ToggleTheme -> appearance.update { it.copy(mode = if (dark) ThemeMode.Light else ThemeMode.Dark) }
      Command.Usage -> {
        val thread = stack.top as? Route.Thread
        if (thread == null) showTab(RootTab.Usage)
        else stack.push { Route.Usage(it, thread.ref.environmentId, returnToThread = true) }
      }
      Command.Chats, Command.Inbox, Command.Pulls, Command.Issues, Command.Schedules -> showTab(RootTab.valueOf(action.name))
      Command.Workflows, Command.Access, Command.Mcp, Command.Providers, Command.Projects, Command.SourceControl -> admin(AdminPage.valueOf(action.name))
      Command.SwitchHost -> showTab(RootTab.Chats)
    }
  }
  LaunchedEffect(Unit) {
    launches.collect { request ->
      if (request.seq <= handled) return@collect
      handled = request.seq
      val pairingUrl = request.pairingUrl
      val target = request.link
      controls.palette.value = false
      dismissTabEditor()
      unavailable = null
      if (pairingUrl == null) {
        latestDestination = request.seq
        pendingChat = null
        pendingReview = false
        draftAfterPair = null
        destination.receive(request)
        pendingSend = null
        awaited = null
      }
      if (request.share != null) return@collect
      if (request.newChat) {
        val draft = UUID.randomUUID().toString()
        if (core.environments.value.isNotEmpty() || restoringConnect == true) {
          if (target is DeepLink.NewChat) pendingChat = draft else write(draft)
        } else {
          draftAfterPair = draft
          if (stack.top !is Route.Pair) openPairing("")
        }
      } else if (target is DeepLink.PullRequest || target is DeepLink.Issue) {
        pendingReview = true
      } else if (target is DeepLink.WorkflowRun || target == DeepLink.Workflows) {
        if (target == DeepLink.Workflows) destination.consume()
        admin(AdminPage.Workflows)
      } else if (target == DeepLink.Settings || target == DeepLink.Connect) {
        command(if (target == DeepLink.Settings) Command.Settings else Command.Connect)
        destination.consume()
      } else if (pairingUrl != null) {
        val readable = pairings.offer(pairingUrl, Pairings.Source.Link)
        val top = stack.top
        if (top !is Route.Pair) stack.push { id -> Route.Pair(id, (top as? Route.HostNotPaired)?.thread) }
        if (readable && automation) pairings.pair()
      } else {
        val link = AwaitedThread.of(request) ?: return@collect
        val thread = link.destination(core.environments.value)
        awaited = if (thread == null) link else null
        if (thread != null) openLink(thread, link.autoSend)
      }
    }
  }
  val pendingLink = destination.target
  val chatDraft = pendingChat
  if (chatDraft != null && pendingLink is DeepLink.NewChat) {
    LaunchedEffect(chatDraft, pendingLink) {
      val ready = withTimeoutOrNull(PAIRING_WAIT_MS) { core.awaitDraftDestination(pendingLink) }
      if (destination.target != pendingLink || pendingChat != chatDraft) return@LaunchedEffect
      pendingChat = null
      write(chatDraft, pendingLink)
      if (ready == null) Toast.makeText(intakeContext, "Check the computer, project and model before sending.", Toast.LENGTH_LONG).show()
    }
  }
  if (pendingReview && (pendingLink is DeepLink.PullRequest || pendingLink is DeepLink.Issue)) {
    LaunchedEffect(pendingLink, latestDestination) {
      val environment = if (pendingLink is DeepLink.PullRequest) pendingLink.environment else (pendingLink as DeepLink.Issue).environment
      val existing = core.environments.value.find { it.id == environment }
      if (existing != null && existing.link != LinkStatus.NeedsPairing) {
        pendingReview = false
        if (stack.routes.first() !is Route.Home) replaceAll { Route.Home(it) }
        showTab(if (pendingLink is DeepLink.PullRequest) RootTab.Pulls else RootTab.Issues)
        return@LaunchedEffect
      }
      val wait = existing != null || restoringConnect == true || try {
        withContext(Dispatchers.IO) { core.connectSelections().isNotEmpty() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        false
      }
      if (wait) withTimeoutOrNull(PAIRING_WAIT_MS) {
        core.environments.first { hosts -> hosts.any { it.id == environment && it.link != LinkStatus.NeedsPairing } }
      }
      if (!pendingReview || destination.target != pendingLink) return@LaunchedEffect
      pendingReview = false
      val host = core.environments.value.find { it.id == environment }
      if (host != null && host.link != LinkStatus.NeedsPairing) {
        if (stack.routes.first() !is Route.Home) replaceAll { Route.Home(it) }
        showTab(if (pendingLink is DeepLink.PullRequest) RootTab.Pulls else RootTab.Issues)
      } else {
        destination.consume()
        unavailable = "Pair this computer, then open the link again."
      }
    }
  }
  val onTop = (stack.top as? Route.NewThread)?.draft
  SideEffect { window.writing = onTop }
  val stuck by shares.isStuck.collectAsStateWithLifecycle(false)
  val arrived by shares.arrived.collectAsStateWithLifecycle()
  arrived?.takeIf { it.window == window.id }?.let { arrival ->
    LaunchedEffect(arrival) {
      if (arrival.seq != 0L && arrival.seq < latestDestination) {
        shares.shown(arrival)
        return@LaunchedEffect
      }
      controls.palette.value = false
      dismissTabEditor()
      unavailable = null
      destination.consume()
      pendingSend = null
      awaited = null
      draftAfterPair = null
      val draft = arrival.draft
      if (core.environments.value.isNotEmpty() || restoringConnect == true) {
        write(draft)
      } else {
        draftAfterPair = draft
        if (stack.top !is Route.Pair) openPairing("")
      }
      shares.shown(arrival)
    }
  }
  val pendingAwaited = awaited
  if (pendingAwaited != null) {
    LaunchedEffect(pendingAwaited) {
      val thread =
        pendingAwaited.destination(core.environments.value)
          ?: if (pendingAwaited.waitsForPairing) withTimeoutOrNull(PAIRING_WAIT_MS) { core.environments.mapNotNull(pendingAwaited::destination).first() } else null
      if (awaited !== pendingAwaited) return@LaunchedEffect
      awaited = null
      val missing = pendingAwaited.thread
      if (thread != null) openLink(thread, pendingAwaited.autoSend) else if (missing != null && (stack.top as? Route.HostNotPaired)?.thread != missing) stack.push { id -> Route.HostNotPaired(id, missing) }
    }
  }
  val homeList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val currentHome = stack.top as? Route.Home
  if (currentHome?.tab == RootTab.Inbox && !labs.inboxEnabled) {
    LaunchedEffect(currentHome) { if (stack.top == currentHome) stack.change(currentHome.copy(tab = RootTab.Chats)) }
  }
  if (currentHome != null && currentHome.tab != RootTab.Chats) {
    BackHandler { stack.change(currentHome.copy(tab = RootTab.Chats)) }
  }
  val unsent = remember(core) { UnsentThreads(core, open = { draft -> write(draft) }, openThread = openThread) }
  val leaveThread: (ThreadRef) -> Unit = { ref -> while (stack.routes.size > 1 && stack.top.within == ref) pop() }
  val leaveFiles: () -> Unit = { while (stack.routes.size > 1 && (stack.top is Route.Files || stack.top is Route.File)) pop() }
  val followFiles: (Workspace, ThreadFolder) -> Unit = { left, folder ->
    leaveFiles()
    stack.push { id -> Route.Files(id, left.copy(root = folder.root), folder.project, folder.branch) }
  }
  val openUnsupported: (String) -> Unit = { title -> stack.push { id -> Route.Unsupported(id, title) } }
  val terminalActive = stack.top is Route.Terminal
  val sheetOpen = anySheetOpen()
  val drafting = stack.top is Route.NewThread
  val paletteOpen = controls.palette.value
  val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
  val focus = remember { FocusRequester() }
  var hasFocus by remember { mutableStateOf(false) }
  val input = LocalInputModeManager.current
  LaunchedEffect(stack.top.id) {
    if (input.inputMode == InputMode.Keyboard && !terminalActive && !hasFocus && !sheetOpen() && !paletteOpen && !editingTabs) focus.requestFocus()
  }
  LaunchedEffect(stack.top.id, sheetOpen, paletteOpen, editingTabs, input) {
    if (!terminalActive && !paletteOpen && !editingTabs) {
      withContext(Dispatchers.Main.immediate) {
        snapshotFlow { input.inputMode == InputMode.Keyboard && !sheetOpen() && !hasFocus }.collect { needsFocus ->
          if (needsFocus) focus.requestFocus()
        }
      }
    }
  }
  val shortcuts = Modifier.fastKeyboardShortcuts(
    enabled = !terminalActive,
  ) { shortcut ->
    if (sheetOpen() || paletteOpen || editingTabs) return@fastKeyboardShortcuts false
    if (drafting && shortcut != KeyboardShortcut.Back) return@fastKeyboardShortcuts true
    when (shortcut) {
      KeyboardShortcut.Palette -> {
        if (stack.routes.first() !is Route.Home) return@fastKeyboardShortcuts false
        controls.palette.value = true
      }
      KeyboardShortcut.NewChat -> if (stack.routes.first() is Route.Home) command(Command.NewChat) else return@fastKeyboardShortcuts false
      KeyboardShortcut.Search -> {
        if (stack.routes.first() !is Route.Home) return@fastKeyboardShortcuts false
        showTab(RootTab.Chats)
        controls.search = true
      }
      KeyboardShortcut.Settings -> command(Command.Settings)
      KeyboardShortcut.Usage -> command(Command.Usage)
      KeyboardShortcut.Back -> if (dispatcher?.hasEnabledCallbacks() == true) dispatcher.onBackPressed() else return@fastKeyboardShortcuts false
      else -> showTab(checkNotNull(shortcut.tab))
    }
    true
  }
  @Composable
  fun SettingsPage(page: Route.SettingsPage, isTab: Boolean = false, back: () -> Unit) {
    if (page == Route.SettingsPage.CustomizeTabs) {
      dev.deepu.fast.app.settings.SettingsPage("Customize tabs", null, back) {
        item("editor") { TabCustomization(tabs) }
      }
      return
    }
    SettingsScreen(
      core,
      onBack = back,
      onOpenHost = { environment -> stack.push { id -> Route.Host(id, environment) } },
      onPair = { openPairing("") },
      onLabs = { stack.push { Route.Labs(it) } },
      initialPage = page,
      isTab = isTab,
      onCustomize = { stack.push { Route.Settings(it, Route.SettingsPage.CustomizeTabs) } },
      onAdmin = ::admin,
      onPage = { destination -> stack.push { Route.Settings(it, destination) } },
      onTab = ::showTab,
      tabs = tabs,
      notificationPrefs = app?.notifications?.collectAsStateWithLifecycle()?.value,
      loadingPreferences = app != null,
      onReset = reset,
      onConnect = { stack.push { Route.Connect(it) } },
      onLicenses = { stack.push { id -> Route.Licenses(id) } },
    )
  }
  CompositionLocalProvider(LocalDestination provides destination.takeUnless { pendingReview },
    LocalConnectingHosts provides connectingHosts(core.environments.collectAsStateWithLifecycle().value),
    LocalPullsModel provides rememberRootPulls(core)) {
    Box(shortcuts.fillMaxSize().onFocusChanged { hasFocus = it.hasFocus }.focusRequester(focus).focusable()) {
      unavailable?.let { message ->
        SheetScaffold("Link unavailable", { unavailable = null }) {
          Column(Modifier.padding(Fast.space.gutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Txt(message, Fast.type.body, Fast.colors.foregroundMuted)
            FastButton("Done", ButtonTone.Primary, { unavailable = null }, Modifier.fillMaxWidth())
          }
        }
      }
      if (editingTabs) TabCustomizationSheet(true, tabs) { editingTabs = false }
      val home = stack.routes.first() as? Route.Home
      var homeBuilt by remember(home?.id) { mutableStateOf(false) }
      if (home != null && (stack.top == home || paletteOpen)) homeBuilt = true
      CompositionLocalProvider(LocalDraftTargets provides remember(core) { DraftTargets() }) {
        ScreenStack(stack.routes, pop, homeBuilt, onDiscard = holder::removeState) { route, active ->
          holder.SaveableStateProvider(route.id) {
            when (route) {
              is Route.Home -> {
                val home = route
                val shown = active
                PerfMarks.begin("screen_compose")
                HomeScreen(
                  core,
                  shown,
                  warm,
                  homeList,
                  onOpen = openThread,
                  tab = home.tab,
                  layout = tabs.layout,
                  restoringConnect = restoringConnect == true,
                  onCommand = ::command,
                  controls = controls,
                  onStartAgent = { ref, path, prompt ->
                    val draft = UUID.randomUUID().toString()
                    core.prepareDraft(draft, DeepLink.NewChat(prompt), ref, path)
                    write(draft)
                  },
                  selectedThread = stack.routes.lastOrNull { it is Route.Thread }?.within ?: home.selected,
                  onTab = ::showTab,
                  onSearchHit = ::showThread,
                  onOpenUnsupported = openUnsupported,
                  onPair = { openPairing("") },
                  onPairAgain = { openPairing(it) },
                  onOpenArchived = { stack.push { id -> Route.Archived(id) } },
                  unsent = unsent,
                  onTryShareAgain = if (stuck) shares::tryAgain else null,
                  onNewThread = { write(UUID.randomUUID().toString()) },
                  onSettings = { showTab(RootTab.Settings) },
                  prefs = homePrefs,
                  queue = queue,
                  settings = { SettingsPage(Route.SettingsPage.Index, isTab = true) { showTab(RootTab.Chats) } },
                  onManageComputers = { stack.push { Route.Settings(it, Route.SettingsPage.Computers) } },
                )
                PerfMarks.end()
              }
              is Route.Thread ->
                ThreadScreen(
                  core,
                  warm,
                  route,
                  fronts,
                  visible = active && !paletteOpen && !editingTabs && !sheetOpen(),
                  autoSend = pendingSend?.takeIf { it.thread == route.ref }?.text,
                  onAnchorConsumed = { if (stack.top == route) stack.change(route.copy(anchor = null)) },
                  onAutoSendConsumed = { if (pendingSend?.thread == route.ref) pendingSend = null },
                  onBack = pop,
                  onLeave = { leaveThread(route.ref) },
                  onPush = stack::push,
                  onCitation = ::showThread,
                  onOpenThread = openThread,
                  onSideChat = ::openLink,
                  onClear = { command(Command.NewChat) },
                  promptSource = prompts(route.ref.environmentId),
                )
              is Route.NewThread -> {
                val writing = route
                NewThreadScreen(
                  core,
                  writing,
                  isLeft = { stack.routes.none { it.id == writing.id } },
                  onTryShareAgain = if (stuck) shares::tryAgain else null,
                  onDiscard = {
                    unsent.discard(writing.draft)
                    if (stack.top == writing) pop()
                  },
                  onBack = { if (stack.top.id == writing.id) pop() },
                )
              }
              is Route.Usage -> {
                val hosts by core.environments.collectAsStateWithLifecycle()
                UsageTab(core, hosts, onBack = pop, initialHost = route.environmentId)
              }
              is Route.Admin -> if (route.page == AdminPage.Workflows) AdminDestination(core, route.page, pop)
                else PageBackdrop { AdminDestination(core, route.page, pop) }
              else -> PageBackdrop {
                when (route) {
                  is Route.Pair ->
                    PairScreen(pairings, core.environments.collectAsStateWithLifecycle().value, routesOf = { core.host(it)?.model?.value }, onBack = if (stack.routes.size > 1) pop else null, onConnect = { stack.push { Route.Connect(it) } })
                  is Route.Unsupported -> UnsupportedScreen(route.title, onBack = pop)
                  is Route.HostNotPaired -> HostNotPairedScreen(onPair = { openPairing("", route.thread) }, onBack = pop)
                  is Route.Archived -> ArchivedScreen(core, onBack = pop)
                  is Route.Connect -> ConnectDestination(core, pop)
                  is Route.Terminal -> TerminalDestination(core, route, pop)
                  is Route.Labs -> {
                    val machines by remember(core) { core.adminMachines() }.collectAsStateWithLifecycle(emptyList())
                    LabsScreen(machines.map { LabsHost(it, emptyMap()) }, pop)
                  }
                  is Route.Settings -> SettingsPage(route.page, back = pop)
                  is Route.Host -> if (route.peers) {
                    val linksScope = rememberCoroutineScope()
                    LinkedComputers(remember(core, route.environment) { core.peerLinksStore(linksScope, route.environment) }, pop)
                  } else HostScreen(
                      core,
                      route.environment,
                      onBack = pop,
                      onPair = { address -> openPairing(address) },
                      onForgotten = { if (stack.top == route) pop() },
                      promptSource = prompts(route.environment),
                      onPeers = { stack.push { Route.Host(it, route.environment, peers = true) } },
                    )
                  is Route.Licenses -> LicensesScreen(onBack = pop)
                  is Route.Changes -> key(olderThreadConfirmed(core, route.workspace)) {
                    ChangesScreen(core, route.workspace, route.scope, onBack = pop, onQuoted = pop)
                  }
                  is Route.Files -> FilesScreen(core, route, onOpen = { path -> stack.push { id -> Route.File(id, route.workspace, path, route.project) } }, onThread = leaveFiles, onMoved = { followFiles(route.workspace, it) }, onBack = pop)
                  is Route.File -> FileScreen(core, route, onThread = leaveFiles, onMoved = { followFiles(route.workspace, it) }, onBack = pop)
                  else -> Unit
                }
              }
            }
          }
        }
      }
      HideDiscarded(unsent)
      if (stuck && stack.top is Route.Pair) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars).padding(Fast.space.gutter), contentAlignment = Alignment.BottomCenter) {
          Bar(SHARE_STUCK, Modifier) { BarButton("Try again", shares::tryAgain) }
        }
      }
    }
  }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private suspend fun T3Core.awaitDraftDestination(chat: DeepLink.NewChat) {
  val needsCatalog = chat.provider != null || chat.model != null
  val repo = chat.repo?.removePrefix("https://")?.trimEnd('/')?.removeSuffix(".git")
  environments.flatMapLatest { hosts ->
    if (hosts.isEmpty()) return@flatMapLatest flowOf(false)
    combine(hosts.map { host ->
      val shell = shell(host.id) ?: return@map flowOf(false)
      combine(shell, facts) { view, catalog ->
        val facts = catalog[host.id]
        val matches = when {
          chat.project != null -> view.state?.projects?.get(chat.project.value) != null
          repo != null -> view.state?.checkouts(host.id, facts?.scratchRoot)?.any {
            !it.archived && (it.canonicalKey.equals(repo, true) || it.repositoryName.equals(repo, true) ||
              it.canonicalKey?.endsWith("/$repo", true) == true)
          } == true
          else -> true
        }
        matches && (!needsCatalog || facts?.providers?.any {
          it.usable && (chat.provider == null || chat.provider.equals(it.driver, true) || chat.provider.equals(it.instanceId, true)) &&
            (chat.model == null || it.modelFor(chat.model) != null)
        } == true)
      }
    }) { matches -> matches.any { it } }
  }.first { it }
}

private const val NO_LAUNCH_HANDLED = 0L

private const val PAIRING_WAIT_MS = 10_000L

private class AwaitedThread(val thread: ThreadRef?, val fakeThreadId: String?, val autoSend: String?) {
  val waitsForPairing: Boolean
    get() = thread == null

  fun destination(environments: List<EnvironmentModel>): ThreadRef? {
    val thread = thread
    if (thread != null) return thread.takeIf { environments.any { it.id == thread.environmentId } }
    val id = fakeThreadId ?: return null
    return environments.firstOrNull()?.let { ThreadRef(it.id, ThreadId(id)) }
  }

  companion object {
    fun of(request: LaunchRequest): AwaitedThread? =
      if (request.thread != null || request.fakeThreadId != null) AwaitedThread(request.thread, request.fakeThreadId, request.autoSend) else null

    val Saver: Saver<MutableState<AwaitedThread?>, List<String?>> =
      Saver(
        save = { state -> state.value?.let { listOf(it.thread?.environmentId?.value, it.thread?.threadId?.value, it.fakeThreadId, it.autoSend) } ?: emptyList() },
        restore = { saved ->
          val environment = saved.getOrNull(0)
          val thread = saved.getOrNull(1)
          mutableStateOf(
            if (saved.size == 4) AwaitedThread(if (environment != null && thread != null) ThreadRef(EnvironmentId(environment), ThreadId(thread)) else null, saved[2], saved[3]) else null
          )
        },
      )
  }
}

private class PendingSend(val thread: ThreadRef, val text: String) {
  companion object {
    fun of(thread: ThreadRef, text: String?): PendingSend? = text?.let { PendingSend(thread, it) }

    val Saver: Saver<MutableState<PendingSend?>, List<String>> =
      Saver(
        save = { state -> state.value?.let { listOf(it.thread.environmentId.value, it.thread.threadId.value, it.text) } ?: emptyList() },
        restore = { saved -> mutableStateOf(if (saved.size == 3) PendingSend(ThreadRef(EnvironmentId(saved[0]), ThreadId(saved[1])), saved[2]) else null) },
      )
  }
}

@Composable
private fun StartupFailed(reason: StartupFailure, onRetry: () -> Unit, onReset: () -> Unit) {
  var confirming by rememberSaveable(reason) { mutableStateOf(false) }
  val (title, detail) =
    when (reason) {
      StartupFailure.StorageUnopenable -> "Could not open local data" to "The data saved on this device could not be read. Nothing has been removed."
      StartupFailure.ResetIncomplete -> "Reset did not finish" to "Some local data could not be removed. Reset again to finish."
    }
  Box(Modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.safeDrawing)) {
    EmptyState(title, detail, Modifier.align(Alignment.Center).verticalScroll(rememberScrollState())) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 3)) {
        if (reason == StartupFailure.StorageUnopenable) FastButton("Try again", ButtonTone.Primary, onClick = onRetry)
        Txt(
          "Resetting removes cached threads, saved hosts and unsent messages from this device. You will pair again.",
          Fast.type.bodyCentered,
          Fast.colors.foregroundMuted,
        )
        FastButton(
          if (confirming) "Confirm reset" else "Reset local data",
          ButtonTone.Danger,
          onClick = { if (confirming) onReset() else confirming = true },
        )
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun HostNotPairedScreen(onPair: () -> Unit, onBack: () -> Unit) {
  PageScaffold("Thread unavailable", onBack, Modifier.background(Fast.colors.screen)) {
    Box(Modifier.fillMaxSize()) {
      EmptyState(
        "Host not paired",
        "This link opens a thread on a host that is not paired with this phone. Pair that host and the thread opens.",
        Modifier.align(Alignment.Center),
      ) {
        FastButton("Pair a host", ButtonTone.Primary, onClick = onPair)
      }
    }
  }
}
