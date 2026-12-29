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

@OptIn(ExperimentalAtomicApi::class)
internal class QueuedEdits(
  atOpen: Map<ThreadRef, QueuedEdit>,
  private val save: suspend (ThreadRef, QueuedEdit?) -> Unit,
  scope: CoroutineScope,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
) {
  private val held = AtomicReference<Map<ThreadRef, MutableStateFlow<QueuedEdit?>>>(atOpen.mapValues { MutableStateFlow(it.value) })
  private class Change(val ref: ThreadRef, val stored: (() -> Unit)? = null)
  private val changed = Channel<Change>(Channel.UNLIMITED)
  private val flushes = Channel<Unit>(Channel.CONFLATED)

  init {
    scope.launch {
      for (first in changed) {
        withTimeoutOrNull(saveDelayMs) { flushes.receive() }
        val due = linkedSetOf(first.ref)
        val recoveries = mutableListOf<Change>()
        if (first.stored != null) recoveries.add(first)
        while (true) {
          val next = changed.tryReceive().getOrNull() ?: break
          due.add(next.ref)
          if (next.stored != null) recoveries.add(next)
        }
        for (ref in due) if (write(ref)) for (change in recoveries) if (change.ref == ref) change.stored?.invoke()
      }
    }
  }

  fun of(ref: ThreadRef): StateFlow<QueuedEdit?> = slot(ref)

  fun revise(ref: ThreadRef, edit: QueuedEdit?) {
    val slot = slot(ref)
    if (slot.value == edit) return
    slot.value = edit
    changed.trySend(Change(ref))
  }

  fun recover(ref: ThreadRef, edit: QueuedEdit, stored: () -> Unit): Boolean {
    if (!slot(ref).compareAndSet(null, edit)) return false
    changed.trySend(Change(ref, stored))
    flush()
    return true
  }

  fun saved(ref: ThreadRef, edit: QueuedEdit) {
    if (slot(ref).compareAndSet(edit, null)) changed.trySend(Change(ref))
  }

  fun flush() {
    flushes.trySend(Unit)
  }

  fun hostGone(environment: EnvironmentId) {
    for ((ref, slot) in held.load()) if (ref.environmentId == environment) slot.value = null
  }

  private suspend fun write(ref: ThreadRef): Boolean {
    try {
      save(ref, slot(ref).value)
      return true
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      return false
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
