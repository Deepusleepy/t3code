package dev.deepu.fast.app.inbox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.thread.CardStepper
import dev.deepu.fast.app.thread.RequestCardView
import dev.deepu.fast.app.thread.rememberPendingCardStates
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.SeenBatch
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class Selected(
  val parent: ThreadRef,
  val owner: ThreadRef,
  val originId: RuntimeRequestId,
  val displayedId: RuntimeRequestId = originId,
) {
  fun matches(signal: WaitingSignal) = owner == signal.owner && originId == signal.cardId
}

@Stable
internal class InboxBatch(private val scope: CoroutineScope) {
  var sending by mutableStateOf(false)
    private set
  var failed by mutableIntStateOf(0)
    private set

  fun markSeen(core: T3Core, list: ThreadListModel) {
    if (sending) return
    val batch = SeenBatch(list)
    sending = true
    failed = 0
    scope.launch {
      try {
        failed = batch.send(core)
      } finally {
        sending = false
      }
    }
  }
}

@Composable
internal fun rememberInboxBatch(): InboxBatch {
  val scope = rememberCoroutineScope()
  return remember(scope) { InboxBatch(scope) }
}

@Composable
internal fun InboxScreen(
  core: T3Core,
  list: ThreadListModel,
  hosts: List<EnvironmentModel>,
  state: LazyListState,
  batch: InboxBatch,
  shrink: BarShrink,
  bottom: Dp,
  open: (ThreadRef) -> Unit,
  back: () -> Unit,
) {
  val theme = Fast.theme
  val sending = batch.sending
  val failed = batch.failed
  var selection by remember { mutableStateOf<Selected?>(null) }
  val selected = selection
  val waiting = selected?.let { choice -> list.waiting.firstOrNull { it.ref == choice.parent }?.attention as? Attention.Waiting }
  if (selected != null && waiting?.signals?.any(selected::matches) != true) {
    SideEffect { selection = null }
  }
  BackHandler { if (selection == null) back() else selection = null }
  val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
  val active = lifecycle.isAtLeast(Lifecycle.State.STARTED)
  val stale = hosts.count { host ->
    key(host.id) {
      core.shell(host.id)?.let { shell ->
        remember(shell) { shell.map { it.confirmedSession == null }.distinctUntilChanged() }
          .collectAsStateWithLifecycle(shell.value.confirmedSession == null).value
      } ?: true
    }
  }
  val notice = when {
    hosts.isEmpty() -> "No computers paired"
    stale == hosts.size -> "Offline · Showing saved activity"
    stale > 0 -> "Some computers are offline · Activity may be incomplete"
    else -> null
  }
  val results = remember(list) { list.attention.drop(list.waiting.size).partition { (it.attention as Attention.Result).failed } }
  LazyColumn(
    Modifier.fillMaxSize().imePadding().nestedScroll(shrink),
    state = state,
    contentPadding = PaddingValues(start = theme.space.gutter, end = theme.space.gutter, bottom = bottom + theme.space.gutter),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
  ) {
    if (notice != null) item { Txt(notice, theme.type.label, theme.colors.foregroundMuted) }
    if (list.attention.isEmpty()) item {
      if (notice == null) EmptyState("Nothing waiting on you", "Approvals, questions and new results show up here.", Modifier.fillMaxWidth())
      else EmptyState("No saved activity", "Connect to check for new requests and results.", Modifier.fillMaxWidth())
    }
    if (list.waiting.isNotEmpty()) {
      item(key = "waiting") { DividerHeader("Waiting on you") }
      items(list.waiting, key = { it.inboxKey() }) { row ->
        InboxCard(row, open) {
          WaitingRequests(core, row, selected, active, open) { selection = it }
        }
      }
    }
    if (failed > 0) item { Txt("Couldn’t confirm $failed. Check your connections and try again.", theme.type.label, theme.colors.dangerForeground) }
    for ((title, rows) in listOf("Failed & unseen" to results.first, "Finished since you looked" to results.second)) {
      if (rows.isEmpty()) continue
      item(key = title) { DividerHeader(title) }
      items(rows, key = { it.inboxKey() }) { row ->
        val result = row.attention as Attention.Result
        InboxCard(row, open) {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Txt(Format.relative(result.at.epochMs, LocalTicker.current.coarse.value), theme.type.labelTnum, theme.colors.foregroundMuted, Modifier.weight(1f))
            FastButton("Mark seen", ButtonTone.Secondary, { core.perform(row.ref, ThreadCommand.MarkSeen(result)) }, enabled = !sending)
          }
        }
      }
    }
  }
}

