package dev.deepu.fast.core.engine

import kotlin.concurrent.Volatile

/**
 * When to try a host again. In front the tries start a fixed time apart, so a host that comes back is found within that time,
 * and the time grows with the age of the outage. The outage outlives the app being left and opened again. A host that answers
 * with a no is asked less and less from the first no on. On a metered network a try costs money, so there the quick tries
 * cover only a host that restarts.
 */
internal class RetryPace(private val bounds: EngineBounds, private val nowMs: () -> Long, private val metered: () -> Boolean) {
  private class Steps(val quickForMs: Long, val steadyForMs: Long, val lateMs: Long)

  private var failures = 0
  private var refusals = 0
  private var downSinceMs: Long? = null
  private var dialledAtMs = 0L
  private var failedAtMs = 0L

  /** Whether the wait is one the host asked for, by refusing or by ending sessions as soon as they are up. */
  @Volatile var isHostsWait = false
    private set

  /** Whether the last try failed, so another "connecting" would not be news. */
  val isFailing: Boolean
    get() = failures > 0

  fun dialled() {
    dialledAtMs = nowMs()
  }

  fun failed(hostAnswered: Boolean) {
    failures++
    failedAtMs = nowMs()
    isHostsWait = hostAnswered
    if (hostAnswered) refusals++
    if (downSinceMs == null) downSinceMs = dialledAtMs
  }

  fun reached() {
    failures = 0
    isHostsWait = false
  }

  /** The held session answered after all. */
  fun recovered() {
    reached()
    downSinceMs = null
  }

  fun lost(afterMs: Long) {
    failures = 0
    failedAtMs = nowMs()
    isHostsWait = afterMs < bounds.healthyMs
    if (isHostsWait) {
      refusals++
      if (downSinceMs == null) downSinceMs = failedAtMs
    } else {
      refusals = 0
      downSinceMs = failedAtMs
    }
  }

  /** The user is back or asks again. The next try goes at once, and those after it wait as the outage has earned. */
  fun askedAgain() {
    failures = 0
    isHostsWait = false
  }

  /** What was learned about the host on another network says nothing about this one. */
  fun newNetwork() {
    recovered()
    refusals = 0
  }

  fun waitMs(inFront: Boolean): Long =
    when {
      isHostsWait -> untilMs(failedAtMs + backoffMs(refusals))
      failures == 0 -> 0
      !inFront -> untilMs(failedAtMs + backoffMs(failures))
      failures == 1 -> untilMs(dialledAtMs + bounds.connectBaseMs)
      else -> untilMs(dialledAtMs + everyMs())
    }

  private fun untilMs(atMs: Long): Long = (atMs - nowMs()).coerceAtLeast(0)

  private fun backoffMs(times: Int): Long = minOf(bounds.connectBaseMs shl minOf(times - 1, 16), bounds.connectMaxMs)

  private fun everyMs(): Long {
    val steps = if (metered()) METERED else UNMETERED
    val downMs = nowMs() - (downSinceMs ?: nowMs())
    return when {
      downMs < steps.quickForMs -> bounds.retryMs
      downMs < steps.steadyForMs -> STEADY_MS
      else -> steps.lateMs
    }
  }

  private companion object {
    const val STEADY_MS = 5_000L
    val UNMETERED = Steps(quickForMs = 60_000, steadyForMs = 600_000, lateMs = 15_000)
    val METERED = Steps(quickForMs = 15_000, steadyForMs = 300_000, lateMs = 30_000)
  }
}
