package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Timestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive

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

internal class PromptSuggestionExclusions {
  private val maxThreads = 128
  private val maxRuns = 32
  private val hidden = MutableStateFlow(emptyMap<ThreadId, List<RunId>>())
  private val sending = MutableStateFlow(emptySet<Pair<ThreadId, RunId>>())

  fun runs(thread: ThreadId) = hidden.map { it[thread].orEmpty() }.distinctUntilChanged()

  fun exclude(thread: ThreadId, run: RunId) {
    hidden.update { all ->
      val runs = all[thread].orEmpty()
      if (run in runs) return@update all
      val others = all - thread
      val retained = if (others.size >= maxThreads) others - others.keys.first() else others
      retained + (thread to (runs + run).takeLast(maxRuns))
    }
  }

  fun send(thread: ThreadId, run: RunId, submit: () -> Boolean): Boolean {
    val key = thread to run
    if (key in sending.getAndUpdate { it + key }) return false
    try {
      if (run in hidden.value[thread].orEmpty() || !submit()) return false
      exclude(thread, run)
      return true
    } finally {
      sending.update { it - key }
    }
  }
}

internal class PromptOffer(val suggestion: PromptSuggestion, val current: () -> Boolean)

class PromptSuggestionStore internal constructor(
  private val scope: CoroutineScope,
  offers: Flow<PromptOffer?>,
  private val thread: ThreadId,
  private val exclusions: PromptSuggestionExclusions,
) {
  private val active = offers.stateIn(scope, whileObserved, null)

  val suggestion = combine(active, exclusions.runs(thread)) { offer, excluded ->
    offer?.suggestion?.takeUnless { it.runId in excluded }
  }.stateIn(scope, whileObserved, null)

  fun dismiss(runId: RunId) {
    exclusions.exclude(thread, runId)
  }

  fun sentOverSuggestion(runId: RunId) {
    exclusions.exclude(thread, runId)
  }

  fun send(offer: PromptSuggestion, submit: (String) -> Boolean): Boolean {
    val shown = active.value ?: return false
    if (shown.suggestion != offer || suggestion.value != offer) return false
    return exclusions.send(thread, offer.runId) {
      scope.isActive && active.value === shown && shown.current() && submit(offer.text)
    }
  }
}