@Composable
internal fun WaitingRequests(
  core: T3Core,
  row: ThreadListRow,
  selected: Selected?,
  active: Boolean,
  open: (ThreadRef) -> Unit,
  select: (Selected?) -> Unit,
) {
  val theme = Fast.theme
  for (signal in (row.attention as Attention.Waiting).signals) {
    val cardId = signal.cardId
    val expanded = selected != null && selected.parent == row.ref && selected.matches(signal)
    val label = when {
      signal.guestCount > 0 -> if (signal.guestCount == 1) "Guest message" else "${signal.guestCount} guest messages"
      cardId == null -> "Needs your attention"
      !signal.blocking -> "Asked while working"
      signal.request?.kind == RequestKind.UserInput -> "Question"
      else -> "Approval"
    }
    Row(
      Modifier.fillMaxWidth().tap {
        if (cardId == null) open(signal.owner) else select(if (expanded) null else Selected(row.ref, signal.owner, cardId))
      }.heightIn(min = theme.size.touch),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(theme.space.unit),
    ) {
      val who = signal.childTitle?.let { "$it · " }.orEmpty()
      Txt(who + label, theme.type.footnoteMedium, if (signal.blocking) theme.colors.primaryText else theme.colors.foregroundMuted, Modifier.weight(1f))
      if (signal.at.isPresent) Txt(Format.relative(signal.at.epochMs, LocalTicker.current.coarse.value), theme.type.labelTnum, theme.colors.foregroundMuted)
      Icon(if (expanded) Glyphs.ChevronUp else if (cardId == null) Glyphs.ChevronRight else Glyphs.ChevronDown, theme.colors.icon, theme.size.iconStatus)
    }
    if (expanded && active) key(selected.parent, selected.owner, selected.originId) {
      RequestDetails(core, selected, signal.childTitle, select)
      if (signal.owner != row.ref) FastButton("Open child thread", ButtonTone.Secondary, { open(signal.owner) })
    }
  }
}

private fun ThreadListRow.inboxKey() = "thread:${ref.environmentId.value.length}:${ref.environmentId.value}${ref.threadId.value}"

@Composable
private fun InboxCard(row: ThreadListRow, open: (ThreadRef) -> Unit, body: @Composable () -> Unit) {
  val theme = Fast.theme
  Column(
    Modifier.fillMaxWidth().background(theme.colors.card, theme.radius.cardShape).padding(theme.space.cardPad),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    Column(Modifier.fillMaxWidth().tap { open(row.ref) }.heightIn(min = theme.size.touch)) {
      Txt(row.displayTitle(), theme.type.bodyMedium, theme.colors.foreground, maxLines = 2)
      val computer = LocalHostLabels.current[row.ref.environmentId] ?: row.environmentLabel
      Txt(listOfNotNull(row.projectTitle, computer).filter(String::isNotBlank).joinToString(" · "), theme.type.label, theme.colors.foregroundMuted, maxLines = 1)
    }
    body()
  }
}

private class Detail(val handle: ThreadHandle) : RememberObserver {
  override fun onRemembered() = Unit
  override fun onForgotten() = handle.close()
  override fun onAbandoned() = handle.close()
}

@Composable
private fun RequestDetails(core: T3Core, target: Selected, childTitle: String?, select: (Selected?) -> Unit) {
  val handle = remember(core, target.owner) { Detail(core.thread(target.owner)) }.handle
  val model by handle.model.collectAsState()
  val cards = model.requests
  val shown = cards.firstOrNull { it.request == target.displayedId }
  if (model.status == ThreadStatus.Current && (shown == null || cards.none { it.request == target.originId })) {
    SideEffect { select(null) }
    return
  }
  val states = rememberPendingCardStates(cards, shown, model.status == ThreadStatus.Current)
  if (shown == null || model.status != ThreadStatus.Current) {
    val label = when (model.status) {
      ThreadStatus.Current, ThreadStatus.Opening, ThreadStatus.Syncing -> "Loading request…"
      else -> "Request unavailable · Open the thread to check"
    }
    Txt(label, Fast.type.label, Fast.colors.foregroundMuted)
    return
  }
  if (cards.size > 1) CardStepper(cards, shown) { select(target.copy(displayedId = it.request)) }
  states.SaveableStateProvider(shown.key) {
    RequestCardView(shown, model.status, childTitle, handle, null)
  }
}
