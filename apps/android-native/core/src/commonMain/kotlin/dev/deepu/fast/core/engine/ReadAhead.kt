package dev.deepu.fast.core.engine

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
 * Gives every active thread a stored copy and keeps it as new as the list, so a tap on any of them
 * paints what the host has. It works through one queue, a few threads at a time, over the socket that
 * is already open, only while everything on screen is current, and hangs up as soon as a thread
 * caught up.
 */
internal class ReadAhead(private val lane: AheadLane, private val positions: ListPositions, private val port: Port) {
  interface Port {
    val list: ShellView

    /** The user's own changes the host does not have yet, by thread. */
    val patches: Map<String, List<RowPatch>>

    /** What the hidden children in [list] ask of the user. */
    val asks: ChildAsks

    val nowMs: Long
    val elapsedMs: Long

    /** The session is up, the app is in front, the list and every open thread are current, and the disk keeps up. */
    val isSettled: Boolean

    /** Something other than reading ahead keeps [thread] resident, or this device may not read it. */
    fun isHeld(thread: ThreadId): Boolean

    fun stored(thread: ThreadId): Seq

    /** Makes [thread] resident with no screen, or says it already is or cannot be. */
    fun begin(thread: ThreadId): Boolean

    /** [isReading] now holds for [thread], so the engine may subscribe it. */
    fun admitted(thread: ThreadId)

    /** [thread] is no longer read. One that caught up has a [rank], stays resident until its copy is stored, and leaves the cache before every thread of a lower rank. */
    fun ended(thread: ThreadId, rank: Int?)

    fun wake(afterMs: Long): Job
  }

  private enum class End {
    Answered,
    Failed,
    Stopped,
  }

  /** The last read of a thread. [stored] is what the cache held before it, and [fruitless] how many in a row brought nothing. */
  private class Ask(val place: Place, val through: Seq, val stored: Seq, val atMs: Long, val end: End, val fruitless: Int)

  private class Read(val rank: Int, val place: Place, val through: Seq, val stored: Seq, val startedAtMs: Long, var receivedBefore: Long, var checkAtMs: Long)

  private enum class Place {
    Waits,
    Likely,
    Calls,
    Rest,
  }

  private class Active(val summary: ThreadSummary, val status: RowStatus)

  private enum class Priority {
    Changed,
    Normal,
    Proof,
  }

  private class Candidate(val thread: ThreadId, val rank: Int, val place: Place, val works: Boolean, val priority: Priority)

  private val limits = lane.limits
  private val asks = HashMap<ThreadId, Ask>()
  private val reads = LinkedHashMap<ThreadId, Read>()
  private val dropped = HashMap<ThreadId, Place>()
  private var room = 0
  private var restartedAt = Seq.None
  private var fruitlessInARow = 0
  private var nextLookAtMs = 0L
  private var nextProofAtMs = 0L
  private var alarm: Job? = null
  private var alarmAtMs = NO_ALARM

  fun isReading(thread: ThreadId): Boolean = thread in reads

  /** Looks once whenever this host becomes readable or may have more threads read. Asked after everything that happens to it. */
  fun lookOnceReady() {
    val before = room
    room = if (port.isSettled) lane.threads else 0
    if (room > before) look()
  }

  /** The cache had no room for the copy of [thread]. Fetching it again would push out another or itself, so only the user opening it or a better place does. */
  fun dropped(thread: ThreadId) {
    val last = asks[thread]?.takeIf { it.end == End.Answered } ?: return
    asks -= thread
    dropped[thread] = last.place
  }

  /** [thread] has a copy again, so what is known of the one it lost counts no more. */
  fun stored(thread: ThreadId) {
    dropped -= thread
  }

  fun look() {
    if (!port.isSettled) return
    val now = port.elapsedMs
    if (nextLookAtMs > now) return wakeAt(nextLookAtMs)
    val closedMs = lane.closedMs()
    if (closedMs > 0) return wakeAt(now + closedMs)
    if (reads.size >= lane.atOnce()) return waitForTouch(now)
    val state = port.list.state ?: return
    positions.startAt(state.cursor)
    var soonest = Long.MAX_VALUE
    for (candidate in candidates(state, port.asks)) {
      if (candidate.thread in reads) continue
      val dueAt = dueAtMs(candidate)?.let { if (candidate.priority == Priority.Proof) maxOf(it, nextProofAtMs) else it } ?: continue
      when {
        dueAt > now -> soonest = minOf(soonest, dueAt)
        reads.size >= lane.atOnce() -> return waitForTouch(now)
        port.begin(candidate.thread) -> {
          if (candidate.priority == Priority.Proof) nextProofAtMs = now + limits.proofMs
          began(candidate, state.cursor, now)
        }
      }
    }
    nextLookAtMs = now + limits.lookMs
    if (soonest != Long.MAX_VALUE) wakeAt(maxOf(soonest, nextLookAtMs))
  }

  fun woke() {
    alarmAtMs = NO_ALARM
    val now = port.elapsedMs
    val received = lane.receivedBytes()
    for ((thread, read) in reads.entries.toList()) {
      if (now < read.checkAtMs) continue
      if (now >= read.startedAtMs + limits.longestReadMs || received - read.receivedBefore < limits.progressBytes) {
        end(thread, End.Failed)
      } else {
        read.receivedBefore = received
        read.checkAtMs = nextCheckAt(read.startedAtMs, now)
      }
    }
    reads.values.minOfOrNull { it.checkAtMs }?.let(::wakeAt)
    look()
  }

  fun answered(from: ThreadId, freshness: Freshness) {
    if (from in reads) end(from, if (freshness is Freshness.Stale || freshness is Freshness.Failed) End.Failed else End.Answered)
  }

