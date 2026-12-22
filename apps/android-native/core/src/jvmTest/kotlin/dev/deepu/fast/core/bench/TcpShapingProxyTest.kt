package dev.deepu.fast.core.bench

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

class TcpShapingProxyTest {
  @Test
  fun aNewConnectionPaysItsHandshakeOnceBeforeItsFirstAnswer() {
    val network = NetworkProfile("test", oneWayDelayMs = 40, downMbps = 0.0, upMbps = 0.0)
    ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { host ->
      thread(isDaemon = true) {
        while (true) {
          val socket = runCatching { host.accept() }.getOrNull() ?: break
          thread(isDaemon = true) { runCatching { socket.getInputStream().copyTo(socket.getOutputStream()) } }
        }
      }
      for (handshakes in 1..2) {
        TcpShapingProxy(host.localPort, network.copy(handshakeRoundTrips = handshakes)).use { proxy ->
          val opened = System.nanoTime()
          Socket("127.0.0.1", proxy.port).use { client ->
            val first = echoed(client, opened)
            val later = List(5) { echoed(client, System.nanoTime()) }.min()
            assertTrue(first >= 80 * (handshakes + 1), "a first exchange after $handshakes handshake round trips took $first ms")
            assertTrue(later in 80..<first, "an open connection took $later ms, its first exchange $first ms")
          }
        }
      }
    }
  }

  private fun echoed(client: Socket, sinceNs: Long): Long {
    client.getOutputStream().write(1)
    client.getInputStream().read()
    return (System.nanoTime() - sinceNs) / 1_000_000
  }
}
