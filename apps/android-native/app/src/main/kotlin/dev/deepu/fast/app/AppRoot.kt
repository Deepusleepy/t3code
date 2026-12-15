package dev.deepu.fast.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import dev.deepu.fast.app.home.HomeScreen
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.thread.ComposeTranscript
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.app.web.WebScreen
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef

private val transcriptRenderer = ComposeTranscript

@Composable
fun FastAppRoot(client: FastClient, launch: LaunchRequest) {
  val stack =
    rememberSaveable(saver = BackStack.Saver) {
      val environment = client.environments.value.firstOrNull()
      val base = if (environment == null) Route.Pair("0") else Route.Home("0")
      val opened =
        if (environment != null && launch.threadId != null) {
          listOf(base, Route.Thread("1", ThreadRef(environment.id, ThreadId(launch.threadId))))
        } else listOf(base)
      BackStack(opened, opened.size.toLong())
    }
  var pendingAutoSend by rememberSaveable { mutableStateOf(launch.autoSend) }
  val homeList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
  val holder = rememberSaveableStateHolder()
  val pop: () -> Unit = {
    val leaving = stack.top.id
    if (stack.pop()) holder.removeState(leaving)
  }
  BackHandler(enabled = stack.routes.size > 1, onBack = pop)
  val selection = TextSelectionColors(Fast.colors.primary, Fast.colors.selection)
  val openWeb: (String, String) -> Unit = { path, title ->
    val environment = client.environments.value.firstOrNull()
    if (environment != null) stack.push { id -> Route.Web(id, environment.id, path, title) }
  }
  CompositionLocalProvider(LocalTextSelectionColors provides selection) {
    val route = stack.top
    holder.SaveableStateProvider(route.id) {
      when (route) {
        is Route.Pair ->
          PairScreen(
            client,
            onPaired = { stack.replaceAll { id -> Route.Home(id) } },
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
            onOpenWeb = { path, title -> stack.push { id -> Route.Web(id, route.ref.environmentId, path, title) } },
          )
        is Route.Web -> WebScreen(client, route.environmentId, route.path, route.title, onBack = pop)
      }
    }
  }
}
