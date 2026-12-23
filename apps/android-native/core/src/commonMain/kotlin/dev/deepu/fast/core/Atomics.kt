package dev.deepu.fast.core

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Replaces the value with what [to] makes of it. [to] runs again when another thread was faster. */
@OptIn(ExperimentalAtomicApi::class)
internal inline fun <T> AtomicReference<T>.change(to: (T) -> T) {
  while (true) {
    val now = load()
    if (compareAndSet(now, to(now))) return
  }
}
