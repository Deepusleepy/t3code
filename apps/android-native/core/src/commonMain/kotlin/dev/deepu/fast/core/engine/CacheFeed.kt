package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.change
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheEventStream
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The single reader of the store's event stream. Every engine of the process shares one store, so
 * one reader hands each event to the engine of the grant it is about. An event about no listening
 * grant is dropped; a gap is told to all of them.
 */
@OptIn(ExperimentalAtomicApi::class)
class CacheFeed(private val events: CacheEventStream, scope: CoroutineScope) {
  private val listeners = AtomicReference<Map<Owner, (CacheEvent) -> Unit>>(emptyMap())

  init {
    scope.launch { while (true) route(events.receive()) }
  }

  internal fun listen(owner: Owner, listener: (CacheEvent) -> Unit) {
    listeners.change { it + (owner to listener) }
  }

  internal fun leave(owner: Owner) {
    listeners.change { it - owner }
  }

  private fun route(event: CacheEvent) {
    val current = listeners.load()
    when (event) {
      is CacheEvent.Durable -> current[event.key.owner]?.invoke(event)
      is CacheEvent.Evicted -> current[event.key.owner]?.invoke(event)
      is CacheEvent.Unreadable -> current[event.key.owner]?.invoke(event)
      is CacheEvent.WriteFailed -> for (owner in event.keys.mapTo(HashSet()) { it.owner }) current[owner]?.invoke(event)
      is CacheEvent.DeletionUnrecorded -> for (owner in event.keys.mapTo(HashSet()) { it.owner }) current[owner]?.invoke(event)
      CacheEvent.Lagged -> for (listener in current.values) listener(event)
    }
  }
}
