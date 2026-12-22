package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.ChildAsks
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListPresenter
import kotlinx.coroutines.Job

/**
 * Keeps the stored copy of the threads the user will most likely open next as new as the list, so a
 * tap paints what the host has. It asks for one thread at a time over the socket that is already
 * open, only while everything on screen is current, and hangs up as soon as the thread caught up.
 */
internal class ReadAhead(private val engine: Owner, private val lane: AheadLane, private val positions: ListPositions, private val port: Port) {
  interface Port {
    val list: ShellView

    /** What the hidden children in [list] ask of the user. */
    val asks: ChildAsks
    val nowMs: Long
    val elapsedMs: Long

    /** The session is up, the app is in front, and the list and every open thread are current. */
    val isSettled: Boolean

    fun isHeld(thread: ThreadId): Boolean

    fun stored(thread: ThreadId): Seq

    /** Makes [thread] resident with no screen, or says it already is or cannot be. */
    fun begin(thread: ThreadId): Boolean

    /** [thread] is now [ReadAhead.thread], so the engine may subscribe it. */
    fun admitted(thread: ThreadId)

    fun ended(thread: ThreadId, caughtUp: Boolean)

    fun wake(afterMs: Long): Job
  }

  private class Ask(val through: Seq, val atMs: Long, val answered: Boolean)

  private class Likely(val thread: ThreadId, val waits: Boolean, val works: Boolean, val activeAtMs: Long) {
    fun isBefore(other: Likely): Boolean = if (waits != other.waits) waits else activeAtMs > other.activeAtMs
  }

  /** The thread being read now. */
  var thread: ThreadId? = null
    private set

  private val limits = lane.limits
  private val asks = HashMap<ThreadId, Ask>()
  private var through = Seq.None
  private var giveUpAtMs = 0L
  private var nextLookAtMs = 0L
  private var alarm: Job? = null
  private var alarmAtMs = NO_ALARM

  fun look() {
    if (thread != null || !port.isSettled) return
    val now = port.elapsedMs
    val wait = maxOf(lane.waitMs(), nextLookAtMs - now)
    if (wait > 0) return wakeAt(now + wait)
    val state = port.list.state ?: return
    positions.startAt(state.cursor)
    var soonest = Long.MAX_VALUE
    for (candidate in likely(state, port.asks).sortedByDescending(::isKnownBehind)) {
      val dueAt = dueAtMs(candidate) ?: continue
      when {
        dueAt > now -> soonest = minOf(soonest, dueAt)
        !lane.enter(engine) -> return wakeAt(now + maxOf(lane.waitMs(), 1))
        port.begin(candidate.thread) -> return began(candidate.thread, state.cursor, now)
        else -> lane.leave(engine)
      }
    }
    nextLookAtMs = now + limits.lookMs
    if (soonest != Long.MAX_VALUE) wakeAt(maxOf(soonest, nextLookAtMs))
  }

  fun woke() {
    alarmAtMs = NO_ALARM
    if (thread == null) return look()
    if (port.elapsedMs >= giveUpAtMs) ended(answered = false) else wakeAt(giveUpAtMs)
  }

  fun answered(from: ThreadId, freshness: Freshness) {
    if (from == thread) ended(answered = freshness !is Freshness.Stale && freshness !is Freshness.Failed)
  }

  /** The user opened [opened]. When it is the one being read, the answer on its way is now theirs. */
  fun opened(opened: ThreadId) {
    if (opened != thread) return
    thread = null
    lane.leave(engine)
  }

  fun stop() {
    val stopped = thread ?: return
    thread = null
    lane.leave(engine)
    port.ended(stopped, caughtUp = false)
  }

  private fun began(next: ThreadId, cursor: Seq, now: Long) {
    thread = next
    through = cursor
    giveUpAtMs = now + limits.giveUpMs
    wakeAt(giveUpAtMs)
    port.admitted(next)
  }

  private fun ended(answered: Boolean) {
    val done = thread ?: return
    asks[done] = Ask(through, port.elapsedMs, answered)
    thread = null
    lane.leave(engine)
    port.ended(done, answered)
    look()
  }

  /** The list named a later event, so the copy is certainly old. Without that it is only not proven current. */
  private fun isKnownBehind(candidate: Likely): Boolean = positions.named(candidate.thread) > port.stored(candidate.thread)

  /** When [candidate] should be asked for, or null while the stored copy is as new as the list. */
  private fun dueAtMs(candidate: Likely): Long? {
    val last = asks[candidate.thread]
    val listed = positions.atMost(candidate.thread)
    if (port.stored(candidate.thread) >= listed || (last != null && last.answered && last.through >= listed)) return null
    if (last == null) return 0
    return last.atMs + if (!last.answered) limits.failedMs else if (candidate.works) lane.workingMs else limits.restingMs
  }

  private fun likely(state: ShellState, asking: ChildAsks): List<Likely> {
    val wanted = lane.threads
    val first = ArrayList<Likely>(wanted + 1)
    val now = port.nowMs
    state.threads.forEach { summary ->
      if (!ThreadListPresenter.isListed(summary) || port.isHeld(summary.id)) return@forEach
      val status = ThreadListPresenter.status(summary, now, asking.of(summary.id))
      val waits = status in WAITS_FOR_USER
      if (!waits && isPutAway(summary, now)) return@forEach
      val candidate = Likely(summary.id, waits, status in WORKS, summary.updatedAt.epochMs)
      val at = first.indexOfFirst(candidate::isBefore).let { if (it < 0) first.size else it }
      if (at >= wanted) return@forEach
      first.add(at, candidate)
      if (first.size > wanted) first.removeAt(wanted)
    }
    return first
  }

  private fun isPutAway(summary: ThreadSummary, nowMs: Long): Boolean {
    val until = summary.snoozedUntil.epochMs
    if (until != Timestamp.ABSENT && until > nowMs) return true
    return when (summary.settledOverride) {
      SettledOverride.Settled -> true
      SettledOverride.Active -> false
      else -> summary.settledAt.epochMs != Timestamp.ABSENT
    }
  }

  private fun wakeAt(atMs: Long) {
    if (alarmAtMs != NO_ALARM && alarmAtMs <= atMs) return
    alarm?.cancel()
    alarmAtMs = atMs
    alarm = port.wake(atMs - port.elapsedMs)
  }

  private companion object {
    const val NO_ALARM = -1L
    val WAITS_FOR_USER = setOf(RowStatus.Approval, RowStatus.Input, RowStatus.NeedsYou, RowStatus.Request)
    val WORKS = setOf(RowStatus.Working, RowStatus.Preparing, RowStatus.Waiting)
  }
}
