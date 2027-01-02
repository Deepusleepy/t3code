package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq

/**
 * Finds a thread that claims to be current while the list has already told of a later event in it.
 * The host sends every thread event to both streams, the list first, so a short lead is normal and
 * only one that lasts while the thread stands still is a lost event. An answered ask settles every
 * position the list had named when it left, and asks that found nothing space the next ones out.
 */
internal class StaleWatch(
  private val positions: ListPositions,
  private val elapsedMs: () -> Long,
  private val observedRttMs: () -> Long = { 0L },
  private val isSessionLoading: () -> Boolean = { false },
  private val sessionHeardAtMs: () -> Long = { 0L },
) {
  private class Watch {
    var asked = Seq.None
    var askedAgainAt: Seq? = null
    var proven = Seq.None
    var standingAt = Seq.None
    var sinceMs = NOT_BEHIND
    var firstBehindMs = NOT_BEHIND
    var lastHeardMs = 0L
    var graceMs = GRACE_MS
  }

  private val watches = HashMap<ThreadId, Watch>()

  var nextLookAtMs: Long? = null
    private set

  fun asked(thread: ThreadId) {
    watches.getOrPut(thread, ::Watch).asked = positions.named(thread)
  }

  fun answered(thread: ThreadId, cursor: Seq) {
    val watch = watches[thread] ?: return
    if (watch.asked > watch.proven) watch.proven = watch.asked
    val before = watch.askedAgainAt ?: return
    watch.askedAgainAt = null
    watch.graceMs = if (cursor > before) GRACE_MS else minOf(watch.graceMs * 2, MAX_GRACE_MS)
  }

  fun forget(thread: ThreadId) {
    watches.remove(thread)
  }

  /** The host's events count from an older one again, so nothing asked or proven before says anything about them. */
  fun restarted() {
    for (watch in watches.entries) watch.setValue(Watch())
  }

  fun looking() {
    nextLookAtMs = null
  }

  /** True once per lost event: the caller asks for the thread again. */
  fun isBehind(thread: ThreadId, cursor: Seq): Boolean {
    val watch = watches[thread] ?: return false
    val named = positions.named(thread)
    if (named <= cursor || named <= watch.proven) {
      watch.sinceMs = NOT_BEHIND
      watch.firstBehindMs = NOT_BEHIND
      return false
    }
    val now = elapsedMs()
    val heard = sessionHeardAtMs()
    if (watch.sinceMs == NOT_BEHIND || watch.standingAt != cursor) {
      watch.sinceMs = now
      watch.firstBehindMs = now
      watch.lastHeardMs = heard
      watch.standingAt = cursor
    } else if ((isSessionLoading() || heard > watch.lastHeardMs) && now - watch.firstBehindMs < MAX_LOADING_DEFERRAL_MS) {
      watch.sinceMs = now
      watch.lastHeardMs = heard
    }
    val baseGraceMs = maxOf(watch.graceMs, observedRttMs() * 4)
    val dueAt = watch.sinceMs + baseGraceMs
    if (now < dueAt) {
      nextLookAtMs = minOf(nextLookAtMs ?: dueAt, dueAt)
      return false
    }
    watch.sinceMs = NOT_BEHIND
    watch.firstBehindMs = NOT_BEHIND
    watch.asked = named
    watch.askedAgainAt = cursor
    return true
  }

  private companion object {
    const val NOT_BEHIND = -1L
    const val GRACE_MS = 2_000L
    const val MAX_LOADING_DEFERRAL_MS = 15_000L
    const val MAX_GRACE_MS = 300_000L
  }
}
