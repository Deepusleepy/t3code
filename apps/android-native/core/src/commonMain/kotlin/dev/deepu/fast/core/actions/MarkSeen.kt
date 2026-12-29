package dev.deepu.fast.core.actions

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.effectiveRequest
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class SeenBatch(list: ThreadListModel) {
  private val targets = list.attention.mapNotNull { row ->
    (row.attention as? Attention.Result)?.let { row.ref to it }
  }.groupBy { it.first.environmentId }

  suspend fun send(core: T3Core): Int = deliver { ref, result ->
    val shell = core.shell(ref.environmentId)?.value
    if (shell?.confirmedSession == null) return@deliver Delivery.Unavailable
    val current = shell.state?.threads?.get(ref.threadId.value)
    if (current == null || current.effectiveRequest != null || ThreadListPresenter.resultOf(current) != result) return@deliver Delivery.Skipped
    val id = core.perform(ref, ThreadCommand.MarkSeen(result, bulk = true)) ?: return@deliver Delivery.Skipped
    val outcome = core.actions.first { it.of(id)?.phase != ActionPhase.Sending }.of(id)
    when (outcome?.phase) {
      null -> Delivery.Accepted
      ActionPhase.Waiting -> Delivery.Unavailable
      else -> Delivery.Failed
    }
  }

  internal enum class Delivery { Accepted, Skipped, Failed, Unavailable }

  internal suspend fun deliver(send: suspend (ThreadRef, Attention.Result) -> Delivery): Int = coroutineScope {
    val permits = Semaphore(3)
    targets.values.map { host ->
      async {
        permits.withPermit {
          var failed = 0
          for ((index, target) in host.withIndex()) {
            when (send(target.first, target.second)) {
              Delivery.Unavailable -> {
                failed += host.size - index
                break
              }
              Delivery.Failed -> failed++
              else -> Unit
            }
          }
          failed
        }
      }
    }.awaitAll().sum()
  }
}
