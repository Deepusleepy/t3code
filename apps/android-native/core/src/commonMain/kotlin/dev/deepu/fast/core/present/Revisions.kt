package dev.deepu.fast.core.present

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** The one process-wide source of model revisions, shared by thread and list models. */
@OptIn(ExperimentalAtomicApi::class)
internal object Revisions {
  private val counter = AtomicLong(0L)

  fun next(): Long = counter.incrementAndFetch()
}
