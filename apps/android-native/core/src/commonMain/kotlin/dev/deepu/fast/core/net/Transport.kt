package dev.deepu.fast.core.net

interface WireSocket {
  fun send(text: String): Boolean

  /** A deliberate client close with the close handshake. */
  fun close()

  /** Tears the connection down at once, for a socket that may be half-open. */
  fun cancel()
}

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
)

data class HttpResponse(val code: Int, val body: String)

fun interface HttpTransport {
  suspend fun execute(request: HttpRequest): HttpResponse
}

class TransportUnreachable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
