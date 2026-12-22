package dev.deepu.fast.core.net

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Sockets that send every write at once. An acknowledgement, a ping or a subscribe is a few dozen
 * bytes, and with Nagle's algorithm on it waits for the previous packet to be acknowledged.
 */
class NoDelaySocketFactory(private val delegate: SocketFactory = SocketFactory.getDefault()) : SocketFactory() {
  private fun Socket.noDelay(): Socket = apply { tcpNoDelay = true }

  override fun createSocket(): Socket = delegate.createSocket().noDelay()

  override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port).noDelay()

  override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = delegate.createSocket(host, port, localHost, localPort).noDelay()

  override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port).noDelay()

  override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = delegate.createSocket(address, port, localAddress, localPort).noDelay()
}

private fun defaultClient(): OkHttpClient.Builder =
  OkHttpClient.Builder()
    .followRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .pingInterval(0, TimeUnit.SECONDS)

class OkHttpTransport(val client: OkHttpClient = defaultClient().build()) : HttpTransport, WireSocketFactory {
  companion object {
    /** The transport of the sync engine: the default client with [NoDelaySocketFactory], so its socket and its fills share one pool. */
    fun noDelay(): OkHttpTransport = OkHttpTransport(defaultClient().socketFactory(NoDelaySocketFactory()).build())
  }

  fun evictIdleConnections() {
    client.connectionPool.evictAll()
  }

  override suspend fun execute(request: HttpRequest): HttpResponse {
    val builder = Request.Builder().url(request.url)
    for ((name, value) in request.headers) builder.addHeader(name, value)
    val body =
      request.body?.toRequestBody((request.contentType ?: "application/json").toMediaType())
        ?: if (request.method == "POST") ByteArray(0).toRequestBody(null) else null
    builder.method(request.method, body)
    val caller = request.connectTimeoutMs?.let { client.newBuilder().connectTimeout(it, TimeUnit.MILLISECONDS).build() } ?: client
    val call = caller.newCall(builder.build())
    return suspendCancellableCoroutine { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(TransportUnreachable(e.message ?: "request failed", e))
          }

          override fun onResponse(call: Call, response: Response) {
            val result =
              try {
                response.use { HttpResponse(it.code, it.body?.string().orEmpty()) }
              } catch (e: IOException) {
                continuation.resumeWithException(TransportUnreachable(e.message ?: "response body failed", e))
                return
              }
            continuation.resume(result)
          }
        }
      )
    }
  }

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
    val builder = Request.Builder().url(url)
    for ((name, value) in headers) builder.addHeader(name, value)
    val socket =
      client.newWebSocket(
        builder.build(),
        object : WebSocketListener() {
          override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()

          override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)

          override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = listener.onMessage(bytes.utf8())

          override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
          }

          override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(null, null)

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            listener.onClosed(t, response?.code)
        },
      )
    return object : WireSocket {
      override fun send(text: String): Boolean = socket.send(text)

      override fun close() {
        socket.close(1000, null)
      }

      override fun cancel() {
        socket.cancel()
      }
    }
  }
}
