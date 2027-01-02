package dev.deepu.fast.app.thread

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.deepu.fast.app.actions.Bar
import dev.deepu.fast.app.actions.BarButton
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal fun ThreadAnchor.matches(row: FeedRow): Boolean = when (this) {
  is ThreadAnchor.Message -> when (row) {
    is UserMessageRow -> row.messageId == id
    is AssistantMessageRow -> row.messageId == id
    else -> false
  }
  is ThreadAnchor.Item -> when (row) {
    is WorkGroupRow -> row.entries.any { it.itemId == id }
    is PlanRow -> row.itemId == id
    is SubagentRow -> row.itemId == id
    is NoticeRow -> row.itemId == id
    is ErrorRow -> row.itemId == id
    is ReasoningRow -> row.itemId == id
    is UnsupportedRow -> row.itemId == id
    else -> false
  }
}

private const val PAGE_BUDGET = 4

internal class Location {
  var frozen by mutableStateOf<ThreadModel?>(null)
  var target by mutableStateOf<String?>(null)
  var missing by mutableStateOf(false)
  var attempt by mutableIntStateOf(0)
}

@Composable
internal fun locate(
  anchor: ThreadAnchor,
  handle: ThreadHandle,
  transcript: TranscriptHandle,
  toggles: MutableSetHolder,
  expanded: MutableSetHolder,
  consume: () -> Unit,
): Location {
  val state = remember(handle, anchor) { Location() }
  val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
  val active = lifecycle.isAtLeast(Lifecycle.State.STARTED)
  val finish by rememberUpdatedState(consume)
  var pages by rememberSaveable(state.attempt) { mutableIntStateOf(0) }
  LaunchedEffect(handle, active) {
    if (active) {
      snapshotFlow { transcript.list.isScrollInProgress }.first { it }
      finish()
    }
  }
  LaunchedEffect(handle, anchor, state.attempt, active) {
    if (!active) return@LaunchedEffect
    state.missing = false
    val found = withTimeoutOrNull(25_000) {
      val row = state.find(anchor, handle, toggles, { pages < PAGE_BUDGET }, { pages++ }) ?: return@withTimeoutOrNull false
      if (row is WorkGroupRow && anchor is ThreadAnchor.Item) expanded.value += setOf(row.key, "entry:" + anchor.id.value)
      else if (row is ReasoningRow || row is UserMessageRow) expanded.value += row.key
      state.target = row.key
      withFrameNanos { }
      snapshotFlow { transcript.list.layoutInfo.visibleItemsInfo.any { it.key == row.key } }.first { it }
      true
    }
    if (found == true) finish() else {
      state.target = null
      state.missing = true
    }
  }
  return state
}

private suspend fun Location.find(
  anchor: ThreadAnchor,
  handle: ThreadHandle,
  toggles: MutableSetHolder,
  canPage: () -> Boolean,
  usedPage: () -> Unit,
): FeedRow? {
  val model = handle.model
  var current = model.first { it.status != ThreadStatus.Opening && it.status != ThreadStatus.Syncing && it.status != ThreadStatus.Recovering }
  val session = current.confirmedSession
  val initial = toggles.value
  handle.folds(initial)
  current = model.first { next ->
    next.confirmedSession !== session || next.rows.none { row ->
      row is RunFoldRow && row.open != ((row.kind == FoldKind.Working || row.kind == FoldKind.Pending) xor (row.key in initial))
    }
  }
  val inspected = HashSet<String>()
  while (current.confirmedSession === session) {
    current.rows.firstOrNull(anchor::matches)?.let { return it }
    val closed = current.rows.filterIsInstance<RunFoldRow>().filter { !it.open && inspected.add(it.key) }.map { it.key }.toSet()
    if (closed.isNotEmpty()) {
      frozen = current
      val original = toggles.value
      try {
        handle.folds(original.flip(closed))
        val probe = model.first { next -> next.confirmedSession !== session || next.rows.none { it is RunFoldRow && it.key in closed && !it.open } }
        if (probe.confirmedSession !== session) return null
        val match = probe.rows.firstOrNull(anchor::matches)
        val fold = match?.foldKey
        if (fold != null && fold in closed) toggles.value = original.flip(setOf(fold))
        handle.folds(toggles.value)
        current = model.first { next ->
          next.confirmedSession !== session || next.rows.none { it is RunFoldRow && it.key in closed && it.open != (it.key == fold) }
        }
      } finally {
        handle.folds(toggles.value)
        frozen = null
      }
      continue
    }
    if (current.status != ThreadStatus.Current || current.older == OlderHistory.None || !canPage()) return null
    if (current.older != OlderHistory.Loading) {
      usedPage()
      val first = current.rows.firstOrNull()?.key
      handle.loadOlder()
      current = model.first { next ->
        next.confirmedSession !== session || next.older != current.older || next.rows.firstOrNull()?.key != first
      }
    }
    if (current.older == OlderHistory.Loading) current = model.first { it.older != OlderHistory.Loading || it.confirmedSession !== session }
    if (current.older == OlderHistory.Failed) return null
    inspected.clear()
  }
  return null
}

internal fun Set<String>.flip(keys: Set<String>): Set<String> = (this - keys) + (keys - this)

@Composable
@NonRestartableComposable
internal fun LocationNotice(location: Location, more: Boolean, modifier: Modifier, onClose: () -> Unit) {
  Bar(if (location.missing) "Message not found in loaded activity" else "Finding message…", modifier) {
    if (location.missing && more) BarButton("Load more") { location.attempt++ }
    BarButton(if (location.missing) "Dismiss" else "Cancel", onClose)
  }
}
