package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.ChildAsks
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.over
import kotlinx.coroutines.Job

/**
 * Keeps the stored copy of the threads the user will most likely open next as new as the list, so a
 * tap paints what the host has. It asks for one thread at a time over the socket that is already
 * open, only while everything on screen is current, and hangs up as soon as the thread caught up.
 */
internal class ReadAhead(private val engine: Owner, private val lane: AheadLane, private val positions: ListPositions, private val port: Port) {
  interface Port {
    val list: ShellView

    /** The user's own changes the host does not have yet, by thread. */
    val patches: Map<String, List<RowPatch>>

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

    /** [thread] is no longer read. One that [caughtUp] stays resident until its copy is stored. */
    fun ended(thread: ThreadId, caughtUp: Boolean)

    fun wake(afterMs: Long): Job
  }

  private enum class End {
    Answered,
    Failed,
    Stopped,
  }

  /** The last read of a thread. [stored] is what the cache held before it, and [fruitless] how many in a row brought nothing. */
  private class Ask(val through: Seq, val stored: Seq, val atMs: Long, val end: End, val fruitless: Int)

  private class Likely(val thread: ThreadId, val waits: Boolean, val works: Boolean, val activeAtMs: Long) {
    fun isBefore(other: Likely): Boolean = if (waits != other.waits) waits else activeAtMs > other.activeAtMs
  }

  /** The thread being read now. */
  var thread: ThreadId? = null
    private set

  private val limits = lane.limits
  private val asks = HashMap<ThreadId, Ask>()
  private var through = Seq.None
  private var storedBefore = Seq.None
  private var restartedAt = Seq.None
  private var startedAtMs = 0L
  private var checkAtMs = 0L
  private var receivedBefore = 0L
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
    val now = port.elapsedMs
    if (now < checkAtMs) return wakeAt(checkAtMs)
    val received = lane.receivedBytes()
    if (now >= startedAtMs + limits.longestReadMs || received - receivedBefore < limits.progressBytes) return ended(End.Failed)
    receivedBefore = received
    checkIn(now)
  }

  fun answered(from: ThreadId, freshness: Freshness) {
    if (from == thread) ended(if (freshness is Freshness.Stale || freshness is Freshness.Failed) End.Failed else End.Answered)
  }

  /** The user opened [opened]. When it is the one being read, the answer on its way is now theirs. Any other read makes room. */
  fun opened(opened: ThreadId) {
    if (opened != thread) return stop()
    thread = null
    lane.leave(engine)
  }

  fun stop() {
    val stopped = thread ?: return
    note(stopped, End.Stopped)
    port.ended(stopped, caughtUp = false)
  }

  /** The host went back to an older copy of itself, whose events count from [at] again. */
  fun restarted(at: Seq) {
    restartedAt = at
    asks.values.removeAll { it.end == End.Answered }
  }

  private fun began(next: ThreadId, cursor: Seq, now: Long) {
    thread = next
    through = cursor
    storedBefore = port.stored(next)
    startedAtMs = now
    receivedBefore = lane.receivedBytes()
    checkIn(now)
    port.admitted(next)
  }

  private fun checkIn(now: Long) {
    checkAtMs = minOf(now + limits.giveUpMs, startedAtMs + limits.longestReadMs)
    wakeAt(checkAtMs)
  }

  private fun ended(end: End) {
    val done = thread ?: return
    note(done, end)
    port.ended(done, caughtUp = end == End.Answered)
    look()
  }

  private fun note(done: ThreadId, end: End) {
    val before = asks[done]?.takeIf { it.stored == storedBefore }?.fruitless ?: 0
    asks[done] = Ask(through, storedBefore, port.elapsedMs, end, if (end == End.Answered) 0 else before + 1)
    thread = null
    lane.leave(engine)
  }

  /** The list named a later event, so the copy is certainly old. Without that it is only not proven current. */
  private fun isKnownBehind(candidate: Likely): Boolean = positions.named(candidate.thread) > port.stored(candidate.thread)

  /** When [candidate] should be asked for, or null while the stored copy is as new as the list. */
  private fun dueAtMs(candidate: Likely): Long? {
    val last = asks[candidate.thread]
    val listed = positions.atMost(candidate.thread)
    val stored = port.stored(candidate.thread)
    if (last == null) return if (stored >= listed && !isFromBeforeTheRestart(stored)) null else 0
    if (last.end == End.Answered && last.through >= listed) return null
    if (stored >= listed && !isFromBeforeTheRestart(stored)) return null
    return last.atMs +
      when (last.end) {
        End.Answered -> if (candidate.works) lane.workingMs else limits.restingMs
        End.Failed -> longer(lane.failedMs, last)
        End.Stopped -> longer(lane.stoppedMs, last)
      }
  }

  private fun isFromBeforeTheRestart(stored: Seq): Boolean = restartedAt.isKnown && stored > restartedAt

  private fun longer(firstMs: Long, last: Ask): Long = minOf(firstMs shl minOf(last.fruitless - 1, MAX_DOUBLINGS), limits.longestRetryMs)

  private fun likely(state: ShellState, asking: ChildAsks): List<Likely> {
    val wanted = lane.threads
    val first = ArrayList<Likely>(wanted + 1)
    val now = port.nowMs
    val patches = port.patches
    fun consider(held: ThreadSummary?, mine: List<RowPatch>) {
      val summary = mine.over(held?.takeIf(ThreadListPresenter::isListed)) ?: return
      if (port.isHeld(summary.id)) return
      val status = ThreadListPresenter.status(summary, now, asking.of(summary.id))
      val waits = status in WAITS_FOR_USER
      if (!waits && isPutAway(summary, now)) return
      val candidate = Likely(summary.id, waits, isAtWork(summary), summary.updatedAt.epochMs)
      val at = first.indexOfFirst(candidate::isBefore).let { if (it < 0) first.size else it }
      if (at >= wanted) return
      first.add(at, candidate)
      if (first.size > wanted) first.removeAt(wanted)
    }
    state.threads.forEach { consider(it, patches[it.id.value].orEmpty()) }
    for ((id, mine) in patches) if (state.threads[id] == null) consider(null, mine)
    return first
  }

  private fun isAtWork(summary: ThreadSummary): Boolean = summary.activityLive == true || summary.status.isActive || summary.backgroundTaskCount > 0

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
    const val MAX_DOUBLINGS = 20
  }
}
