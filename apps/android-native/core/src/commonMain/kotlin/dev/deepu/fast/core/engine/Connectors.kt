package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.webSocketUrl
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireSocketFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope

/** Opens the engine's sessions on a real socket. [headers] signs one request for the URL it is given. */
class WireConnector(
  private val factory: WireSocketFactory,
  private val origin: Origin,
  private val headers: suspend (method: String, url: String) -> List<Pair<String, String>>,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val liveness: Liveness = Liveness(),
) : SessionConnector {
  override suspend fun connect(ackWindow: Int): SessionPort {
    val window = ackWindow.coerceIn(1, WireSession.MAX_ACK_WINDOW)
    val url = if (window > 1) webSocketUrl(origin) + "&ackWindow=$window" else webSocketUrl(origin)
    try {
      return WireSession.open(factory, url, headers("GET", url), scope, nowMs, liveness, window)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: ConnectFailure) {
      throw failure
    } catch (failure: Exception) {
      throw ConnectFailure(ConnectFailureKind.Unreachable, failure)
    }
  }
}

/** History pages over the client's pooled connections, asked for in the same lossless forms as the stream. */
class HttpFillPort(
  private val http: HttpTransport,
  private val origin: Origin,
  private val headers: suspend (method: String, url: String) -> List<Pair<String, String>>,
) : FillPort {
  override suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String {
    val url = origin.value + SubscribeWire.historyPath(thread, cursor, optIns)
    val response =
      try {
        http.execute(HttpRequest("GET", url, headers("GET", url) + (SubscribeWire.PROTOCOL_HEADER to ORCHESTRATION_PROTOCOL.toString())))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        throw FillFailed(failure.message ?: "history request failed", failure)
      }
    if (response.code != 200) throw FillFailed("history request answered ${response.code}")
    return response.body
  }
}
