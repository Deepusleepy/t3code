package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.VisitProof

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
 * What one thread owner knows about visits. A visit is due once per drawn current frame of a
 * session, and once more when a newer completed run is drawn. Each foreground interval and each
 * lease starts again from nothing, and only what a request carried is ever recorded as sent. A
 * report can reach the owner before the engine forwards the open or the return it belongs to, so
 * whichever arrives first starts the interval, and an older one never wipes a newer report.
 */
internal class Visits(
  private val front: () -> Long,
  private val currentOn: () -> Long,
  private val lastVisitedAt: () -> Timestamp,
  private val ask: (VisitRequest) -> Unit,
) {
  private class Drawn(val proof: VisitProof, val visible: StillVisible, val front: Long)

  private class Sent(val session: Long, val completedRun: RunId?)

  private var lease = 0L
  private var interval = Long.MIN_VALUE
  private var seen: Drawn? = null
  private var sent: Sent? = null
  private var asking: VisitRequest? = null
  private var askedWith: Drawn? = null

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

  fun visited(request: VisitRequest, left: Boolean) {
    if (request !== asking) return
    asking = null
    if (left) sent = Sent(request.session, request.completedRun) else if (seen === askedWith) seen = null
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
    if (asking != null) return
    val drawn = seen ?: return
    if (drawn.front != front() || !drawn.visible.holds()) return
    val proof = drawn.proof
    if (proof.session != currentOn()) return
    val held = sent
    if (held != null && held.session == proof.session && held.completedRun == proof.completedRun) return
    val visitedAt = maxOf(proof.activityAt, proof.completedAt)
    if (!visitedAt.isPresent || lastVisitedAt() >= visitedAt) return
    val request = VisitRequest(lease, drawn.front, proof.session, proof.completedRun, visitedAt, drawn.visible)
    asking = request
    askedWith = drawn
    ask(request)
  }
}
