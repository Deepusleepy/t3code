package dev.deepu.fast.app

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.actions.ArchivedScreen
import dev.deepu.fast.app.files.FileScreen
import dev.deepu.fast.app.files.FilesScreen
import dev.deepu.fast.app.home.HomeScreen
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.ReleaseWarmOnRouteChange
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.newthread.NewThreadScreen
import dev.deepu.fast.app.newthread.SharedText
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.settings.HostScreen
import dev.deepu.fast.app.settings.LicensesScreen
import dev.deepu.fast.app.settings.SettingsScreen
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.unsupported.UnsupportedScreen
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.StartupFailure
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun FastAppRoot(core: T3Core, pairings: Pairings, fronts: IntState, launches: StateFlow<LaunchRequest>) {
  val startup by core.startup.collectAsState()
  ReportDrawnWhen { startup !is Startup.Loading }
  val scope = rememberCoroutineScope()
  when (val current = startup) {
    is Startup.Ready -> {}
    Startup.Loading -> {
      Box(Modifier.fillMaxSize().background(Fast.colors.screen))
      return
    }
    is Startup.Failed -> {
      StartupFailed(current.reason, onRetry = { scope.launch { core.retry() } }, onReset = { scope.launch { core.reset() } })
      return
    }
  }
  val warm = remember(core) { WarmHandles(core) }
  val initial = remember { launches.value }
  val startThread = remember { if (initial.pairingUrl == null) AwaitedThread.of(initial)?.destination(core.environments.value) else null }
  val initialHandled = remember {
    if (startThread != null || (initial.pairingUrl == null && initial.shared == null && initial.sharedImages.isEmpty() && AwaitedThread.of(initial) == null)) initial.seq else NO_LAUNCH_HANDLED
  }
  var handled by rememberSaveable { mutableLongStateOf(initialHandled) }
  val stack =
    rememberSaveable(saver = BackStack.Saver) {
      val base = if (core.environments.value.isEmpty()) Route.Pair("0") else Route.Home("0")
      val opened = listOfNotNull(base, startThread?.let { Route.Thread("1", it) })
      BackStack(opened, opened.size.toLong())
    }
  var pendingSend by rememberSaveable(saver = PendingSend.Saver) { mutableStateOf(startThread?.let { PendingSend.of(it, initial.autoSend) }) }
  var awaited by rememberSaveable(saver = AwaitedThread.Saver) { mutableStateOf(null) }
  var newThreadAfterPair by rememberSaveable { mutableStateOf(false) }
  val shares = remember { SharedText() }
  val intakeContext = LocalContext.current
  val pictures = LocalPictures.current
  val holder = rememberSaveableStateHolder()
  val replaceAll: (make: (String) -> Route) -> Unit = { make -> stack.replaceAll(make).forEach(holder::removeState) }
  val openThread: (ThreadRef) -> Unit = { ref ->
    warm.press(ref)
    stack.push { id -> Route.Thread(id, ref) }
  }
  fun openLink(thread: ThreadRef, autoSend: String?) {
    pendingSend = PendingSend.of(thread, autoSend)
    val top = stack.top
    if (top is Route.Thread && top.ref == thread) return
    replaceAll { id -> Route.Home(id) }
    openThread(thread)
  }
  ReleaseWarmOnRouteChange(warm, stack.top.id)
  if (stack.routes.size == 1 && stack.top is Route.Pair) {
    LaunchedEffect(Unit) {
      core.environments.first { it.isNotEmpty() }
      if (stack.routes.size == 1 && stack.top is Route.Pair) {
        replaceAll { id -> Route.Home(id) }
        if (newThreadAfterPair) {
          newThreadAfterPair = false
          stack.push { id -> Route.NewThread(id) }
        }
      }
    }
  }
  LaunchedEffect(Unit) {
    launches.collect { request ->
      if (request.seq <= handled) return@collect
      handled = request.seq
      val pairingUrl = request.pairingUrl
      val shared = request.shared
      if (pairingUrl != null) {
        if (stack.routes.size == 1 && stack.top is Route.Pair) replaceAll { id -> Route.Pair(id, pairingUrl) }
        else stack.push { id -> Route.Pair(id, pairingUrl) }
      } else if (shared != null || request.sharedImages.isNotEmpty()) {
        if (request.sharedCut) Toast.makeText(intakeContext, "Only the first ${"%,d".format(LaunchRequest.SHARE_LIMIT)} characters of the shared text were kept.", Toast.LENGTH_LONG).show()
        if (request.sharedImages.isNotEmpty()) {
          pictures?.take(request.sharedImages) { sources -> core.newThread().run { attach(sources).also { close() } } }
        }
        if (shared != null) {
          if (stack.top is Route.NewThread) {
            shares.offer(shared)
          } else {
            core.newThread().apply {
              receive(shared)
              close()
            }
          }
        }
        if (stack.top !is Route.NewThread) {
          if (core.environments.value.isNotEmpty()) {
            stack.push { id -> Route.NewThread(id) }
          } else {
            newThreadAfterPair = true
            if (stack.top !is Route.Pair) stack.push { id -> Route.Pair(id) }
          }
        }
      } else {
        val link = AwaitedThread.of(request) ?: return@collect
        val thread = link.destination(core.environments.value)
        awaited = if (thread == null) link else null
        if (thread != null) openLink(thread, link.autoSend)
      }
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
      if (thread == null) stack.push { id -> Route.HostNotPaired(id) }
      else openLink(thread, pendingAwaited.autoSend)
    }
  }
  val homeList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val pop: () -> Unit = {
    val leaving = stack.top.id
    if (stack.pop()) holder.removeState(leaving)
  }
  BackHandler(enabled = stack.routes.size > 1, onBack = pop)
  val openUnsupported: (String) -> Unit = { title -> stack.push { id -> Route.Unsupported(id, title) } }
  CompositionLocalProvider(LocalTextSelectionColors provides Fast.theme.textSelectionColors) {
    val route = stack.top
    holder.SaveableStateProvider(route.id) {
      when (route) {
        is Route.Pair ->
          PairScreen(
            pairings,
            initialLink = route.link,
            pairImmediately = BuildConfig.LAUNCH_AUTOMATION && route.link != null,
            onPaired = {
              if (stack.top == route) {
                replaceAll { id -> Route.Home(id) }
                if (newThreadAfterPair) {
                  newThreadAfterPair = false
                  stack.push { id -> Route.NewThread(id) }
                }
              }
            },
            onBack = if (stack.routes.size > 1) pop else null,
          )
        is Route.Home ->
          HomeScreen(
            core,
            warm,
            homeList,
            onOpen = openThread,
            onOpenUnsupported = openUnsupported,
            onPair = { stack.push { id -> Route.Pair(id) } },
            onOpenArchived = { stack.push { id -> Route.Archived(id) } },
            onNewThread = { stack.push { id -> Route.NewThread(id) } },
            onSettings = { stack.push { id -> Route.Settings(id) } },
          )
        is Route.Thread ->
          ThreadScreen(
            core,
            warm,
            route,
            fronts,
            autoSend = pendingSend?.takeIf { it.thread == route.ref }?.text,
            onAutoSendConsumed = { if (pendingSend?.thread == route.ref) pendingSend = null },
            onBack = pop,
            onOpenUnsupported = openUnsupported,
            onPush = stack::push,
            onOpenThread = openThread,
          )
        is Route.NewThread ->
          NewThreadScreen(
            core,
            warm,
            route,
            shares,
            onBack = pop,
            onStarted = { ref ->
              if (stack.top == route) {
                pop()
                openThread(ref)
              }
            },
          )
        is Route.Unsupported -> UnsupportedScreen(route.title, onBack = pop)
        is Route.HostNotPaired -> HostNotPairedScreen(onBack = pop)
        is Route.Archived -> ArchivedScreen(core, onBack = pop)
        is Route.Settings ->
          SettingsScreen(
            core,
            onBack = pop,
            onOpenHost = { environment -> stack.push { id -> Route.Host(id, environment) } },
            onPair = { stack.push { id -> Route.Pair(id) } },
            onLicenses = { stack.push { id -> Route.Licenses(id) } },
          )
        is Route.Host ->
          HostScreen(
            core,
            route.environment,
            onBack = pop,
            onPair = { stack.push { id -> Route.Pair(id) } },
            onForgotten = { if (stack.top == route) pop() },
          )
        is Route.Licenses -> LicensesScreen(onBack = pop)
        is Route.Files -> FilesScreen(core, route, onOpen = { path -> stack.push { id -> Route.File(id, route.workspace, path, route.project) } }, onBack = pop)
        is Route.File -> FileScreen(core, route, onBack = pop)
      }
    }
  }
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
  Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    EmptyState(title, detail, Modifier.align(Alignment.Center)) {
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
private fun HostNotPairedScreen(onBack: () -> Unit) {
  Column(Modifier.fillMaxSize().background(Fast.colors.header)) {
    AppBar(title = "Thread unavailable", subtitle = null, onBack = onBack)
    Box(Modifier.weight(1f).fillMaxWidth().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.navigationBars)) {
      EmptyState(
        "Host not paired",
        "This link opens a thread on a host that is not paired with this device. Pair that host, then open the link again.",
        Modifier.align(Alignment.Center),
      )
    }
  }
}
