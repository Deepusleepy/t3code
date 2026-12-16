package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.VisitProof
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether the screen that drew a frame still shows it: its handle is open and the app is in front. Read where a visit would leave. */
internal fun interface StillVisible {
  fun holds(): Boolean
}

/** One visit, the same object from the owner's ask to the engine's reply, carrying everything it was asked with. */
internal class VisitRequest(
  val lease: Long,
  val front: Long,
  val session: Long,
  val completedRun: RunId?,
  val visitedAt: Timestamp,
  val visible: StillVisible,
)

/**
 * The newest visit the host acknowledged per thread, kept for the engine's life so it covers that
 * watermark on any socket. [hostAt] is the host's last visit as the thread read when the ack came:
 * while the host still reports that, its record of the ack has not arrived yet.
 */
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

  private inline fun update(change: (Map<ThreadId, Mark>) -> Map<ThreadId, Mark>) {
    while (true) {
      val held = marks.load()
      if (marks.compareAndSet(held, change(held))) return
    }
  }
}

/**
 * What one thread owner knows about visits. A visit is due once per drawn current frame of a
 * session, and once more when a newer completed run is drawn. Each foreground interval and each
 * lease starts again from nothing, and only what a request carried is ever recorded as sent. A
 * report can reach the owner before the engine forwards the open or the return it belongs to, so
 * whichever arrives first starts the interval, and an older one never wipes a newer report. A
 * visit the host acknowledged also covers its watermark on later sockets through [VisitMarks],
 * until a host record shows the thread's last visit below it.
 */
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

  fun opened(lease: Long) = advance(lease, interval)

  fun cameToFront(front: Long) = advance(lease, front)

  /** The last lease ended: nothing drawn so far counts for a visit. */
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

  /** The thread changed: a new host record of its last visit may reopen the frame on screen. */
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
    this.lease = maxOf(this.lease, lease)
    interval = maxOf(interval, front)
    sent = null
    asking = null
    askedWith = null
    if (seen?.let { it.front < interval } == true) seen = null
  }

  private fun consider() {
    hostSeen = lastVisitedAt()
    if (asking != null) return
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
