package dev.deepu.fast.core.net

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.concurrent.Volatile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class Liveness(
  val idleBeforePingMs: Long = 5_000,
  val pingEveryMs: Long = 5_000,
  val inboundTimeoutMs: Long = 15_000,
  val pongGraceMs: Long = 5_000,
  val openTimeoutMs: Long = 15_000,
  val replyTimeoutMs: Long = 30_000,
)

sealed interface SessionEnd {
  data class Closed(val failure: Throwable?, val httpCode: Int?) : SessionEnd

  data object LivenessTimeout : SessionEnd

  data class ProtocolDefect(val defect: JsonElement) : SessionEnd

  data object ClosedByClient : SessionEnd
}

class ConnectionLost(val end: SessionEnd) : RuntimeException("connection lost: $end")

/** The socket stayed up but no reply came; the server may or may not have acted. */
class ReplyTimeout(val tag: String) : RuntimeException("$tag got no reply")

class RpcFailed(val tag: String, val failure: ExitResult.Failure) : RuntimeException("$tag failed: ${failure.describe()}") {
  val typedError: JsonObject? = failure.causes.firstNotNullOfOrNull { (it as? FailureCause.Fail)?.error as? JsonObject }
}

sealed interface StreamEvent {
  data class Values(val values: List<JsonElement>) : StreamEvent

  data class Ended(val result: ExitResult) : StreamEvent

  data class Lost(val end: SessionEnd) : StreamEvent
}

@OptIn(ExperimentalAtomicApi::class)
private val requestIds = AtomicLong(0)

@OptIn(ExperimentalAtomicApi::class)
private fun nextRequestId(): String = requestIds.incrementAndFetch().toString()

/**
 * One authorized socket. Multiplexes unary calls and streams by request id, acknowledges each
 * chunk when its consumer takes it (so the server's credit window bounds the queue), and runs the
 * app-level ping. Inbound frames are parsed and routed in arrival order on one coroutine. A session
 * never reconnects; the environment link owns reconnects.
 */
