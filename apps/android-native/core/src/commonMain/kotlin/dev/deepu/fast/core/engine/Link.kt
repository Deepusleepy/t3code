package dev.deepu.fast.core.engine

import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal interface LinkEvents {
  fun up(session: SessionPort)

  fun down(session: SessionPort)
}

internal class Link(
  private val connector: SessionConnector,
  private val bounds: EngineBounds,
  private val nowMs: () -> Long,
  private val scope: CoroutineScope,
  networkAvailable: Boolean,
  private val events: LinkEvents,
) {
  private val published = MutableStateFlow<LinkState>(LinkState.Connecting)
  private val hurried = Channel<Unit>(Channel.CONFLATED)
  private var job: Job? = null

  val state: StateFlow<LinkState> = published.asStateFlow()

  @Volatile var ackWindow: Lazy<Int> = lazyOf(1)
  @Volatile var networkAvailable = networkAvailable
    private set
  @Volatile private var networkBecameAvailable = false

  val isRunning: Boolean
    get() = job?.isActive == true

  fun start() {
    if (!isRunning) job = scope.launch { run() }
  }

  fun pause() {
    job?.cancel()
    job = null
    if (published.value != LinkState.Unauthorized) published.value = LinkState.Offline("paused in the background", null)
  }

  fun setNetwork(available: Boolean) {
    val changed = networkAvailable != available
    networkAvailable = available
    if (available) networkBecameAvailable = true
    if (changed || available) {
      connector.networkChanged()
      hurried.trySend(Unit)
    }
  }

  fun hurry() {
    hurried.trySend(Unit)
  }

  private suspend fun run() {
    var failures = 0
    while (true) {
      if (!networkAvailable) {
        published.value = LinkState.Offline("no network", null)
        hurried.receive()
        while (!networkAvailable) hurried.receive()
        failures = 0
        networkBecameAvailable = false
      }
      published.value = LinkState.Connecting
      var reason = "unreachable"
      val opened =
        try {
          connector.connect(ackWindow.value)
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
        networkBecameAvailable = false
        published.value = LinkState.Online
        events.up(opened)
        try {
          val unauthorized = connector.unauthorized
          val loss =
            if (unauthorized == null) opened.ended.await()
            else awaitEndOrUnauthorized(opened.ended, unauthorized)
          if (loss == null) {
            published.value = LinkState.Unauthorized
            return
          }
          reason = loss.reason
        } finally {
          opened.close()
          events.down(opened)
        }
        failures = if (nowMs() - upAtMs >= bounds.healthyMs) 0 else failures + 1
      }
      if (!networkAvailable) continue
      if (networkBecameAvailable) {
        networkBecameAvailable = false
        failures = 0
      }
      val waitMs = if (failures == 0 || hurried.tryReceive().isSuccess) 0 else minOf(bounds.connectBaseMs shl minOf(failures - 1, 16), bounds.connectMaxMs)
      published.value = LinkState.Offline(reason, waitMs)
      if (waitMs > 0) withTimeoutOrNull(waitMs) { hurried.receive() }
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun awaitEndOrUnauthorized(ended: Deferred<SessionLoss>, unauthorized: Deferred<*>): SessionLoss? {
    if (unauthorized.isCompleted) return null
    if (ended.isCompleted) return ended.await()
    val result = CompletableDeferred<SessionLoss?>()
    val endHandle =
      ended.invokeOnCompletion { cause ->
        if (cause != null) result.completeExceptionally(cause) else result.complete(ended.getCompleted())
      }
    val authHandle = unauthorized.invokeOnCompletion { result.complete(null) }
    return try {
      result.await()
    } finally {
      endHandle.dispose()
      authHandle.dispose()
    }
  }
}
