package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Timestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

data class PromptRun(
  val id: RunId,
  val status: RunStatus,
  val startedAt: Timestamp,
  val active: Boolean = false,
  val pendingRequest: Boolean = false,
)

fun offeredPromptSuggestion(suggestion: PromptSuggestion?, latestRun: PromptRun?, runs: RecordMap<Run>): PromptSuggestion? {
  if (suggestion == null || latestRun == null || latestRun.active || latestRun.pendingRequest) return null
  if (latestRun.status == RunStatus.Completed) {
    return suggestion.takeIf { it.runId == latestRun.id && !runs.any { run -> run.status.isExecuting } }
  }
  if (latestRun.status != RunStatus.RolledBack &&
    !(latestRun.status == RunStatus.Cancelled && !latestRun.startedAt.isPresent)) return null

  val skipped = runs[latestRun.id.value] ?: return null
  if (skipped.status != RunStatus.RolledBack && !(skipped.status == RunStatus.Cancelled && skipped.neverStarted)) return null
  var latest: Run? = null
  runs.forEach { run ->
    if (run.neverStarted || run.status == RunStatus.RolledBack) return@forEach
    val previous = latest
    if (previous == null || run.end > previous.end || (run.end == previous.end && run.ordinal > previous.ordinal)) latest = run
  }
  return suggestion.takeIf { latest?.status == RunStatus.Completed && latest?.id == it.runId }
}

private val Run.end get() = if (completedAt.isPresent) completedAt.epochMs else Long.MAX_VALUE

internal val whileObserved = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)

class PromptSuggestionStore internal constructor(scope: CoroutineScope, offers: Flow<PromptSuggestion?>) {
  private val hidden = MutableStateFlow(emptySet<RunId>())

  val suggestion = combine(offers, hidden) { offer, excluded ->
    offer?.takeUnless { it.runId in excluded }
  }.stateIn(scope, whileObserved, null)

  fun dismiss(runId: RunId) {
    hidden.update { it + runId }
  }

  fun sentOverSuggestion(runId: RunId) {
    hidden.update { it + runId }
  }

  fun send(offer: PromptSuggestion, submit: (String) -> Boolean): Boolean {
    if (suggestion.value != offer) return false
    val previous = hidden.value
    if (offer.runId in previous || !hidden.compareAndSet(previous, previous + offer.runId)) return false
    var accepted = false
    try {
      accepted = submit(offer.text)
      return accepted
    } finally {
      if (!accepted) hidden.update { it - offer.runId }
    }
  }
}
