package dev.deepu.fast.core.bench

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

data class NetworkProfile(
  val name: String,
  val oneWayDelayMs: Long,
  val downMbps: Double,
  val upMbps: Double,
  /** Round trips a new connection spends before the client's first byte may leave: 1 for TCP, 2 with TLS 1.3. */
  val handshakeRoundTrips: Int = 1,
) {
  val roundTripNs: Long
    get() = 2 * oneWayDelayMs * 1_000_000L

  val handshakeNs: Long
    get() = handshakeRoundTrips * roundTripNs

  companion object {
    /** Names what a connect costs, so results from two different models are never compared. */
    const val MODEL = "handshake-v2"
    val Loopback = NetworkProfile("loopback", oneWayDelayMs = 0, downMbps = 0.0, upMbps = 0.0)
    val WifiLan = NetworkProfile("wifi-lan", oneWayDelayMs = 6, downMbps = 80.0, upMbps = 40.0)
    val WanRelay = NetworkProfile("wan-relay", oneWayDelayMs = 35, downMbps = 20.0, upMbps = 8.0, handshakeRoundTrips = 2)
  }
}

data class WireStats(
  val tcpConnections: Long,
  val txWireBytes: Long,
  val rxWireBytes: Long,
  val txChunks: Long,
  val rxChunks: Long,
)

/**
 * Relays TCP with the delay and bandwidth of [profile]. The kernel completes the client's connect at
 * once, so a new connection's handshake is charged to everything the client sends before the first
 * answer reaches it: up to then the client runs exactly one handshake ahead of a real network.
 */
class TcpShapingProxy(
  private val upstreamPort: Int,
  @Volatile var profile: NetworkProfile = NetworkProfile.WifiLan,
) : AutoCloseable {
  private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  val port: Int = serverSocket.localPort

  private val running = AtomicBoolean(true)
  private val sockets = CopyOnWriteArrayList<Socket>()
  private val connections = CopyOnWriteArrayList<Connection>()

  private class Connection {
    @Volatile var answered = false
    @Volatile var silent = false
  }

  /** The host is down: a connect is refused one round trip after it was tried. */
  @Volatile var refusing = false

  private val tcpConnections = AtomicLong(0)
  private val txWireBytes = AtomicLong(0)
  private val rxWireBytes = AtomicLong(0)
  private val txChunks = AtomicLong(0)
  private val rxChunks = AtomicLong(0)

  private val acceptThread =
    thread(isDaemon = true, name = "shaping-proxy-accept-$port") {
      while (running.get()) {
        val client =
          try {
            serverSocket.accept()
          } catch (_: Exception) {
            break
          }
        tcpConnections.incrementAndGet()
        client.tcpNoDelay = true
        val upstream = if (refusing) null else runCatching { Socket("127.0.0.1", upstreamPort).apply { tcpNoDelay = true } }.getOrNull()
        if (upstream == null) {
          refuse(client)
          continue
        }
        sockets.add(client)
        sockets.add(upstream)
        val connection = Connection()
        connections.add(connection)
        bridge(client, upstream, connection, clientToServer = true)
        bridge(upstream, client, connection, clientToServer = false)
      }
    }

  private class TimedChunk(val deliverAtNs: Long, val data: ByteArray)

  private fun refuse(client: Socket) {
    val at = System.nanoTime() + profile.roundTripNs
    thread(isDaemon = true, name = "proxy-refuse") {
      preciseWaitNs(at)
      runCatching { client.close() }
    }
  }

  private fun bridge(src: Socket, dst: Socket, connection: Connection, clientToServer: Boolean) {
    val queue = LinkedBlockingQueue<TimedChunk>()
    val eof = ByteArray(0)
    thread(isDaemon = true, name = "proxy-read-${if (clientToServer) "up" else "down"}") {
      val buf = ByteArray(16_384)
      var nextAvailableNs = System.nanoTime()
      try {
        val input: InputStream = src.getInputStream()
        while (running.get()) {
          val n = input.read(buf)
          if (n <= 0) break
          val copy = buf.copyOf(n)
          if (clientToServer) {
            txWireBytes.addAndGet(n.toLong())
            txChunks.incrementAndGet()
          } else {
            rxWireBytes.addAndGet(n.toLong())
            rxChunks.incrementAndGet()
          }
          val p = profile
          val now = System.nanoTime()
          val mbps = if (clientToServer) p.upMbps else p.downMbps
          val txTimeNs = if (mbps > 0.0) ((n * 8.0) / (mbps * 1_000_000.0) * 1_000_000_000.0).toLong() else 0L
          val handshakeNs = if (clientToServer && !connection.answered) p.handshakeNs else 0L
          val wireStart = maxOf(now + handshakeNs, nextAvailableNs)
          val wireEnd = wireStart + txTimeNs
          nextAvailableNs = wireEnd
          val deliverAt = wireEnd + p.oneWayDelayMs * 1_000_000L
          queue.put(TimedChunk(deliverAt, copy))
        }
      } catch (_: Exception) {
      } finally {
        queue.put(TimedChunk(maxOf(System.nanoTime(), nextAvailableNs), eof))
      }
    }
    thread(isDaemon = true, name = "proxy-write-${if (clientToServer) "up" else "down"}") {
      try {
        val output: OutputStream = dst.getOutputStream()
        while (true) {
          val chunk = queue.take()
          val waitNs = chunk.deliverAtNs - System.nanoTime()
          if (waitNs > 0) preciseWaitNs(chunk.deliverAtNs)
          if (chunk.data.isEmpty()) break
          if (connection.silent) continue
          if (!clientToServer) connection.answered = true
          output.write(chunk.data)
          output.flush()
        }
      } catch (_: Exception) {
      } finally {
        runCatching { dst.shutdownOutput() }
        runCatching { src.close() }
        runCatching { dst.close() }
        sockets.remove(src)
        sockets.remove(dst)
        connections.remove(connection)
      }
    }
  }

  /** Every connection open now stays open and carries nothing more, as after a lost Wi-Fi. New ones work. */
  fun silenceOpenConnections() {
    for (connection in connections) connection.silent = true
  }

  fun dropAll() {
    for (s in sockets) runCatching { s.close() }
    sockets.clear()
  }

  fun awaitNoSockets() {
    val deadline = System.nanoTime() + 15_000_000_000L
    while (sockets.isNotEmpty()) {
      check(System.nanoTime() < deadline) { "${sockets.size} proxied sockets are still open" }
      Thread.sleep(5)
    }
  }

  fun resetStats() {
    tcpConnections.set(0)
    txWireBytes.set(0)
    rxWireBytes.set(0)
    txChunks.set(0)
    rxChunks.set(0)
  }

  fun stats(): WireStats =
    WireStats(
      tcpConnections = tcpConnections.get(),
      txWireBytes = txWireBytes.get(),
      rxWireBytes = rxWireBytes.get(),
      txChunks = txChunks.get(),
      rxChunks = rxChunks.get(),
    )

  override fun close() {
    running.set(false)
    runCatching { serverSocket.close() }
    dropAll()
    runCatching { acceptThread.join(1_000) }
  }

  private companion object {
    const val SPIN_TAIL_NS = 1_500_000L

    fun preciseWaitNs(deadlineNs: Long) {
      while (true) {
        val rem = deadlineNs - System.nanoTime()
        if (rem <= 0L) return
        if (rem > SPIN_TAIL_NS) LockSupport.parkNanos(rem - SPIN_TAIL_NS)
        else Thread.onSpinWait()
      }
    }
  }
}
