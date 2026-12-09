package t3.perf.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A direct pairing link as the server prints it: `http://host:port/#token=<credential>`. */
data class PairingLink(val httpBase: String, val credential: String) {
  companion object {
    fun parse(link: String): PairingLink {
      val uri = URI(link.trim())
      val fragment = uri.rawFragment ?: error("pairing link has no #token")
      val token = fragment.split('&').map { it.split('=', limit = 2) }
        .firstOrNull { it[0] == "token" }?.getOrNull(1)
        ?.let { URLDecoder.decode(it, "UTF-8") } ?: error("pairing link has no token")
      val port = if (uri.port == -1) "" else ":${uri.port}"
      return PairingLink("${uri.scheme}://${uri.host}$port", token)
    }
  }
}

/** What a paired client keeps: the environment's base URL and its bearer access token. */
data class Session(val httpBase: String, val accessToken: String) {
  /** OkHttp opens WebSockets from http(s) URLs. */
  val socketUrl: String
    get() = httpBase.trimEnd('/') + "/ws"
}

object T3Auth {
  /**
   * Exchanges a one-time pairing credential for a bearer access token, as client-runtime's
   * `bootstrapRemoteBearerSession` does (`POST /oauth/token`, RFC 8693 token exchange).
   */
  fun pair(http: OkHttpClient, link: PairingLink, label: String = "perf-compose"): Session {
    val body = FormBody.Builder()
      .add("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
      .add("subject_token", link.credential)
      .add("subject_token_type", "urn:t3:params:oauth:token-type:environment-bootstrap")
      .add("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
      .add("client_label", label)
      .add("client_device_type", "mobile")
      .add("client_os", "android")
      .build()
    val request = Request.Builder().url(link.httpBase.trimEnd('/') + "/oauth/token").post(body).build()
    http.newCall(request).execute().use { response ->
      val text = response.body?.string().orEmpty()
      check(response.isSuccessful) { "pairing failed: HTTP ${response.code} $text" }
      val token = Json.parseToJsonElement(text)["access_token"].str() ?: error("no access_token")
      return Session(link.httpBase, token)
    }
  }
}

/** The environment id from the public descriptor (`GET /.well-known/t3/environment`). */
fun T3Auth.environmentId(http: OkHttpClient, httpBase: String): String? = runCatching {
  val request = Request.Builder().url(httpBase.trimEnd('/') + "/.well-known/t3/environment").build()
  http.newCall(request).execute().use { Json.parseToJsonElement(it.body?.string().orEmpty())["environmentId"].str() }
}.getOrNull()

/**
 * Effect RPC over one WebSocket, JSON serialization (the server uses `RpcSerialization.layerJson`).
 * Client frames: Request / Ack / Interrupt / Ping. Server frames: Chunk / Exit / Defect / Pong.
 * Without the `frameParts` and `ackWindow` query parameters the server sends whole frames and
 * expects one Ack per Chunk, so this client needs neither the part joiner nor the ack window.
 */
class RpcSocket(
  private val http: OkHttpClient,
  private val session: Session,
  private val events: Events,
  /** Sees every text frame before it is handled (the headless-Hermes spike decodes copies). */
  private val frameTap: ((String) -> Unit)? = null,
) {
  interface Events {
    fun onOpen()
    fun onClosed(reason: String)
  }

  interface Stream {
    fun onChunk(values: JsonArray)
    fun onExit(exit: JsonElement)
  }

  private val nextId = AtomicLong(1)
  private val streams = ConcurrentHashMap<String, Stream>()
  @Volatile private var socket: WebSocket? = null
  @Volatile private var lastInbound = System.nanoTime()
  @Volatile private var closed = false
  /** Bytes of JSON received, for diagnostics. */
  val inboundBytes = AtomicLong()

  fun connect() {
    val url = session.socketUrl.toHttpUrl().newBuilder()
      .addQueryParameter("orchestrationProtocol", "2")
      .addQueryParameter("clientSurface", "mobile")
      .addQueryParameter("clientDeviceType", "phone")
      .addQueryParameter("clientOs", "android")
      .build()
    val request = Request.Builder().url(url)
      .header("authorization", "Bearer ${session.accessToken}")
      .build()
    socket = http.newWebSocket(request, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) = events.onOpen()
      override fun onMessage(webSocket: WebSocket, text: String) {
        lastInbound = System.nanoTime()
        inboundBytes.addAndGet(text.length.toLong())
        frameTap?.invoke(text)
        handle(text)
      }
      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
      }
      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish("closed $code $reason")
      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
        finish("failure ${t.javaClass.simpleName}: ${t.message} ${response?.code ?: ""}")
    })
  }

  private fun finish(reason: String) {
    if (closed) return
    closed = true
    streams.clear()
    events.onClosed(reason)
  }

  fun request(tag: String, payload: JsonObject, stream: Stream): String {
    val id = nextId.getAndIncrement().toString()
    streams[id] = stream
    send(buildJsonObject {
      put("_tag", "Request")
      put("id", id)
      put("tag", tag)
      put("payload", payload)
      put("headers", buildJsonArray { })
    })
    return id
  }

  fun interrupt(id: String) {
    if (streams.remove(id) == null) return
    send(buildJsonObject {
      put("_tag", "Interrupt")
      put("requestId", id)
      put("interruptors", buildJsonArray { })
    })
  }

  fun ping() = send(buildJsonObject { put("_tag", "Ping") })

  fun idleNanos() = System.nanoTime() - lastInbound

  fun close() {
    closed = true
    socket?.close(1000, null)
  }

  private fun send(message: JsonObject) {
    socket?.send(message.toString())
  }

  private fun handle(text: String) {
    val parsed = Json.parseToJsonElement(text)
    val messages = (parsed as? JsonArray) ?: listOf(parsed)
    for (message in messages) {
      when (message["_tag"].str()) {
        "Chunk" -> {
          val id = message["requestId"].str() ?: message["requestId"].long()?.toString() ?: continue
          val stream = streams[id] ?: continue
          // Ack first so the server can prepare the next chunk while this one is applied.
          send(buildJsonObject { put("_tag", "Ack"); put("requestId", id) })
          stream.onChunk(message["values"].arr() ?: JsonArray(emptyList()))
        }
        "Exit" -> {
          val id = message["requestId"].str() ?: message["requestId"].long()?.toString() ?: continue
          streams.remove(id)?.onExit(message["exit"] ?: JsonObject(emptyMap()))
        }
        "Defect", "ClientProtocolError" -> finish("server ${message["_tag"].str()}: ${message.toString().take(300)}")
        else -> Unit // Pong
      }
    }
  }

  companion object {
    fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.SECONDS)
      .pingInterval(0, TimeUnit.SECONDS)
      .build()
  }
}
