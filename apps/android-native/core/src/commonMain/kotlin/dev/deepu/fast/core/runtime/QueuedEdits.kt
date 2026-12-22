package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.QueuedEdit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The queued message each thread's user is rewriting. It stands at once and is on disk [saveDelayMs] later, so neither a closed screen nor a killed app loses it. */
@OptIn(ExperimentalAtomicApi::class)
internal class QueuedEdits(
  atOpen: Map<ThreadRef, QueuedEdit>,
  private val save: suspend (ThreadRef, QueuedEdit?) -> Unit,
  scope: CoroutineScope,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
) {
  private val held = AtomicReference<Map<ThreadRef, MutableStateFlow<QueuedEdit?>>>(atOpen.mapValues { MutableStateFlow(it.value) })
  private val changed = Channel<ThreadRef>(Channel.UNLIMITED)
  private val flushes = Channel<Unit>(Channel.CONFLATED)

  init {
    scope.launch {
      for (first in changed) {
        withTimeoutOrNull(saveDelayMs) { flushes.receive() }
        val due = linkedSetOf(first)
        while (true) due.add(changed.tryReceive().getOrNull() ?: break)
        for (ref in due) write(ref)
      }
    }
  }

  fun of(ref: ThreadRef): StateFlow<QueuedEdit?> = slot(ref)

  fun revise(ref: ThreadRef, edit: QueuedEdit?) {
    val slot = slot(ref)
    if (slot.value == edit) return
    slot.value = edit
    changed.trySend(ref)
  }

  fun flush() {
    flushes.trySend(Unit)
  }

  fun hostGone(environment: EnvironmentId) {
    for ((ref, slot) in held.load()) if (ref.environmentId == environment) slot.value = null
  }

  private suspend fun write(ref: ThreadRef) {
    try {
      save(ref, slot(ref).value)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun slot(ref: ThreadRef): MutableStateFlow<QueuedEdit?> {
    while (true) {
      val current = held.load()
      current[ref]?.let { return it }
      val slot = MutableStateFlow<QueuedEdit?>(null)
      if (held.compareAndSet(current, current + (ref to slot))) return slot
    }
  }
}
