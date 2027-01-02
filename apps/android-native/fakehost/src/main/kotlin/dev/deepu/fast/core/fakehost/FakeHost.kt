package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class ClientRequest(val connection: Int, val id: String, val tag: String, val payload: JsonObject)

/** A server frame about to leave the host: its place in the host's whole outbound sequence, and what it is. */
data class OutboundFrame(val index: Int, val connection: Int, val requestId: String?, val tag: String, val text: String)

sealed interface Reply {
  data class Success(val value: JsonElement) : Reply

  data class Fail(val error: JsonObject) : Reply

  data class Die(val defect: String) : Reply

  /** The host takes the request and never answers it, as a lost reply on a healthy socket. */
  data object Silent : Reply
}

fun interface CallHandler {
  fun handle(request: ClientRequest): Reply
}

fun interface StreamHandler {
  fun open(stream: HostStream)
}

/**
 * The host's end of one subscription. Values pass through the request's shaping before they are
 * framed. As upstream's RPC server does, a stream holds one unacknowledged chunk at a time: values
 * emitted meanwhile wait and leave together as the next chunk once the client acknowledges, and the
 * exit follows the last acknowledgement.
 */
class HostStream internal constructor(val request: ClientRequest, private val connection: FakeHost.Connection, private val shape: (List<JsonElement>) -> List<JsonElement>) {
  @Volatile var open = true
    private set

  var acks = 0
    private set

  private var awaitingAck = false
  private var ending = false
  private val waiting = ArrayList<JsonElement>()

  fun emit(vararg values: JsonElement) = emit(values.toList())

  fun emit(values: List<JsonElement>) = enqueue(shape(values))

  /** Replays recorded chunk values exactly as recorded, with no shaping. */
  fun replay(chunks: JsonArray) {
    for (chunk in chunks) enqueue(((chunk as JsonObject)["values"] as JsonArray).toList())
  }

  fun end() {
    if (!open || ending) return
    ending = true
    if (!awaitingAck) exit()
  }

  /** Ends the stream with a typed failure, as a host that refuses the subscribe. */
  fun fail(error: JsonObject) {
    if (!open) return
    open = false
    connection.send(request.id, "Exit", HostWire.exitFail(request.id, error))
  }

  internal fun acknowledged() {
    acks++
    awaitingAck = false
    if (waiting.isNotEmpty()) flush() else if (ending) exit()
  }

  internal fun interrupted() {
    if (!open) return
    open = false
    connection.send(request.id, "Exit", HostWire.exitInterrupt(request.id))
  }

  private fun enqueue(values: List<JsonElement>) {
    if (!open || ending || values.isEmpty()) return
    waiting += values
    if (!awaitingAck) flush()
  }

  private fun flush() {
    awaitingAck = true
    val values = waiting.toList()
    waiting.clear()
    connection.send(request.id, "Chunk", HostWire.chunk(request.id, values))
  }

  private fun exit() {
    open = false
    connection.send(request.id, "Exit", HostWire.exitSuccess(request.id, JsonNull))
  }
}

/** A narrow network as one connection sees it: what is sent waits until everything sent before it on that connection has passed. */
class SlowLink(private val downBytesPerMs: Int, private val upBytesPerMs: Int, private val nowMs: () -> Long) {
  private var downFreeAtMs = 0L
  private var upFreeAtMs = 0L

  internal fun down(bytes: Int): Long {
    downFreeAtMs = maxOf(downFreeAtMs, nowMs()) + bytes / downBytesPerMs
    return downFreeAtMs - nowMs()
  }

  internal fun up(bytes: Int): Long {
    upFreeAtMs = maxOf(upFreeAtMs, nowMs()) + bytes / upBytesPerMs
    return upFreeAtMs - nowMs()
  }
}

/**
 * A scripted T3 host on the test's virtual clock. It speaks the RPC wire (requests, chunks, acks,
 * exits, ping and pong) on sockets and answers HTTP. Every frame in either direction takes
 * [latencyMs]; [faults] can kill a socket at any frame boundary, add delay to chosen frames (which
 * reorders them), or drop them.
 *
 * A socket delivers one frame at a time, so [scope] must run one coroutine at a time, and callers
 * drive the host and its [FakeWorld] from that same thread.
 */
class FakeHost(private val scope: CoroutineScope) : WireSocketFactory, HttpTransport {
  var latencyMs: Long = 1

  /** With it a socket also takes the two round trips of a real one to open, and every frame the time its bytes need. Each socket gets its own, so a new one is not held up by what an older one still carries. */
  var slowLink: (() -> SlowLink)? = null

