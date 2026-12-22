package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.VisitProof
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal fun interface StillVisible {
  fun holds(): Boolean
}

internal class VisitRequest(
  val lease: Long,
  val front: Long,
  val session: Long,
  val completedRun: RunId?,
  val visitedAt: Timestamp,
  val visible: StillVisible,
)

@OptIn(ExperimentalAtomicApi::class)
internal class VisitMarks {
  class Mark(val through: Timestamp, val hostAt: Timestamp)

  private val marks = AtomicReference<Map<ThreadId, Mark>>(emptyMap())

  fun covers(thread: ThreadId, visitedAt: Timestamp, hostAt: Timestamp): Boolean {
    val mark = marks.load()[thread] ?: return false
    if (hostAt >= mark.through || hostAt != mark.hostAt) {
      update { it - thread }
      return false
    }
    return visitedAt <= mark.through
  }

  fun took(thread: ThreadId, through: Timestamp, hostAt: Timestamp) {
    if (hostAt >= through) return
    update { held -> if ((held[thread]?.through ?: Timestamp.None) >= through) held else held + (thread to Mark(through, hostAt)) }
  }

  fun forget(thread: ThreadId) = update { it - thread }

  private inline fun update(change: (Map<ThreadId, Mark>) -> Map<ThreadId, Mark>) {
    while (true) {
      val held = marks.load()
      if (marks.compareAndSet(held, change(held))) return
    }
  }
}

internal class Visits(
  private val thread: ThreadId,
  private val marks: VisitMarks,
  private val front: () -> Long,
  private val currentOn: () -> Long,
  private val lastVisitedAt: () -> Timestamp,
  private val ask: (VisitRequest) -> Unit,
) {
  private class Drawn(val proof: VisitProof, val visible: StillVisible, val front: Long)

  private class Sent(val session: Long, val completedRun: RunId?, val through: Timestamp, val hostAt: Timestamp)

  private var lease = 0L
  private var interval = Long.MIN_VALUE
  private var seen: Drawn? = null
  private var sent: Sent? = null
  private var asking: VisitRequest? = null
  private var askedWith: Drawn? = null
  private var hostSeen = Timestamp.None
  private var leftUnread = false

  fun opened(lease: Long) = advance(lease, interval)

  /** The user marked the thread unread from its own screen, so that screen marks it read no more. */
  fun leaveUnread() {
    leftUnread = true
    sent = null
    marks.forget(thread)
  }

  fun cameToFront(front: Long) = advance(lease, front)

  fun reset() {
    seen = null
    sent = null
    asking = null
    askedWith = null
  }

  fun presented(proof: VisitProof?, visible: StillVisible, front: Long, lease: Long) {
    advance(lease, front)
    if (proof == null || front < interval) return
    seen = Drawn(proof, visible, front)
    consider()
  }

  fun stateChanged() {
    if (lastVisitedAt() != hostSeen) consider()
  }

  fun visited(request: VisitRequest, left: Boolean) {
    if (request !== asking) return
    asking = null
    if (left) {
      val hostAt = lastVisitedAt()
      sent = Sent(request.session, request.completedRun, request.visitedAt, hostAt)
      marks.took(thread, request.visitedAt, hostAt)
    } else if (seen === askedWith) {
      seen = null
    }
    askedWith = null
    consider()
  }

  private fun advance(lease: Long, front: Long) {
    if (lease <= this.lease && front <= interval) return
    if (lease > this.lease) leftUnread = false
    this.lease = maxOf(this.lease, lease)
    interval = maxOf(interval, front)
    sent = null
    asking = null
    askedWith = null
    if (seen?.let { it.front < interval } == true) seen = null
  }

  private fun consider() {
    hostSeen = lastVisitedAt()
    if (asking != null || leftUnread) return
    val drawn = seen ?: return
    if (drawn.front != front() || !drawn.visible.holds()) return
    val proof = drawn.proof
    if (proof.session != currentOn()) return
    val hostAt = lastVisitedAt()
    val held = sent?.takeUnless { it.hostAt != hostAt && hostAt < it.through }
    sent = held
    if (held != null && held.session == proof.session && held.completedRun == proof.completedRun) return
    val visitedAt = maxOf(proof.activityAt, proof.completedAt)
    if (!visitedAt.isPresent || hostAt >= visitedAt || marks.covers(thread, visitedAt, hostAt)) return
    val request = VisitRequest(lease, drawn.front, proof.session, proof.completedRun, visitedAt, drawn.visible)
    asking = request
    askedWith = drawn
    ask(request)
  }
}
