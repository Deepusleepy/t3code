package dev.deepu.fast.core.engine

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalAtomicApi::class, ExperimentalForInheritanceCoroutinesApi::class)
internal class DemandStateFlow<T>(
  private val inner: MutableStateFlow<T>,
  private val onDemand: (Boolean) -> Unit,
  private val onRead: () -> Unit,
) : StateFlow<T> {
  private val collectors = AtomicInt(0)

  val hasCollectors: Boolean
    get() = collectors.load() > 0

  override val replayCache: List<T>
    get() {
      if (collectors.load() == 0) onRead()
      return inner.replayCache
    }

  override val value: T
    get() {
      if (collectors.load() == 0) onRead()
      return inner.value
    }

  override suspend fun collect(collector: FlowCollector<T>): Nothing {
    val prev = collectors.fetchAndIncrement()
    if (prev == 0) onDemand(true)
    try {
      inner.collect(collector)
    } finally {
      if (collectors.decrementAndFetch() == 0) onDemand(false)
    }
  }
}
