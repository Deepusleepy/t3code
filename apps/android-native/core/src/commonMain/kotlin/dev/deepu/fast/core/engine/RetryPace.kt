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
  private var failedAtMs = 0L

  /** Whether the wait is one the host asked for, by refusing or by ending sessions as soon as they are up. */
  @Volatile var isHostsWait = false
    private set

  @Volatile var dialledAtMs = 0L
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

  /** A session is there, or the user is back or asks again. The next try goes at once, and those after it wait as the outage has earned. */
  fun startOver() {
    failures = 0
    isHostsWait = false
  }

  /** A session was held for [ms]. One that lasted ends the outage before it. */
  fun held(ms: Long) {
    if (ms >= bounds.healthyMs) forget()
  }

  fun lost(afterMs: Long) {
    held(afterMs)
    failures = 0
    failedAtMs = nowMs()
    isHostsWait = afterMs < bounds.healthyMs
    if (isHostsWait) refusals++
    if (downSinceMs == null) downSinceMs = failedAtMs
  }

  /** What was learned about the host on another network says nothing about this one. */
  fun newNetwork() {
    startOver()
    forget()
  }

  private fun forget() {
    refusals = 0
    downSinceMs = null
  }

  fun waitMs(inFront: Boolean): Long =
    when {
      isHostsWait -> untilMs(failedAtMs + bounds.backoffMs(refusals))
      failures == 0 -> 0
      !inFront -> untilMs(failedAtMs + bounds.backoffMs(failures))
      else -> {
        val interval = if (failures == 1) bounds.connectBaseMs else everyMs()
        untilMs(maxOf(dialledAtMs + interval, failedAtMs + MIN_REST_MS))
      }
    }

  private fun untilMs(atMs: Long): Long = (atMs - nowMs()).coerceAtLeast(0)

  private fun everyMs(): Long {
    val steps = if (metered()) METERED else UNMETERED
    val downMs = nowMs() - (downSinceMs ?: nowMs())
    return bounds.jitter(when {
      downMs < steps.quickForMs -> bounds.retryMs
      downMs < steps.steadyForMs -> STEADY_MS
      else -> steps.lateMs
    })
  }

  private companion object {
    const val MIN_REST_MS = 1_000L
    const val STEADY_MS = 5_000L
    val UNMETERED = Steps(quickForMs = 60_000, steadyForMs = 600_000, lateMs = 15_000)
    val METERED = Steps(quickForMs = 15_000, steadyForMs = 300_000, lateMs = 30_000)
  }
}
