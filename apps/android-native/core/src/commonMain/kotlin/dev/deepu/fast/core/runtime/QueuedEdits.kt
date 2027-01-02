package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.change
import dev.deepu.fast.core.domain.QueuedEdit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

@OptIn(ExperimentalAtomicApi::class)
internal class QueuedEdits(
  atOpen: Map<ThreadRef, QueuedEdit>,
  private val save: suspend (ThreadRef, QueuedEdit?) -> Unit,
  scope: CoroutineScope,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
  private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
) {
  private val held = AtomicReference<Map<ThreadRef, MutableStateFlow<QueuedEdit?>>>(atOpen.mapValues { MutableStateFlow(it.value) })
  private sealed interface Pending
  private class Change(val ref: ThreadRef, val stored: (() -> Unit)? = null) : Pending
  private class Drain(val environment: EnvironmentId, val done: CompletableDeferred<Unit>) : Pending
  private val changed = Channel<Pending>(Channel.UNLIMITED)
  private val flushes = Channel<Unit>(Channel.CONFLATED)

  init {
    scope.launch {
      val due = linkedSetOf<ThreadRef>()
      val recoveries = mutableListOf<Change>()
      for (first in changed) {
        var next: Pending? = first
        if (first is Change) {
          due.add(first.ref)
          if (first.stored != null) recoveries.add(first)
          var drain: Drain? = null
          if (flushes.tryReceive().isFailure) {
            val started = TimeSource.Monotonic.markNow()
            val capMs = maxWaitMs.coerceAtLeast(saveDelayMs)
            while (true) {
              val remaining = capMs - started.elapsedNow().inWholeMilliseconds
              if (remaining <= 0L) break
              val waitMs = minOf(saveDelayMs, remaining)
              @OptIn(ExperimentalCoroutinesApi::class)
              val arrived = select<Pending?> {
                flushes.onReceive { null }
                changed.onReceive { it }
                onTimeout(waitMs) { null }
              }
              when (arrived) {
                null -> break
                is Change -> {
                  due.add(arrived.ref)
                  if (arrived.stored != null) recoveries.add(arrived)
                }
                is Drain -> {
                  drain = arrived
                  break
                }
              }
            }
          }
          next = drain ?: changed.tryReceive().getOrNull()
        }
        while (next is Change) {
          due.add(next.ref)
          if (next.stored != null) recoveries.add(next)
          next = changed.tryReceive().getOrNull() ?: break
        }
        val iterator = due.iterator()
        while (iterator.hasNext()) {
          val ref = iterator.next()
          if (!write(ref)) continue
          iterator.remove()
          recoveries.removeAll { change ->
            if (change.ref == ref) change.stored?.invoke()
            change.ref == ref
          }
        }
        if (next is Drain) {
          val env = next.environment
          if (due.any { it.environmentId == env }) next.done.completeExceptionally(IllegalStateException("Could not save queued edits"))
          else next.done.complete(Unit)
        }
      }
    }
  }

  suspend fun drain(environment: EnvironmentId) {
    val done = CompletableDeferred<Unit>()
    changed.send(Drain(environment, done))
    flush()
    done.await()
  }

  fun restore(edits: Map<ThreadRef, QueuedEdit>) {
    if (edits.isEmpty()) return
    val slots = edits.mapValues { MutableStateFlow<QueuedEdit?>(it.value) }
    held.change { it + slots }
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
    while (true) {
      val current = held.load()
      if (!held.compareAndSet(current, current.filterKeys { it.environmentId != environment })) continue
      for ((ref, slot) in current) if (ref.environmentId == environment) slot.value = null
      return
    }
  }

  private suspend fun write(ref: ThreadRef): Boolean {
    try {
      val current = held.load()[ref] ?: return true
      save(ref, current.value)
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

  private companion object {
    const val DEFAULT_MAX_WAIT_MS = 10_000L
  }
}
