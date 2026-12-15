package dev.deepu.fast.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import dev.deepu.fast.app.home.HomeScreen
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.thread.ComposeTranscript
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.app.web.WebScreen
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.Startup
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

private val transcriptRenderer = ComposeTranscript

@Composable
fun FastAppRoot(client: FastClient, launches: StateFlow<LaunchRequest>, onResetLocalData: () -> Unit) {
  val startup by client.startup.collectAsState()
  ReportDrawnWhen { startup !is Startup.Loading }
  when (val current = startup) {
    Startup.Ready -> {}
    Startup.Loading -> {
      Box(Modifier.fillMaxSize().background(Fast.colors.screen))
      return
    }
    is Startup.Failed -> {
      StartupFailed(current.reason, onResetLocalData)
      return
    }
  }
  val initial = remember { launches.value }
  var handled by rememberSaveable { mutableLongStateOf(if (initial.pairingUrl != null) initial.seq - 1 else initial.seq) }
  val stack =
    rememberSaveable(saver = BackStack.Saver) {
      val environment = client.environments.value.firstOrNull()
      val base = if (environment == null) Route.Pair("0") else Route.Home("0")
      val thread = initial.thread ?: initial.fakeThreadId?.let { id -> environment?.let { ThreadRef(it.id, ThreadId(id)) } }
      val opened = if (environment != null && thread != null) listOf(base, Route.Thread("1", thread)) else listOf(base)
      BackStack(opened, opened.size.toLong())
    }
  var pendingAutoSend by rememberSaveable { mutableStateOf(initial.autoSend) }
  val holder = rememberSaveableStateHolder()
  val replaceAll: (make: (String) -> Route) -> Unit = { make -> stack.replaceAll(make).forEach(holder::removeState) }
  LaunchedEffect(Unit) {
    launches.collect { request ->
      val pairingUrl = request.pairingUrl
      val thread = request.thread
      if (request.seq <= handled) return@collect
      handled = request.seq
      when {
        pairingUrl != null ->
          if (stack.routes.size == 1 && stack.top is Route.Pair) replaceAll { id -> Route.Pair(id, pairingUrl) }
          else stack.push { id -> Route.Pair(id, pairingUrl) }
        thread != null -> {
          val top = stack.top
          if (!(top is Route.Thread && top.ref == thread)) {
            replaceAll { id -> Route.Home(id) }
            stack.push { id -> Route.Thread(id, thread) }
          }
        }
      }
    }
  }
  val homeList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val pop: () -> Unit = {
    val leaving = stack.top.id
    if (stack.pop()) holder.removeState(leaving)
  }
  BackHandler(enabled = stack.routes.size > 1, onBack = pop)
  val selection = TextSelectionColors(Fast.colors.primary, Fast.colors.selection)
  val openWeb: (EnvironmentId, String, String) -> Unit = { environment, path, title ->
    stack.push { id -> Route.Web(id, environment, path, title) }
  }
  CompositionLocalProvider(LocalTextSelectionColors provides selection) {
    val route = stack.top
    holder.SaveableStateProvider(route.id) {
      when (route) {
        is Route.Pair ->
          PairScreen(
            client,
            initialLink = route.link,
            pairImmediately = BuildConfig.LAUNCH_AUTOMATION && route.link != null,
            onPaired = { replaceAll { id -> Route.Home(id) } },
            onBack = if (stack.routes.size > 1) pop else null,
          )
        is Route.Home ->
          HomeScreen(
            client,
            homeList,
            onOpen = { ref -> stack.push { id -> Route.Thread(id, ref) } },
            onOpenWeb = openWeb,
            onPair = { stack.push { id -> Route.Pair(id) } },
          )
        is Route.Thread ->
          ThreadScreen(
            client,
            route.ref,
            transcriptRenderer,
            autoSend = pendingAutoSend,
            onAutoSendConsumed = { pendingAutoSend = null },
            onBack = pop,
            onOpenWeb = { path, title -> openWeb(route.ref.environmentId, path, title) },
          )
        is Route.Web -> WebScreen(client, route.environmentId, route.path, route.title, onBack = pop)
      }
    }
  }
}

@Composable
private fun StartupFailed(reason: String, onReset: () -> Unit) {
  var confirming by rememberSaveable { mutableStateOf(false) }
  Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    EmptyState("Could not open local data", reason, Modifier.align(Alignment.Center)) {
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
