package dev.deepu.fast.app.inbox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.dock.tabContent
import dev.deepu.fast.app.home.SectionHeading
import dev.deepu.fast.app.home.groupRow
import dev.deepu.fast.app.pulls.StartAgent
import dev.deepu.fast.app.pulls.PullsDetail
import dev.deepu.fast.core.pulls.PullRequestsStore
import dev.deepu.fast.core.pulls.PullRequestsState
import dev.deepu.fast.core.pulls.PullRequestAggregator
import dev.deepu.fast.app.theme.Glyph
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
import dev.deepu.fast.core.actions.ActionPhase
import kotlinx.coroutines.flow.first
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

internal val inboxFolder = Glyph(
  "M2.1 16.35V7.5q0 -3.1 3.1 -3.1h3.17c1.05 0 1.42 .12 2.16 .94l.77 .86c.48 .52 .93 .66 1.7 .66h5.8q3.1 0 3.1 3.1v6.39q0 3.15 -3.1 3.15H5.2q-3.1 0 -3.1 -3.15z M2.1 9.56h19.8",
)
internal val inboxPeople = Glyph(
  "M5.8 8a3.2 3.2 0 1 0 6.4 0a3.2 3.2 0 1 0 -6.4 0 M3 19.5c.5 -3.2 3 -5 6 -5c3 0 5.5 1.8 6 5 M15.5 5.2a3.2 3.2 0 0 1 0 6 M17 14.7c2.2 .5 3.6 2.2 4 4.8",
)
internal val inboxRetry = Glyph("M20 12a8 8 0 1 1 -2.35 -5.66L20 8.7 M20 3.5v5.2h-5.2")
internal val inboxTextInset = 46.dp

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

  fun markSeen(core: T3Core, rows: List<ThreadListRow>, visibility: State<ThreadVisibility>) {
    if (sending) return
    sending = true
    failed = 0
    scope.launch {
      try {
        for (row in rows) {
          val result = row.attention as? Attention.Result ?: continue
          if (result.failed || core.threads.value.rowOf(row.ref, visibility.value)?.attention != result) continue
          if (core.shell(row.ref.environmentId)?.value?.confirmedSession == null) {
            failed++
            continue
          }
          val id = core.perform(row.ref, ThreadCommand.MarkSeen(result, bulk = true)) ?: continue
          val outcome = core.actions.first { it.of(id)?.phase != ActionPhase.Sending }.of(id)
          if (outcome?.phase is ActionPhase.Failed) failed++
        }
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

internal fun PullRequestsState.inboxDetail(hosts: List<EnvironmentModel>) =
  selected?.takeIf { detail -> hosts.any { it.id == detail.ref.environment } }

@Composable
internal fun InboxScreen(
  core: T3Core,
  items: InboxItems,
  visibility: ThreadVisibility,
  pulls: PullRequestsStore,
  feed: PullRequestsState,
  hosts: List<EnvironmentModel>,
  state: LazyListState,
  batch: InboxBatch,
  top: Dp,
  bottom: Dp,
  open: (ThreadRef) -> Unit,
  onStartAgent: StartAgent? = null,
  back: () -> Unit,
) {
  val currentVisibility = rememberUpdatedState(visibility)
  var selection by remember { mutableStateOf<Selected?>(null) }
  var resultKey by remember { mutableStateOf<String?>(null) }
  val actions by core.actions.collectAsStateWithLifecycle()
  val selected = selection
  if (selected != null) {
    fun matches(request: InboxRequest) = request.row.ref == selected.parent && selected.matches(request.signal)
    if (items.waiting.none(::matches) && items.asked.none(::matches)) SideEffect { selection = null }
  }
  val detail = feed.inboxDetail(hosts)
  BackHandler(enabled = detail == null) {
    if (selection == null && resultKey == null) back()
    else {
      selection = null
      resultKey = null
    }
  }
  LifecycleStartEffect(pulls) {
    pulls.open()
    onStopOrDispose { pulls.exit() }
  }
  val entries = remember(feed.sources, hosts) {
    val enabled = hosts.map { it.id }.toSet()
    PullRequestAggregator.rows(feed.sources.filter { it.environment in enabled })
      .mapNotNull { row -> row.entry.inboxReason()?.let { row.entry to it } }
      .sortedByDescending { it.first.viewerReviewRequested }
  }
  if (detail != null) {
    Column(Modifier.tabContent().fillMaxSize().padding(top = top, bottom = bottom)) {
      PullsDetail(pulls, detail, hosts.find { it.id == detail.ref.environment }?.label, null, onStartAgent) { env, id -> open(ThreadRef(env, id)) }
    }
    return
  }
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
  LazyColumn(
    Modifier.fillMaxSize().imePadding(),
    state = state, contentPadding = PaddingValues(top = top, bottom = bottom + 28.dp),
  ) {
    if (notice != null) item("notice", "notice") { Txt(notice, Fast.type.label, Fast.colors.foregroundMuted, Modifier.padding(horizontal = 16.dp)) }
    if (items.waiting.isEmpty() && items.failed.isEmpty() && items.asked.isEmpty() && items.finished.isEmpty() && entries.isEmpty()) item("empty", "empty") {
      if (notice == null) EmptyState("Nothing waiting on you", "Approvals, questions and new results show up here.", Modifier.fillMaxWidth())
      else EmptyState("No saved activity", "Connect to check for new requests and results.", Modifier.fillMaxWidth())
    }
    fun requests(title: String, requests: List<InboxRequest>) {
      if (requests.isEmpty()) return
      item(title, "heading") { SectionHeading(title, requests.size, first = notice == null && requests === items.waiting) }
      itemsIndexed(requests, key = { _, request -> request.key }, contentType = { _, _ -> "request" }) { index, request ->
        Column(Modifier.groupRow(index == 0, index == requests.lastIndex, inboxTextInset)) {
          WaitingRequest(core, request, selected, active, open) {
            resultKey = null
            selection = it
          }
        }
      }
    }
    fun results(title: String, rows: List<ThreadListRow>, finished: Boolean) {
      if (rows.isEmpty()) return
      item(title, "heading") {
        SectionHeading(title, rows.size) {
          if (finished) Pressable({ batch.markSeen(core, rows, currentVisibility) }, Modifier.heightIn(min = 48.dp), enabled = !batch.sending) {
            Txt(if (batch.sending) "Marking seen…" else "Mark all seen", Fast.type.inboxAction, Fast.colors.primaryText)
          }
        }
      }
      itemsIndexed(rows, key = { _, row -> row.resultKey() }, contentType = { _, _ -> "result" }) { index, row ->
        val key = row.resultKey()
        val expanded = key == resultKey
        Column(Modifier.groupRow(index == 0, index == rows.lastIndex, inboxTextInset)) {
          val result = row.attention as Attention.Result
          val summary = row.errorText?.takeIf { result.failed && it.isNotBlank() } ?: row.projectTitle
          InboxTitle(row.displayTitle(), summary, result.at.epochMs, expanded, if (finished) Glyphs.Check else inboxRetry) {
            selection = null
            resultKey = if (expanded) null else key
          }
          if (expanded) Row(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
            Action("Open thread", false) { open(row.ref) }
            if (finished) Action("Mark seen", true, !batch.sending) {
              if (core.threads.value.rowOf(row.ref, visibility)?.attention == result) core.perform(row.ref, ThreadCommand.MarkSeen(result))
            } else {
              val retrying = result.run?.let { actions.retrySetup(row.ref, it)?.isUnderWay } == true
              Retry(core, row, result, retrying, visibility)
            }
          }
        }
      }
    }
    requests("Waiting on you", items.waiting)
    results("Failed", items.failed, false)
    requests("Asked while working", items.asked)
    results("Finished", items.finished, true)
    if (batch.failed > 0) item("batch-error", "notice") { Txt("Couldn’t confirm ${batch.failed}. Check your connections and try again.", Fast.type.label, Fast.colors.dangerForeground) }
    if (entries.isNotEmpty()) {
      item("pulls", "heading") { SectionHeading("Actionable PRs", entries.size) }
      itemsIndexed(entries, key = { _, pair -> "pr:${pair.first.key.repositoryKey}#${pair.first.key.number}" }, contentType = { _, _ -> "pull" }) { index, (entry, reason) ->
        Box(Modifier.groupRow(index == 0, index == entries.lastIndex, inboxTextInset)) {
          InboxTitle(entry.title, "#${entry.key.number} · $reason · ${entry.key.repository}", entry.updatedAt.epochMs, null, Glyphs.PullRequest) {
            pulls.select(entry.ref)
          }
        }
      }
    }
  }
}

private fun ThreadListRow.resultKey() = "result:${ref.inboxKey()}"

@Composable
@NonRestartableComposable
internal fun InboxTitle(title: String, summary: String?, at: Long, expanded: Boolean?, glyph: Glyph, click: () -> Unit) {
  Row(Modifier.fillMaxWidth().fastClickable(FastPressFeedback.Row, onClick = click).semantics {
    if (expanded != null) stateDescription = if (expanded) "Expanded" else "Collapsed"
  }.heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 11.dp),
    Arrangement.spacedBy(12.dp), Alignment.Top) {
    Box(Modifier.size(20.dp, 23.dp), contentAlignment = Alignment.Center) {
      if (glyph == Glyphs.ComposeFrame) {
        Icon(glyph, Fast.colors.iconMuted, 20.dp, strokeWidth = 1.65f)
        Icon(Glyphs.ComposePencil, Fast.colors.iconMuted, 20.dp)
      } else Icon(glyph, Fast.colors.iconMuted, 20.dp, strokeWidth = 1.8f)
    }
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Txt(title, Fast.type.inboxTitle, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
        if (at > 0) Txt(Format.relative(at, LocalTicker.current.coarse.value), Fast.type.inboxMeta.copy(fontFeatureSettings = "tnum"), Fast.colors.foregroundMuted)
        Icon(when (expanded) { true -> Glyphs.ChevronUp; false -> Glyphs.ChevronDown; null -> Glyphs.ChevronRight }, Fast.colors.iconMuted, 19.dp, strokeWidth = 2.4f)
      }
      if (!summary.isNullOrBlank() && summary != title) Txt(summary, Fast.type.inboxMeta, Fast.colors.foregroundMuted, maxLines = if (expanded == true) Int.MAX_VALUE else 1)
    }
  }
}

@Composable
@NonRestartableComposable
private fun RowScope.Action(text: String, primary: Boolean, enabled: Boolean = true, click: () -> Unit) {
  val colors = Fast.colors
  Box(Modifier.weight(1f).clip(CircleShape).background(if (primary && enabled) colors.foreground else colors.cardAlt)
    .fastClickable(if (primary) FastPressFeedback.Strong else FastPressFeedback.Outline, enabled, click)
    .heightIn(min = 48.dp).padding(8.dp), contentAlignment = Alignment.Center) {
    Txt(text, Fast.type.inboxAction, if (!enabled) colors.foregroundMuted else if (primary) colors.screen else colors.foreground)
  }
}

@Composable
private fun RowScope.Retry(core: T3Core, row: ThreadListRow, result: Attention.Result, retrying: Boolean, visibility: ThreadVisibility) {
  val handle = remember(core, row.ref) { Detail(core.thread(row.ref)) }.handle
  val model by handle.model.collectAsStateWithLifecycle()
  val setup = model.setup?.takeIf { result.failed && it.run == result.run && it.stage.canRetry }
  Action("Retry", true, model.status == ThreadStatus.Current && setup != null && !retrying) {
    if (setup == null || handle.model.value !== model || core.threads.value.rowOf(row.ref, visibility)?.attention != result) return@Action
    val previous = core.actions.value.retrySetup(row.ref, setup.run)
    if (previous == null) core.perform(row.ref, ThreadCommand.RetrySetup(setup.run))
    else if (!previous.isUnderWay) core.retryAction(previous.id)
  }
}

@Composable
@NonRestartableComposable
internal fun WaitingRequest(
  core: T3Core,
  request: InboxRequest,
  selected: Selected?,
  active: Boolean,
  open: (ThreadRef) -> Unit,
  select: (Selected?) -> Unit,
) {
  val (row, signal) = request
  val cardId = signal.cardId
  val expanded = selected != null && selected.parent == row.ref && selected.matches(signal)
  val label = when {
    signal.guestCount > 0 -> if (signal.guestCount == 1) "Guest message" else "${signal.guestCount} guest messages"
    signal.request?.userOnly == true && cardId == null -> "Sign in or link account"
    cardId == null -> "Needs your attention"
    !signal.blocking -> "Asked while working"
    signal.request?.kind == RequestKind.UserInput -> "Question"
    else -> "Approval"
  }
  val who = signal.childTitle?.let { "$it · " }.orEmpty()
  val glyph = when {
    signal.guestCount > 0 -> inboxPeople
    signal.request?.userOnly == true && cardId == null -> Glyphs.Link
    else -> when (signal.request?.kind) {
      RequestKind.FileChange -> Glyphs.ComposeFrame
      RequestKind.FileRead -> inboxFolder
      RequestKind.Command -> Glyphs.Terminal
      RequestKind.UserInput -> Glyphs.Message
      RequestKind.AuthRefresh -> Glyphs.Link
      else -> Glyphs.Shield
    }
  }
  InboxTitle(row.displayTitle(), who + label, signal.at.epochMs, if (cardId == null) null else expanded, glyph) {
    if (cardId == null) open(signal.owner) else select(if (expanded) null else Selected(row.ref, signal.owner, cardId))
  }
  if (expanded && active) key(selected.parent, selected.owner, selected.originId) {
    Column(Modifier.padding(horizontal = 14.dp)) {
      RequestDetails(core, selected, signal.childTitle, select)
      Pressable({ open(signal.owner) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Txt("Open thread", Fast.type.inboxAction, Fast.colors.primaryText)
      }
    }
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
  val model by handle.model.collectAsStateWithLifecycle()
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
