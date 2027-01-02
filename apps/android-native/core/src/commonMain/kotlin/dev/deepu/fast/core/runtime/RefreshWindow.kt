package dev.deepu.fast.core.runtime

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class RefreshWindow<K>(private val clock: TimeSource = TimeSource.Monotonic) {
  private val deadlines = mutableMapOf<K, TimeMark>()

  fun fresh(key: K) = deadlines[key]?.hasNotPassedNow() == true

  fun loaded(key: K) {
    deadlines[key] = clock.markNow() + 30.seconds
  }

  fun loadedAt(key: K, at: TimeMark) {
    deadlines[key] = at + 30.seconds
  }

  fun invalidate(key: K) {
    deadlines.remove(key)
  }

  fun clear() = deadlines.clear()
}
