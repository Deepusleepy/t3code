package dev.deepu.fast.app.inbox

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class InboxRequest(val row: ThreadListRow, val signal: WaitingSignal) {
  val key = signal.owner.inboxKey() + when {
    signal.request != null -> "/request/${signal.request?.id?.value}"
    signal.guestCount > 0 -> "/guest"
    else -> "/task/${signal.taskId.orEmpty()}"
  }
}

internal fun ThreadRef.inboxKey() = "${environmentId.value.length}:${environmentId.value}/${threadId.value.length}:${threadId.value}"

internal data class InboxItems(
  val waiting: List<InboxRequest>,
  val failed: List<ThreadListRow>,
  val asked: List<InboxRequest>,
  val finished: List<ThreadListRow>,
) {
  val badge = waiting.sumOf { maxOf(1, it.signal.guestCount) }
}

internal fun inboxItems(
  rows: List<ThreadListRow>,
  enabled: Set<EnvironmentId>,
  live: Map<ThreadRef, List<RequestCard>> = emptyMap(),
): InboxItems {
  val requests = mutableListOf<InboxRequest>()
  val failed = mutableListOf<ThreadListRow>()
  val finished = mutableListOf<ThreadListRow>()
  for (row in rows) {
    if (row.ref.environmentId !in enabled || row.section == ThreadListSection.Settled) continue
    when (val attention = row.attention) {
      is Attention.Result -> if (attention.failed) failed.add(row) else if (row.unread) finished.add(row)
      is Attention.Waiting -> for (signal in attention.signals) {
        if (signal.owner.environmentId !in enabled) continue
        val cards = live[signal.owner]
        if (cards == null || signal.cardId == null) {
          if (signal.request?.kind !in ignoredKinds) requests.add(InboxRequest(row, signal))
          continue
        }
        for (card in cards) {
          if (card is WaitingCard && card.request != signal.cardId) continue
          val request = if (card.request == signal.cardId) signal.request else PendingRequest(
            card.request, if (card is QuestionCard) RequestKind.UserInput else RequestKind.Command,
            signal.at, blocking = card !is QuestionCard || !card.dismissible,
          )
          requests.add(InboxRequest(row, signal.copy(request = request)))
        }
      }
      null -> Unit
    }
  }
  val (waiting, asked) = requests.distinctBy { it.key }.sortedBy { it.signal.at }.partition { it.signal.blocking }
  return InboxItems(waiting, failed, asked, finished)
}

private val ignoredKinds = setOf(RequestKind.Unknown, RequestKind.DynamicToolCall, RequestKind.AuthRefresh)

@Composable
internal fun rememberInboxItems(core: T3Core, list: ThreadListModel, hosts: List<EnvironmentModel>, visible: Boolean): InboxItems {
  val enabled = remember(hosts) { hosts.mapTo(mutableSetOf()) { it.id } }
  if (!visible) return remember(list, enabled) { inboxItems(list.attention, enabled) }
  val live = remember(core) { mutableStateMapOf<ThreadRef, List<RequestCard>>() }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val owners = remember(list, enabled) {
    list.waiting.filter { it.ref.environmentId in enabled }.flatMap { row ->
      (row.attention as Attention.Waiting).signals.filter { it.cardId != null && it.owner.environmentId in enabled }
        .map { InboxRequest(row, it) }
    }.distinctBy { it.signal.owner }
  }
  for ((row, signal) in owners) key(signal.owner) {
    LaunchedEffect(core, lifecycle, row.ref, signal.owner) {
      lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        val ask = if (signal.request?.kind == RequestKind.UserInput) ChildAsk.Input else ChildAsk.Approval
        val owner = AskingChild(signal.owner, signal.childTitle ?: row.title.orEmpty(), ChildKind.Subagent, ask, signal.request)
        val reader = core.childRequests(row.ref, owner) ?: return@repeatOnLifecycle
        try {
          reader.model.map { model -> model.requests.takeIf { model.status == ThreadStatus.Current } }
            .distinctUntilChanged().collect { if (it == null) live.remove(signal.owner) else live[signal.owner] = it }
        } finally {
          reader.close()
          live.remove(signal.owner)
        }
      }
    }
  }
  return remember(list, enabled, live) { derivedStateOf { inboxItems(list.attention, enabled, live) } }.value
}

internal fun PullRequestEntry.inboxReason(): String? = when {
  state != PullRequestState.Open -> null
  viewerReviewRequested -> "Review requested"
  viewer.isNullOrBlank() || !viewer.equals(author?.login, true) -> null
  checksState == ChecksState.Failing -> "Checks failing"
  mergeability.equals("conflicting", true) -> "Conflicts with $baseBranch"
  reviewDecision == ReviewDecision.ChangesRequested -> "Changes requested"
  reviewDecision == ReviewDecision.Approved && checksState == ChecksState.Passing -> "Ready to merge"
  else -> null
}
