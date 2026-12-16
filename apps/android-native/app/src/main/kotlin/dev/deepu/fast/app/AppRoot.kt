package dev.deepu.fast.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import dev.deepu.fast.app.home.HomeScreen
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.thread.ThreadScreen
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
import dev.deepu.fast.core.runtime.StartupNotice
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

@Composable
fun FastAppRoot(core: T3Core, fronts: IntState, launches: StateFlow<LaunchRequest>) {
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
      StartupFailed(current.reason, onReset = { scope.launch { core.reset() } })
      return
    }
  }
  val notice = (startup as? Startup.Ready)?.notice
  if (notice != null) {
    StartupNoticeScreen(notice, onAcknowledge = { core.acknowledge(notice) })
    return
  }
  val warm = remember(core) { WarmHandles(core) }
  val initial = remember { launches.value }
  val startThread = remember { if (initial.pairingUrl == null) initial.destination(core.environments.value) else null }
  var handled by rememberSaveable { mutableLongStateOf(if (startThread != null) initial.seq else NO_LAUNCH_HANDLED) }
  val stack =
    rememberSaveable(saver = BackStack.Saver) {
      val base = if (core.environments.value.isEmpty()) Route.Pair("0") else Route.Home("0")
      val opened = listOfNotNull(base, startThread?.let { Route.Thread("1", it) })
      BackStack(opened, opened.size.toLong())
    }
  var pendingSend by rememberSaveable(saver = PendingSend.Saver) { mutableStateOf(startThread?.let { PendingSend.of(it, initial.autoSend) }) }
  val holder = rememberSaveableStateHolder()
  val replaceAll: (make: (String) -> Route) -> Unit = { make -> stack.replaceAll(make).forEach(holder::removeState) }
  LaunchedEffect(stack.top.id) { warm.clear() }
  LaunchedEffect(Unit) {
    launches.collectLatest { request ->
      if (request.seq <= handled) return@collectLatest
      val pairingUrl = request.pairingUrl
      if (pairingUrl != null) {
        handled = request.seq
        if (stack.routes.size == 1 && stack.top is Route.Pair) replaceAll { id -> Route.Pair(id, pairingUrl) }
        else stack.push { id -> Route.Pair(id, pairingUrl) }
        return@collectLatest
      }
      if (!request.opensThread) {
        handled = request.seq
        return@collectLatest
      }
      val thread = core.environments.mapNotNull(request::destination).first()
      handled = request.seq
      pendingSend = PendingSend.of(thread, request.autoSend)
      val top = stack.top
      if (!(top is Route.Thread && top.ref == thread)) {
        replaceAll { id -> Route.Home(id) }
        stack.push { id -> Route.Thread(id, thread) }
      }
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
            core,
            initialLink = route.link,
            pairImmediately = BuildConfig.LAUNCH_AUTOMATION && route.link != null,
            onPaired = { replaceAll { id -> Route.Home(id) } },
            onBack = if (stack.routes.size > 1) pop else null,
          )
        is Route.Home ->
          HomeScreen(
            core,
            warm,
            homeList,
            onOpen = { ref -> stack.push { id -> Route.Thread(id, ref) } },
            onOpenUnsupported = openUnsupported,
            onPair = { stack.push { id -> Route.Pair(id) } },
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
          )
        is Route.Unsupported -> UnsupportedScreen(route.title, onBack = pop)
      }
    }
  }
}

private const val NO_LAUNCH_HANDLED = 0L

private fun LaunchRequest.destination(environments: List<EnvironmentModel>): ThreadRef? {
  val thread = thread
  if (thread != null) return thread.takeIf { environments.any { it.id == thread.environmentId } }
  val id = fakeThreadId ?: return null
  return environments.firstOrNull()?.let { ThreadRef(it.id, ThreadId(id)) }
}

private val LaunchRequest.opensThread: Boolean
  get() = thread != null || fakeThreadId != null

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
private fun StartupFailed(reason: StartupFailure, onReset: () -> Unit) {
  var confirming by rememberSaveable(reason) { mutableStateOf(false) }
  val (title, detail) =
    when (reason) {
      StartupFailure.StorageUnopenable -> "Could not open local data" to "The data saved on this device could not be read."
      StartupFailure.ResetIncomplete -> "Reset did not finish" to "Some local data could not be removed. Reset again to finish."
    }
  Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    EmptyState(title, detail, Modifier.align(Alignment.Center)) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 3)) {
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
private fun StartupNoticeScreen(notice: StartupNotice, onAcknowledge: () -> Unit) {
  val (title, detail) =
    when (notice) {
      StartupNotice.LegacyDataUnreadable ->
        "Saved hosts could not be read" to "The hosts and unsent messages saved by the previous version could not be read. Pair your hosts again."
      StartupNotice.LegacyDataDelayed ->
        "Saved hosts were not read" to "Your saved hosts could not be read this time. They will be tried again next time the app starts."
    }
  Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    EmptyState(title, detail, Modifier.align(Alignment.Center)) {
      FastButton("Continue", ButtonTone.Primary, onClick = onAcknowledge)
    }
  }
}
