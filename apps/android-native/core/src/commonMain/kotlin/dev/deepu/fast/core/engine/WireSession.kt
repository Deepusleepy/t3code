package dev.deepu.fast.core.engine

import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RequestNotSent
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.net.SessionEnd
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.jsonObjectOf
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.DispatchOutcome
import dev.deepu.fast.core.outbox.dispatchOutcome
import dev.deepu.fast.core.wire.FrameSink
import dev.deepu.fast.core.wire.FrameSlicer
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One authorized socket behind [SessionPort]. Frames are routed on the socket's own thread as they
 * arrive: a chunk reaches its stream as bounds into the frame text and nothing is parsed to route
 * it, so a pong or an exit never waits behind a large chunk. Streams and pending calls are held in
 * maps that are replaced, never changed, so routing takes no lock. A session never reconnects.
 */
@OptIn(ExperimentalAtomicApi::class)
class WireSession
private constructor(
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val liveness: Liveness,
  private val ackWindow: Int,
) : SessionPort, WireListener {
  private class Stream(val id: String, val sink: StreamSink) {
    val ackFrame = RpcFrames.ack(id)
    val received = AtomicInt(0)
  }

  private class Call(val tag: String, val reply: CompletableDeferred<JsonElement>)

  private class Sent(val id: String, val call: Call)

  private val streams = AtomicReference<Map<String, Stream>>(emptyMap())
  private val calls = AtomicReference<Map<String, Call>>(emptyMap())
  private val probe = AtomicReference<CompletableDeferred<Boolean>?>(null)
  private val requestIds = AtomicLong(0)
  private val opened = CompletableDeferred<Unit>()
  private val loss = CompletableDeferred<SessionLoss>()
  private val slicer = FrameSlicer()
  private lateinit var socket: WireSocket
  private var watch: Job? = null

  @Volatile private var refusedWith: Int? = null
  @Volatile private var lastInboundMs = 0L
  @Volatile private var firstPingMs = NO_PING
  @Volatile private var lastPingMs = NO_PING

  override val ended: Deferred<SessionLoss>
    get() = loss

  private val config = CompletableDeferred<ServerInfo>()

  override val info: Deferred<ServerInfo>
    get() = config

  override val commands: CommandPort = CommandPort { payload ->
    val sent = write(CommandWire.DISPATCH, payload) ?: return@CommandPort NOT_SENT
    scope.async(start = CoroutineStart.UNDISPATCHED) { dispatchOutcome { reply(sent) } }
  }

  companion object {
    private const val NO_PING = -1L
    private val NOT_SENT = CompletableDeferred<DispatchOutcome>(DispatchOutcome.NotSent)
    const val MAX_ACK_WINDOW = 4

    /**
     * Opens the socket and asks the host about itself in the same breath. [ackWindow] above 1 must
     * also be in [url] as `ackWindow`, and only for a host that advertises `wsAckWindow`.
     */
    suspend fun open(
      factory: WireSocketFactory,
      url: String,
      headers: List<Pair<String, String>>,
      scope: CoroutineScope,
      nowMs: () -> Long,
      liveness: Liveness = Liveness(),
      ackWindow: Int = 1,
    ): WireSession {
      val session = WireSession(scope, nowMs, liveness, ackWindow.coerceIn(1, MAX_ACK_WINDOW))
      session.socket = factory.open(url, headers, session)
      val inTime =
        try {
          withTimeoutOrNull(liveness.openTimeoutMs) { session.opened.await() }
        } catch (cancelled: CancellationException) {
          session.socket.cancel()
          throw cancelled
        }
      if (inTime == null) {
        session.socket.cancel()
        session.end(SessionLoss("open timed out"))
      }
      if (session.loss.isCompleted) {
        val code = session.refusedWith
        throw ConnectFailure(if (code == 401 || code == 403) ConnectFailureKind.Unauthorized else ConnectFailureKind.Unreachable)
      }
      session.lastInboundMs = nowMs()
      scope.launch(start = CoroutineStart.UNDISPATCHED) { session.askConfig() }
      session.watch = scope.launch { session.watchLiveness() }
      return session
    }

    internal fun serverInfo(config: JsonElement): ServerInfo {
      val root = config as? JsonObject ?: throw WireFault("server config is not an object")
      val environment = root.obj("environment") ?: throw WireFault("server config without environment")
      return ServerInfo(
        build = environment.string("serverVersion") ?: throw WireFault("server config without a version"),
        migration = environment.long("databaseMigration")?.toInt(),
        threadMarker = root.bool("threadResumeCompletionMarker") == true,
        shellMarker = root.bool("shellResumeCompletionMarker") == true,
        ackWindow = environment.obj("capabilities")?.long("wsAckWindow")?.toInt(),
      )
    }
  }

  private suspend fun askConfig() {
    try {
      config.complete(serverInfo(call(SubscribeWire.CONFIG, "{}")))
    } catch (cancelled: CancellationException) {
      config.cancel(cancelled)
      throw cancelled
    } catch (failure: Exception) {
      config.completeExceptionally(failure)
    }
  }

  override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
    val stream = Stream(nextId(), sink)
    put(streams, stream.id, stream)
    val sent = !loss.isCompleted && socket.send(request(stream.id, tag, payload))
    if (!sent && take(streams, stream.id) != null) sink.ended(StreamEnd.Lost)
    return Handle(stream)
  }

  private inner class Handle(private val stream: Stream) : StreamHandle {
    override fun ack() {
      if ((ackWindow == 1 || stream.received.incrementAndFetch() % ackWindow == 0) && !loss.isCompleted) socket.send(stream.ackFrame)
    }

    override fun cancel() {
      if (take(streams, stream.id) != null && !loss.isCompleted) socket.send(RpcFrames.interrupt(stream.id))
    }
  }

  /** One ping is out at a time. A caller that arrives while it is waits for the same answer. */
  override suspend fun probe(timeoutMs: Long): Boolean {
    while (true) {
      if (loss.isCompleted) return false
      val shared = probe.load()
      if (shared != null) return withTimeoutOrNull(timeoutMs) { shared.await() } == true
      val mine = CompletableDeferred<Boolean>()
      if (!probe.compareAndSet(null, mine)) continue
      val alive = socket.send(RpcFrames.PING) && withTimeoutOrNull(timeoutMs) { mine.await() } == true
      probe.compareAndSet(mine, null)
      mine.complete(alive)
      return alive
    }
  }

  override fun close() {
    socket.close()
    end(SessionLoss("closed by the client"))
  }

  /** One unary call. [payload] is the request's JSON object as text. */
  suspend fun call(tag: String, payload: String): JsonElement =
    reply(write(tag, payload) ?: throw RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))

  private fun write(tag: String, payload: String): Sent? {
    val id = nextId()
    val call = Call(tag, CompletableDeferred())
    put(calls, id, call)
    if (!loss.isCompleted && socket.send(request(id, tag, payload))) return Sent(id, call)
    take(calls, id)
    return null
  }

  private suspend fun reply(sent: Sent): JsonElement =
    try {
      withTimeoutOrNull(liveness.replyTimeoutMs) { sent.call.reply.await() } ?: throw ReplyTimeout(sent.call.tag)
    } finally {
      take(calls, sent.id)
    }

  override fun onOpen() {
    opened.complete(Unit)
  }

  override fun onMessage(text: String) {
    lastInboundMs = nowMs()
    if (firstPingMs != NO_PING) firstPingMs = NO_PING
    if (lastPingMs != NO_PING) lastPingMs = NO_PING
    if (probe.load() != null) probe.exchange(null)?.complete(true)
    try {
      slicer.slice(text, router)
    } catch (fault: RuntimeException) {
      socket.cancel()
      end(SessionLoss("unreadable frame: ${fault.message}"))
    }
  }

  override fun onClosed(failure: Throwable?, httpCode: Int?) {
    refusedWith = httpCode
    end(SessionLoss(failure?.message ?: "closed by the host"))
    opened.complete(Unit)
  }

  private val router =
    object : FrameSink {
      override fun chunk(requestId: String, text: String, start: Int, end: Int) {
        streams.load()[requestId]?.sink?.chunk(text, start, end)
      }

      override fun exit(requestId: String, text: String, start: Int, end: Int) {
        val call = take(calls, requestId)
        val stream = if (call == null) take(streams, requestId) else null
        if (call == null && stream == null) return
        val frame = RpcFrames.parseOne(jsonObjectOf("_tag" to JsonPrimitive("Exit"), "requestId" to JsonPrimitive(requestId), "exit" to WireJson.parseToJsonElement(text.substring(start, end))))
        val result = (frame as ServerFrame.Exit).result
        if (call != null) {
          when (result) {
            is ExitResult.Success -> call.reply.complete(result.value)
            is ExitResult.Failure -> call.reply.completeExceptionally(RpcFailed(call.tag, result))
          }
        } else {
          stream?.sink?.ended(streamEnd(result))
        }
      }

      override fun defect(text: String, start: Int, end: Int) {
        socket.cancel()
        end(SessionLoss("protocol defect: ${text.substring(start, end)}"))
      }

      override fun ping() = Unit

      override fun pong() = Unit

      override fun eof() = Unit

      override fun unknown() = Unit
    }

  private fun streamEnd(result: ExitResult): StreamEnd {
    val failure = result as? ExitResult.Failure ?: return StreamEnd.Completed
    val tags = failure.causes.mapNotNull { ((it as? FailureCause.Fail)?.error as? JsonObject)?.string("_tag") }
    val kind =
      when {
        FORBIDDEN in tags -> RefusalKind.Forbidden
        PROJECTION in tags -> RefusalKind.Projection
        else -> RefusalKind.Other
      }
    return StreamEnd.Refused(kind, tags.firstOrNull() ?: "stream failed")
  }

  private fun end(reason: SessionLoss) {
    if (!loss.complete(reason)) return
    watch?.cancel()
    probe.exchange(null)?.complete(false)
    val lost = ConnectionLost(SessionEnd.Closed(TransportUnreachable(reason.reason), null))
    for (call in calls.exchange(emptyMap()).values) call.reply.completeExceptionally(lost)
    for (stream in streams.exchange(emptyMap()).values) stream.sink.ended(StreamEnd.Lost)
  }

  private suspend fun watchLiveness() {
    while (!loss.isCompleted) {
      val now = nowMs()
      val idle = now - lastInboundMs
      if (idle >= liveness.idleBeforePingMs && (lastPingMs == NO_PING || now - lastPingMs >= liveness.pingEveryMs)) {
        socket.send(RpcFrames.PING)
        if (firstPingMs == NO_PING) firstPingMs = now
        lastPingMs = now
      }
      val firstPing = firstPingMs
      if (firstPing != NO_PING && now >= maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPing + liveness.pongGraceMs)) {
        socket.cancel()
        end(SessionLoss("the host stopped answering"))
        return
      }
      val nextPing = if (lastPingMs == NO_PING) lastInboundMs + liveness.idleBeforePingMs else lastPingMs + liveness.pingEveryMs
      val deadline = if (firstPing == NO_PING) Long.MAX_VALUE else maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPing + liveness.pongGraceMs)
      delay((minOf(nextPing, deadline) - nowMs()).coerceIn(10, liveness.idleBeforePingMs))
    }
  }

  private fun nextId(): String = requestIds.incrementAndFetch().toString()

  private fun request(id: String, tag: String, payload: String): String =
    buildString(payload.length + tag.length + 64) {
      append("{\"_tag\":\"Request\",\"id\":\"").append(id).append("\",\"tag\":\"").append(tag).append("\",\"payload\":").append(payload).append(",\"headers\":[]}")
    }

  private fun <T> put(map: AtomicReference<Map<String, T>>, id: String, value: T) {
    while (true) {
      val current = map.load()
      if (map.compareAndSet(current, current + (id to value))) return
    }
  }

  private fun <T> take(map: AtomicReference<Map<String, T>>, id: String): T? {
    while (true) {
      val current = map.load()
      val value = current[id] ?: return null
      if (map.compareAndSet(current, current - id)) return value
    }
  }
}

private const val FORBIDDEN = "EnvironmentAuthorizationError"
private const val PROJECTION = "OrchestrationV2GetThreadProjectionError"