  /** Whether a client that asks for it gets large messages in parts, as every host since late 2026 does. */
  var splitsFrames = true
  val faults = Faults()
  private val calls = HashMap<String, CallHandler>()
  private val streams = HashMap<String, StreamHandler>()
  private var http: (HttpRequest) -> HttpResponse = { HttpResponse(404, "") }
  private val connectionList = ArrayList<Connection>()
  private val requestLog = ArrayList<ClientRequest>()
  private val outbound = ArrayList<OutboundFrame>()
  private var outboundCount = 0
  private var clientFrames = 0

  /** Whether [sent] keeps each frame. A measurement of the client's heap turns it off. */
  var keepsFrames = true
  var refuseUpgrades: Int? = null

  /** Answers like a host that listens before it serves: every request and upgrade gets 503 `starting`. */
  @Volatile var startingUp = false

  /** Runs inside the client's own write of each frame, before the host has taken it. */
  var onClientWrite: ((String) -> Unit)? = null

  val requests: List<ClientRequest>
    get() = synchronized(this) { requestLog.toList() }

  val sent: List<OutboundFrame>
    get() = synchronized(this) { outbound.toList() }

  val connections: List<Connection>
    get() = synchronized(this) { connectionList.toList() }

  /** How many client frames the host took so far, the range [Faults.killAfterClientFrame] counts in. */
  val received: Int
    get() = synchronized(this) { clientFrames }

  @Volatile var unsupported: Set<String> = emptySet()
  @Volatile var denied: Set<String> = emptySet()

  fun onCall(tag: String, handler: CallHandler) {
    calls[tag] = handler
  }

  fun onStream(tag: String, handler: StreamHandler) {
    streams[tag] = handler
  }

  fun clearStream(tag: String) {
    streams.remove(tag)
  }

  fun onHttp(handler: (HttpRequest) -> HttpResponse) {
    http = handler
  }

  fun requestsFor(tag: String): List<ClientRequest> = requests.filter { it.tag == tag }