  /** The user opened [opened]. When it is being read, the answer on its way is now theirs. Every other read makes room. */
  fun opened(opened: ThreadId) {
    reads.remove(opened)
    dropped -= opened
    stop()
  }

  fun stop() {
    for (thread in reads.keys.toList()) end(thread, End.Stopped)
  }

  /** The host went back to an older copy of itself, whose events count from [at] again. */
  fun restarted(at: Seq) {
    restartedAt = at
    asks.values.removeAll { it.end == End.Answered }
  }

  private fun began(candidate: Candidate, cursor: Seq, now: Long) {
    val next = candidate.thread
    val read = Read(candidate.rank, candidate.place, cursor, port.stored(next), now, lane.receivedBytes(), nextCheckAt(now, now))
    reads[next] = read
    wakeAt(read.checkAtMs)
    port.admitted(next)
  }

  private fun nextCheckAt(startedAtMs: Long, now: Long): Long = minOf(now + limits.giveUpMs, startedAtMs + limits.longestReadMs)

  private fun end(done: ThreadId, end: End) {
    val read = reads.remove(done) ?: return
    val now = port.elapsedMs
    val before = asks[done]?.takeIf { it.stored == read.stored }?.fruitless ?: 0
    asks[done] = Ask(read.place, read.through, read.stored, now, end, if (end == End.Answered) 0 else before + 1)
    when (end) {
      End.Answered -> {
        fruitlessInARow = 0
        nextLookAtMs = now
      }
      End.Failed -> nextLookAtMs = now + doubled(limits.hostRestMs, fruitlessInARow++, limits.longestHostRestMs)
      End.Stopped -> Unit
    }
    port.ended(done, read.rank.takeIf { end == End.Answered })
  }

  /** The end of a read looks again by itself. The end of a touch does not. */
  private fun waitForTouch(now: Long) {
    val touchedMs = lane.touchedMs()
    if (touchedMs > 0) wakeAt(now + touchedMs)
  }

  private fun priorityOf(thread: ThreadId, place: Place): Priority {
    val stored = port.stored(thread)
    return when {
      positions.named(thread) > stored -> Priority.Changed
      !stored.isKnown || place <= Place.Likely -> Priority.Normal
      else -> Priority.Proof
    }
  }

  /** When [candidate] should be asked for, or null while the stored copy is as new as the list. */
  private fun dueAtMs(candidate: Candidate): Long? {
    val last = asks[candidate.thread]
    val listed = positions.atMost(candidate.thread)
    val stored = port.stored(candidate.thread)
    if (last == null) return if (stored >= listed && !isFromBeforeTheRestart(stored)) null else 0
    if (last.end == End.Answered && last.through >= listed) return null
    if (stored >= listed && !isFromBeforeTheRestart(stored)) return null
    return last.atMs +
      when (last.end) {
        End.Answered -> if (candidate.works) lane.workingMs else limits.restingMs
        End.Failed -> doubled(lane.failedMs, last.fruitless - 1, limits.longestRetryMs)
        End.Stopped -> doubled(lane.stoppedMs, last.fruitless - 1, limits.longestRetryMs)
      }
  }

  private fun isFromBeforeTheRestart(stored: Seq): Boolean = restartedAt.isKnown && stored > restartedAt

  private fun doubled(firstMs: Long, times: Int, longestMs: Long): Long = minOf(firstMs shl minOf(times, MAX_DOUBLINGS), longestMs)

  /** The threads worth a copy, in the order they should get one. */
  private fun candidates(state: ShellState, asking: ChildAsks): List<Candidate> {
    val active = ArrayList<Active>()
    val now = port.nowMs
    val patches = port.patches
    fun consider(held: ThreadSummary?, mine: List<RowPatch>) {
      val summary = mine.over(held?.takeIf(ThreadListPresenter::isListed)) ?: return
      if (port.isHeld(summary.id)) return
      val status = ThreadListPresenter.status(summary, now, asking.of(summary.id))
      if (status in WAITS_FOR_USER || !isPutAway(summary, now)) active += Active(summary, status)
    }
    state.threads.forEach { consider(it, patches[it.id.value].orEmpty()) }
    for ((id, mine) in patches) if (state.threads[id] == null) consider(null, mine)
    active.sortWith(LIKELIEST_FIRST)
    val isCacheFull = active.any { it.summary.id in dropped }
    return active
      .mapIndexed { index, it -> it to placeOf(it, index) }
      .sortedBy { (_, place) -> place }
      .take(lane.threads)
      .mapIndexed { rank, (it, place) -> Candidate(it.summary.id, rank, place, isAtWork(it.summary), priorityOf(it.summary.id, place)) }
      .filter { candidate -> dropped[candidate.thread].let { it == null || candidate.place < it } && !(isCacheFull && candidate.place == Place.Rest) }
      .sortedBy { it.priority }
  }

  private fun placeOf(active: Active, index: Int): Place =
    when {
      active.status in WAITS_FOR_USER -> Place.Waits
      index < limits.likely -> Place.Likely
      isAtWork(active.summary) || active.status in CALLS_FOR_USER -> Place.Calls
      else -> Place.Rest
    }

  private fun isAtWork(summary: ThreadSummary): Boolean = summary.activityLive == true || summary.status.isActive || summary.backgroundTasks.isNotEmpty()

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
    val CALLS_FOR_USER = setOf(RowStatus.Done, RowStatus.Failed, RowStatus.Limited, RowStatus.Woke)
    val LIKELIEST_FIRST = compareByDescending<Active> { it.status in WAITS_FOR_USER }.thenByDescending { it.summary.updatedAt.epochMs }
    const val MAX_DOUBLINGS = 20
  }
}
