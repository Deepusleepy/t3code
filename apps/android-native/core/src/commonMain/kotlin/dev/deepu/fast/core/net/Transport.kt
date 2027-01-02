package dev.deepu.fast.core.net

interface WireSocket {
  fun send(text: String): Boolean

  /** A deliberate client close with the close handshake. */
  fun close()

  /** Tears the connection down at once, for a socket that may be half-open. */
  fun cancel()
}

/**
 * What a platform socket calls. Calls arrive one at a time, in the socket's order, and never overlap: [onMessage] for a frame returns before the next frame or [onClosed] is delivered. A socket that reads on several threads must serialize its calls; the client parses each frame in place and interleaved calls corrupt it.
 */
interface WireListener {
  fun onOpen()

  fun onMessage(text: String)

  /** Called once when the socket ends for any reason. `httpCode` is set when the upgrade was refused. */
  fun onClosed(failure: Throwable?, httpCode: Int?)
}

fun interface WireSocketFactory {
  fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket
}

data class HttpRequest(
  val method: String,
  val url: String,
  val headers: List<Pair<String, String>> = emptyList(),
  val body: String? = null,
  val contentType: String? = null,
  /** How long to try each address behind the host's name, or null for as long as the transport usually does. */
  val connectTimeoutMs: Long? = null,
  /** Sent just before a socket to the same host opens, so the transport keeps its connection for that socket. */
  val opensSession: Boolean = false,
  val maxResponseBytes: Long? = null,
  val binaryBody: ByteArray? = null,
) {
  override fun toString() = "HttpRequest($method)"
}

data class HttpResponse(val code: Int, val body: String) {
  override fun toString() = "HttpResponse($code)"
}

fun interface HttpTransport {
  suspend fun execute(request: HttpRequest): HttpResponse

  fun evictIdle() {}
}

class TransportUnreachable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