  /** Kills every open socket now, as a network drop does. */
  fun killAll() = connections.forEach { it.kill() }

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
    val connection = synchronized(this) { Connection(connectionList.size, url, headers, listener).also { connectionList += it } }
    scope.launch {
      delay(if (slowLink == null) latencyMs else 4 * latencyMs)
      val refusal = if (startingUp) 503 else refuseUpgrades
      if (refusal != null) connection.refuse(refusal) else connection.accept()
    }
    return connection
  }

  /** Answers on the host's own dispatcher, as a network does, whatever the caller runs on. */
  override suspend fun execute(request: HttpRequest): HttpResponse =
    withContext(scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext) {
      delay(latencyMs)
      if (faults.httpDown) throw TransportUnreachable("host unreachable")
      val response = if (startingUp) HttpResponse(503, """{"status":"starting","migration":null}""") else http(request)
      delay(latencyMs)
      response
    }

  private companion object {
    const val PART_CHARS = 48 * 1024
  }

  class Faults {
    var killAtServerFrame: Int? = null
    var killAfterClientFrame: Int? = null
    var httpDown = false
    private val delays = ArrayList<Pair<(OutboundFrame) -> Boolean, Long>>()
    private val drops = ArrayList<(OutboundFrame) -> Boolean>()

    fun delay(extraMs: Long, match: (OutboundFrame) -> Boolean) {
      delays += match to extraMs
    }

    /** Client frames the socket refuses to write, as a socket that is closing does; it then closes. */
    var refuseWrite: (String) -> Boolean = { false }

    fun drop(match: (OutboundFrame) -> Boolean) {
      drops += match
    }

    internal fun extraDelay(frame: OutboundFrame): Long = delays.filter { it.first(frame) }.sumOf { it.second }

    internal fun dropped(frame: OutboundFrame): Boolean = drops.any { it(frame) }
  }

  inner class Connection internal constructor(val index: Int, val url: String, val headers: List<Pair<String, String>>, private val listener: WireListener) : WireSocket {
    @Volatile var open = false
      private set

    @Volatile private var ended = false
    private val link = slowLink?.invoke()
    private val subscriptions = HashMap<String, HostStream>()

    internal fun accept() {
      synchronized(this) {
        if (ended) return
        open = true
      }
      listener.onOpen()
    }

    internal fun refuse(code: Int) {
      synchronized(this) {
        if (ended) return
        ended = true
      }
      listener.onClosed(IOException("upgrade refused"), code)
    }

    override fun send(text: String): Boolean {
      if (!open) return false
      if (faults.refuseWrite(text)) {
        scope.launch { kill() }
        return false
      }
      onClientWrite?.invoke(text)
      val passes = link?.up(text.length) ?: 0
      scope.launch {
        delay(latencyMs + passes)
        if (open) receive(text)
      }
      return true
    }

    override fun close() = end(null)

    override fun cancel() = end(IOException("cancelled"))

    fun kill() = end(IOException("killed"))

    fun heartbeat() = send(null, "Pong", """{"_tag":"Pong"}""")

    private fun end(failure: Throwable?) {
      val toInterrupt =
        synchronized(this) {
          if (ended) return
          ended = true
          open = false
          subscriptions.values.toList().also { subscriptions.clear() }
        }
      for (stream in toInterrupt) stream.interrupted()
      listener.onClosed(failure, null)
    }

    internal fun send(requestId: String?, tag: String, text: String) {
      if (!open) return
      val frame = synchronized(this@FakeHost) { OutboundFrame(outboundCount++, index, requestId, tag, text).also { if (keepsFrames) outbound += it } }
      if (frame.index == faults.killAtServerFrame) {
        scope.launch {
          delay(latencyMs)
          kill()
        }
        open = false
        return
      }
      if (faults.dropped(frame)) return
      val messages = if (splitsFrames && "frameParts=1" in url) text.chunked(PART_CHARS) else listOf(text)
      for ((at, message) in messages.withIndex()) {
        val passes = link?.down(message.length) ?: 0
        scope.launch {
          delay(latencyMs + faults.extraDelay(frame) + passes)
          if (!ended) listener.onMessage(if (at < messages.lastIndex) "\u001e$message" else message)
        }
      }
    }

    private fun receive(text: String) {
      val frames = when (val root = FakeWireJson.parseToJsonElement(text)) {
        is JsonArray -> root.map { it as JsonObject }
        else -> listOf(root as JsonObject)
      }
      for (frame in frames) {
        if (!open) return
        val position = synchronized(this@FakeHost) { clientFrames++ }
        handle(frame)
        if (position == faults.killAfterClientFrame) kill()
      }
    }

    private fun handle(frame: JsonObject) {
      val requestId = (frame["requestId"] as? JsonPrimitive)?.content
      when ((frame["_tag"] as? JsonPrimitive)?.content) {
        "Ping" -> send(null, "Pong", HostWire.PONG)
        "Ack" -> synchronized(this) { subscriptions[requestId] }?.acknowledged()
        "Interrupt" -> synchronized(this) { subscriptions.remove(requestId) }?.interrupted()
        "Request" -> request(frame)
      }
    }

    private fun request(frame: JsonObject) {
      val id = (frame["id"] as JsonPrimitive).content
      val tag = (frame["tag"] as JsonPrimitive).content
      val request = ClientRequest(index, id, tag, frame["payload"] as? JsonObject ?: JsonObject(emptyMap()))
      synchronized(this@FakeHost) { requestLog += request }
      val stream = streams[tag]
      if (stream != null) {
        val shape: (List<JsonElement>) -> List<JsonElement> =
          when (tag) {
            "orchestration.subscribeThread" -> { values -> HostWire.shapeThreadValues(request.payload, values) }
            "orchestration.subscribeShell" -> { values -> HostWire.shapeShellValues(request.payload, values) }
            else -> { values -> values }
          }
        val host = HostStream(request, this, shape)
        synchronized(this) {
          if (!open) return
          subscriptions[id] = host
        }
        if (host.open) stream.open(host)
        return
      }
      val operation = (request.payload["type"] as? JsonPrimitive)?.content
      val reply = when {
        tag in denied || operation in denied -> Reply.Fail(JsonObject(mapOf("_tag" to JsonPrimitive("EnvironmentAuthorizationError"), "message" to JsonPrimitive("Access denied"))))
        tag in unsupported || operation in unsupported -> Reply.Die("Unknown request tag: $tag")
        else -> calls[tag]?.handle(request) ?: Reply.Die("Unknown request tag: $tag")
      }
      when (reply) {
        is Reply.Success -> send(id, "Exit", HostWire.exitSuccess(id, reply.value))
        is Reply.Fail -> send(id, "Exit", HostWire.exitFail(id, reply.error))
        is Reply.Die -> send(id, "Exit", HostWire.exitDie(id, reply.defect))
        Reply.Silent -> Unit
      }
    }
  }
}
