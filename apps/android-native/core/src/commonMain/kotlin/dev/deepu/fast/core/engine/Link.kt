package dev.deepu.fast.core.engine

import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What a [Link] tells its engine. Both are called from the link's own coroutine and must only hand the news on. */
internal interface LinkEvents {
  fun up(session: SessionPort)

  /** Called once for every [up], after the session was closed. */
  fun down(session: SessionPort)
}

/**
 * The connect loop of one engine: one socket at a time, a wait that grows while connecting keeps
 * failing, and a way to cut that wait short. It holds nothing of the engine's and changes nothing
 * in it; it reports each session coming and going, and the engine starts, pauses and hurries it
 * from its own turn.
 */
internal class Link(private val connector: SessionConnector, private val bounds: EngineBounds, private val nowMs: () -> Long, private val scope: CoroutineScope, private val events: LinkEvents) {
  private val published = MutableStateFlow<LinkState>(LinkState.Connecting)
  private val hurried = Channel<Unit>(Channel.CONFLATED)
  private var job: Job? = null

  val state: StateFlow<LinkState> = published.asStateFlow()

  /** How many chunks per acknowledgement the host last said it supports. The next connect asks with it. */
  @Volatile var ackWindow = 1

  val isRunning: Boolean
    get() = job?.isActive == true

  fun start() {
    if (!isRunning) job = scope.launch { run() }
  }

  /** Closes the socket and stops connecting until [start]. */
  fun pause() {
    job?.cancel()
    job = null
    published.value = LinkState.Offline("paused in the background", null)
  }

  /** Ends the wait before the next connect, now or as soon as one begins. Whoever closes a socket it no longer trusts calls this first. */
  fun hurry() {
    hurried.trySend(Unit)
  }

  private suspend fun run() {
    var failures = 0
    while (true) {
      published.value = LinkState.Connecting
      var reason = "unreachable"
      val opened =
        try {
          connector.connect(ackWindow)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: ConnectFailure) {
          if (failure.kind == ConnectFailureKind.Unauthorized) {
            published.value = LinkState.Unauthorized
            return
          }
          null
        } catch (failure: Exception) {
          reason = failure.message ?: reason
          null
        }
      if (opened == null) {
        failures++
      } else {
        val upAtMs = nowMs()
        hurried.tryReceive()
        published.value = LinkState.Online
        events.up(opened)
        try {
          reason = opened.ended.await().reason
        } finally {
          opened.close()
          events.down(opened)
        }
        failures = if (nowMs() - upAtMs >= bounds.healthyMs) 0 else failures + 1
      }
      val waitMs = if (failures == 0 || hurried.tryReceive().isSuccess) 0 else minOf(bounds.connectBaseMs shl minOf(failures - 1, 16), bounds.connectMaxMs)
      published.value = LinkState.Offline(reason, waitMs)
      if (waitMs > 0) withTimeoutOrNull(waitMs) { hurried.receive() }
    }
  }
}
