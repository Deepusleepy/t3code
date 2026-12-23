package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.WrongHost
import dev.deepu.fast.core.auth.webSocketUrl
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.wire.WireFault
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope

internal class WireConnector(
  private val factory: WireSocketFactory,
  private val origin: Origin,
  private val authority: SessionAuthority.Verified?,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val liveness: Liveness = Liveness(),
  private val configMemory: ConfigMemory? = null,
) : SessionConnector {
  override val unauthorized get() = authority?.unauthorized

  override suspend fun connect(ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit, claim: () -> Boolean): SessionPort {
    val window = ackWindow.coerceIn(1, WireSession.MAX_ACK_WINDOW)
    val address = webSocketUrl(origin) + WireSession.FRAME_PARTS
    val url = if (window > 1) "$address&ackWindow=$window" else address
    var unproven: SessionPort? = null
    try {
      suspend fun open(target: String, headers: List<Pair<String, String>>) = WireSession.open(factory, target, headers, scope, nowMs, liveness, window, configMemory)
      val session = authority?.upgrade(url, ::open) ?: open(url, emptyList())
      unproven = session
      opened(session::askAhead)
      session.info.await()
      if (!claim()) throw ConnectFailure(ConnectFailureKind.Unreachable)
      unproven = null
      return session
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (wrong: WrongHost) {
      throw wrong
    } catch (unreadable: WireFault) {
      throw unreadable
    } catch (failure: ConnectFailure) {
      throw failure
    } catch (failure: Exception) {
      throw ConnectFailure(ConnectFailureKind.Unreachable, failure)
    } finally {
      unproven?.close()
    }
  }
}

/** History pages over the client's pooled connections, asked for in the same lossless forms as the stream. */
class HttpFillPort(
  private val http: HttpTransport,
  private val origin: Origin,
) : FillPort {
  override suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String {
    val url = origin.value + SubscribeWire.historyPath(thread, cursor, optIns)
    val response =
      try {
        http.execute(HttpRequest("GET", url, listOf(SubscribeWire.PROTOCOL_HEADER to ORCHESTRATION_PROTOCOL.toString())))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        throw FillFailed(failure.message ?: "history request failed", failure)
      }
    if (response.code != 200) throw FillFailed("history request answered ${response.code}")
    return response.body
  }
}