class RpcSession
private constructor(
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val liveness: Liveness,
  internal val ackWindow: Int,
) : WireListener {
  private sealed interface Inbound {
    class Text(val text: String) : Inbound

    class Closed(val end: SessionEnd) : Inbound
  }

  private val lock = Mutex()
  private val unary = HashMap<String, Pair<String, CompletableDeferred<JsonElement>>>()
  private val streams = HashMap<String, RpcStream>()
  private val probeWaiters = ArrayList<CompletableDeferred<Boolean>>()
  private val inbox = Channel<Inbound>(Channel.UNLIMITED)
  private val opened = CompletableDeferred<Unit>()
  val ended = CompletableDeferred<SessionEnd>()
  private lateinit var socket: WireSocket
  private var jobs: List<Job> = emptyList()

  @Volatile private var lastInboundMs: Long = 0
  @Volatile private var firstPingMs: Long = -1
  @Volatile private var lastPingMs: Long = -1

  companion object {
    suspend fun open(
      factory: WireSocketFactory,
      url: String,
      headers: List<Pair<String, String>>,
      scope: CoroutineScope,
      nowMs: () -> Long,
      liveness: Liveness = Liveness(),
      ackWindow: Int = 1,
    ): RpcSession {
      val session = RpcSession(scope, nowMs, liveness, ackWindow.coerceAtLeast(1))
      session.socket = factory.open(url, headers, session)
      val router = scope.launch { session.routeInbox() }
      val ok =
        try {
          withTimeoutOrNull(liveness.openTimeoutMs) { session.opened.await() }
        } catch (cancelled: CancellationException) {
          session.closing = true
          session.socket.cancel()
          router.cancel()
          throw cancelled
        }
      if (ok == null) {
        session.closing = true
        session.socket.cancel()
        session.inbox.trySend(Inbound.Closed(SessionEnd.Closed(TransportUnreachable("open timeout"), null)))
      }
      if (session.closing) {
        val end = session.ended.await()
        router.cancel()
        throw ConnectionLost(end)
      }
      session.lastInboundMs = nowMs()
      session.jobs = listOf(router, scope.launch { session.watchLiveness() })
      return session
    }
  }

  @Volatile private var closing = false

  fun quietForMs(): Long = nowMs() - lastInboundMs

  /** Sends an app-level Ping and waits up to [timeoutMs] for any inbound traffic (including Pong). */
  suspend fun probe(timeoutMs: Long = 1_500L): Boolean {
    if (!isOpen) return false
    val waiter = CompletableDeferred<Boolean>()
    lock.withLock {
      if (!isOpen) return false
      probeWaiters.add(waiter)
    }
    if (!socket.send(RpcFrames.PING)) {
      lock.withLock { probeWaiters.remove(waiter) }
      return false
    }
    return try {
      withTimeoutOrNull(timeoutMs) { waiter.await() } == true
    } finally {
      if (!waiter.isCompleted) withContext(NonCancellable) { lock.withLock { probeWaiters.remove(waiter) } }
    }
  }

  private fun notifyInboundProbes(alive: Boolean) {
    if (probeWaiters.isEmpty()) return
    scope.launch {
      val waiters = lock.withLock {
        if (probeWaiters.isEmpty()) emptyList()
        else ArrayList(probeWaiters).also { probeWaiters.clear() }
      }
      for (w in waiters) w.complete(alive)
    }
  }

  val isOpen: Boolean
    get() = !closing && !ended.isCompleted

  suspend fun call(tag: String, payload: JsonObject): JsonElement {
    val id = nextRequestId()
    val result = CompletableDeferred<JsonElement>()
    lock.withLock {
      ended.takeIf { it.isCompleted }?.let { throw ConnectionLost(it.getCompleted()) }
      unary[id] = tag to result
    }
    try {
      if (!socket.send(RpcFrames.request(id, tag, payload))) throw ConnectionLost(SessionEnd.Closed(TransportUnreachable("send refused"), null))
      return withTimeoutOrNull(liveness.replyTimeoutMs) { result.await() } ?: throw ReplyTimeout(tag)
    } finally {
      if (!result.isCompleted) withContext(NonCancellable) { lock.withLock { unary.remove(id) } }
    }
  }

  suspend fun stream(tag: String, payload: JsonObject): RpcStream {
    val id = nextRequestId()
    val stream = RpcStream(id, tag, this)
    lock.withLock {
      ended.takeIf { it.isCompleted }?.let { throw ConnectionLost(it.getCompleted()) }
      streams[id] = stream
    }
    if (!socket.send(RpcFrames.request(id, tag, payload))) {
      lock.withLock { streams.remove(id) }
      throw ConnectionLost(SessionEnd.Closed(TransportUnreachable("send refused"), null))
    }
    return stream
  }

  internal fun ack(requestId: String) {
    if (isOpen) socket.send(RpcFrames.ack(requestId))
  }

  internal suspend fun interrupt(stream: RpcStream) {
    val removed = lock.withLock { streams.remove(stream.requestId) }
    if (removed != null && isOpen) socket.send(RpcFrames.interrupt(stream.requestId))
    stream.events.close()
  }

  fun close() {
    closing = true
    socket.close()
    inbox.trySend(Inbound.Closed(SessionEnd.ClosedByClient))
  }

  /** Ends the session at once without a closing handshake, for a socket that may already be dead. */
  fun cancel() {
    closing = true
    socket.cancel()
    inbox.trySend(Inbound.Closed(SessionEnd.ClosedByClient))
  }

  override fun onOpen() {
    opened.complete(Unit)
  }

  override fun onMessage(text: String) {
    lastInboundMs = nowMs()
    firstPingMs = -1
    lastPingMs = -1
    notifyInboundProbes(true)
    inbox.trySend(Inbound.Text(text))
  }

  override fun onClosed(failure: Throwable?, httpCode: Int?) {
    closing = true
    notifyInboundProbes(false)
    inbox.trySend(Inbound.Closed(SessionEnd.Closed(failure, httpCode)))
    opened.complete(Unit)
  }

  private suspend fun routeInbox() {
    for (inbound in inbox) {
      when (inbound) {
        is Inbound.Closed -> {
          finish(inbound.end)
          return
        }
        is Inbound.Text -> {
          val frames =
            try {
              RpcFrames.parse(inbound.text)
            } catch (error: Exception) {
              closing = true
              socket.cancel()
              finish(SessionEnd.Closed(error, null))
              return
            }
          for (frame in frames) {
            if (!route(frame)) return
          }
        }
      }
    }
  }

  private suspend fun route(frame: ServerFrame): Boolean {
    when (frame) {
      is ServerFrame.Chunk -> lock.withLock { streams[frame.requestId] }?.events?.trySend(StreamEvent.Values(frame.values))
      is ServerFrame.Exit -> {
        val pending = lock.withLock { unary.remove(frame.requestId) }
        if (pending != null) {
          when (val result = frame.result) {
            is ExitResult.Success -> pending.second.complete(result.value)
            is ExitResult.Failure -> pending.second.completeExceptionally(RpcFailed(pending.first, result))
          }
        } else {
          lock.withLock { streams.remove(frame.requestId) }?.let { stream ->
            stream.events.trySend(StreamEvent.Ended(frame.result))
            stream.events.close()
          }
        }
      }
      is ServerFrame.Defect -> {
        closing = true
        socket.cancel()
        finish(SessionEnd.ProtocolDefect(frame.defect))
        return false
      }
      ServerFrame.Ping, ServerFrame.Pong, ServerFrame.Eof, is ServerFrame.Unknown -> Unit
    }
    return true
  }

  private suspend fun finish(end: SessionEnd) {
    closing = true
    val (calls, subs, probes) =
      lock.withLock {
        if (!ended.complete(end)) return
        val calls = unary.values.toList()
        val subs = streams.values.toList()
        val probes = probeWaiters.toList()
        unary.clear()
        streams.clear()
        probeWaiters.clear()
        Triple(calls, subs, probes)
      }
    for (p in probes) p.complete(false)
    for (job in jobs) if (job != currentJobOrNull()) job.cancel()
    for ((_, deferred) in calls) deferred.completeExceptionally(ConnectionLost(end))
    for (stream in subs) {
      stream.events.trySend(StreamEvent.Lost(end))
      stream.events.close()
    }
  }

  private suspend fun currentJobOrNull(): Job? = kotlin.coroutines.coroutineContext[Job]

  private suspend fun watchLiveness() {
    while (scope.isActive && isOpen) {
      val now = nowMs()
      val idle = now - lastInboundMs
      if (idle >= liveness.idleBeforePingMs && (lastPingMs < 0 || now - lastPingMs >= liveness.pingEveryMs)) {
        socket.send(RpcFrames.PING)
        if (firstPingMs < 0) firstPingMs = now
        lastPingMs = now
      }
      if (firstPingMs >= 0) {
        val deadline = maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPingMs + liveness.pongGraceMs)
        if (now >= deadline) {
          closing = true
          inbox.trySend(Inbound.Closed(SessionEnd.LivenessTimeout))
          socket.cancel()
          return
        }
      }
      val nextPing = if (lastPingMs < 0) lastInboundMs + liveness.idleBeforePingMs else lastPingMs + liveness.pingEveryMs
      val nextDeadline =
        if (firstPingMs < 0) Long.MAX_VALUE
        else maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPingMs + liveness.pongGraceMs)
      delay((minOf(nextPing, nextDeadline) - nowMs()).coerceIn(10, liveness.idleBeforePingMs))
    }
  }
}

/** A server stream. [next] hands out chunks in order and batches Acks by the session's ackWindow. */
class RpcStream internal constructor(val requestId: String, val tag: String, private val session: RpcSession) {
  internal val events = Channel<StreamEvent>(Channel.UNLIMITED)
  private var unacked = 0

  private fun maybeAck(event: StreamEvent) {
    if (event !is StreamEvent.Values) return
    unacked++
    if (unacked >= session.ackWindow) {
      unacked = 0
      session.ack(requestId)
    }
  }

  suspend fun next(): StreamEvent {
    val event = events.receiveCatching().getOrNull() ?: return StreamEvent.Lost(SessionEnd.ClosedByClient)
    maybeAck(event)
    return event
  }

  /** Returns an immediately buffered event without suspending, or null if the channel is empty. */
  fun tryNext(): StreamEvent? {
    val result = events.tryReceive()
    if (!result.isSuccess) return null
    val event = result.getOrNull() ?: return null
    maybeAck(event)
    return event
  }

  suspend fun cancel() = session.interrupt(this)
}
