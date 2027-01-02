package dev.deepu.fast.core.net

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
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

/**
 * Requests that open a session and the socket itself go over [opening]: HTTP/1.1, the only protocol a socket can take over a
 * connection from, and a pool that forgets a connection within seconds, so a socket never starts on one that died unnoticed.
 * A host that is asleep swallows the connect, so an address gets only [QUICK_CONNECT_MS] and the next try knocks again. The
 * network may also just be that slow, so the try after a first failure waits longer, and so does one in every [PATIENT_CYCLE_MS].
 */
class OkHttpTransport(
  val client: OkHttpClient = defaultClient().build(),
  private val conserveData: () -> Boolean = { false },
) : HttpTransport, WireSocketFactory {
  private val patientlyOpening =
    client.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).connectionPool(ConnectionPool(8, 30, TimeUnit.SECONDS)).connectTimeout(PATIENT_CONNECT_MS, TimeUnit.MILLISECONDS).build()
  private val opening = patientlyOpening.newBuilder().connectTimeout(QUICK_CONNECT_MS, TimeUnit.MILLISECONDS).build()
  private val slowOpening = patientlyOpening.newBuilder().connectTimeout(SLOW_QUICK_CONNECT_MS, TimeUnit.MILLISECONDS).build()
  private val unreachedSinceNs = ConcurrentHashMap<String, Long>()

  companion object {
    /** The transport of the sync engine: the default client with [NoDelaySocketFactory], so its socket and its fills share one pool. */
    fun noDelay(conserveData: () -> Boolean = { false }): OkHttpTransport =
      OkHttpTransport(defaultClient().socketFactory(NoDelaySocketFactory()).build(), conserveData)

    const val QUICK_CONNECT_MS = 2_000L
    const val SLOW_QUICK_CONNECT_MS = 4_000L
    const val PATIENT_CONNECT_MS = 10_000L
    const val PATIENT_CYCLE_MS = 16_000L
  }

  private fun openingTo(address: HttpUrl): OkHttpClient {
    val fast = if (conserveData()) slowOpening else opening
    val since = unreachedSinceNs[address.hostAndPort] ?: return fast
    val inCycleMs = (System.nanoTime() - since) / 1_000_000 % PATIENT_CYCLE_MS
    return if (inCycleMs < PATIENT_CYCLE_MS - PATIENT_CONNECT_MS) patientlyOpening else fast
  }

  private fun reached(address: HttpUrl) {
    unreachedSinceNs.remove(address.hostAndPort)
  }

  private fun unreached(address: HttpUrl) {
    unreachedSinceNs.putIfAbsent(address.hostAndPort, System.nanoTime())
  }

  private val HttpUrl.hostAndPort: String
    get() = "$host:$port"

  override fun evictIdle() = evictIdleConnections()

  fun evictIdleConnections() {
    unreachedSinceNs.clear()
    client.connectionPool.evictAll()
    opening.connectionPool.evictAll()
    slowOpening.connectionPool.evictAll()
  }

  override suspend fun execute(request: HttpRequest): HttpResponse {
    val builder = Request.Builder().url(request.url)
    for ((name, value) in request.headers) builder.addHeader(name, value)
    val body =
      request.binaryBody?.toRequestBody(requireNotNull(request.contentType).toMediaType())
        ?: request.body?.toRequestBody((request.contentType ?: "application/json").toMediaType())
        ?: if (request.method == "POST") ByteArray(0).toRequestBody(null) else null
    builder.method(request.method, body)
    val sent = builder.build()
    val usual = if (request.opensSession) openingTo(sent.url) else client
    val caller = request.connectTimeoutMs?.let { usual.newBuilder().connectTimeout(it, TimeUnit.MILLISECONDS).build() } ?: usual
    val call = caller.newCall(sent)
    return suspendCancellableCoroutine { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            if (request.opensSession && !call.isCanceled()) unreached(sent.url)
            continuation.resumeWithException(TransportUnreachable(e.message ?: "request failed", e))
          }

          override fun onResponse(call: Call, response: Response) {
            if (request.opensSession) reached(sent.url)
            val result =
              try {
                response.use {
                  val limit = request.maxResponseBytes
                  val source = it.body?.source()
                  if (limit != null && source != null && source.request(limit + 1)) throw IOException("response too large")
                  HttpResponse(it.code, it.body?.string().orEmpty())
                }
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
    val sent = builder.build()
    val socket =
      openingTo(sent.url).newWebSocket(
        sent,
        object : WebSocketListener() {
          private var opened = false

          override fun onOpen(webSocket: WebSocket, response: Response) {
            opened = true
            reached(sent.url)
            listener.onOpen()
          }

          override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)

          override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = listener.onMessage(bytes.utf8())

          override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
          }

          override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(null, null)

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null) reached(sent.url) else if (!opened) unreached(sent.url)
            listener.onClosed(t, response?.code)
          }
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
