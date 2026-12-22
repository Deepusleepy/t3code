package dev.deepu.fast.core.bench

import java.util.concurrent.locks.LockSupport

private const val SPIN_NS = 1_500_000L

/**
 * Blocks until [deadlineNs] on the `System.nanoTime` clock. macOS wakes a parked thread later the longer
 * it asked to sleep, by up to 8.5 ms from 18 ms on, so this sleeps half of what is left each time.
 */
internal fun waitUntil(deadlineNs: Long) {
  while (true) {
    val left = deadlineNs - System.nanoTime()
    if (left <= 0L) return
    if (left > SPIN_NS) LockSupport.parkNanos((left - SPIN_NS) / 2 + 100_000L) else Thread.onSpinWait()
  }
}
