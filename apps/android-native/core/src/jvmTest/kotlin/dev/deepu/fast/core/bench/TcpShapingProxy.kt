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
) {
  companion object {
    val Loopback = NetworkProfile("loopback", oneWayDelayMs = 0, downMbps = 0.0, upMbps = 0.0)
    val WifiLan = NetworkProfile("wifi-lan", oneWayDelayMs = 6, downMbps = 80.0, upMbps = 40.0)
    val WanRelay = NetworkProfile("wan-relay", oneWayDelayMs = 35, downMbps = 20.0, upMbps = 8.0)
  }
}

data class WireStats(
  val tcpConnections: Long,
  val txWireBytes: Long,
  val rxWireBytes: Long,
  val txChunks: Long,
  val rxChunks: Long,
)

class TcpShapingProxy(
  private val upstreamPort: Int,
  @Volatile var profile: NetworkProfile = NetworkProfile.WifiLan,
) : AutoCloseable {
  private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  val port: Int = serverSocket.localPort

  private val running = AtomicBoolean(true)
  private val sockets = CopyOnWriteArrayList<Socket>()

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
        val upstream =
          try {
            Socket("127.0.0.1", upstreamPort).apply { tcpNoDelay = true }
          } catch (_: Exception) {
            runCatching { client.close() }
            continue
          }
        sockets.add(client)
        sockets.add(upstream)
        bridge(client, upstream, clientToServer = true)
        bridge(upstream, client, clientToServer = false)
      }
    }

  private class TimedChunk(val deliverAtNs: Long, val data: ByteArray)

  private fun bridge(src: Socket, dst: Socket, clientToServer: Boolean) {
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
          val wireStart = maxOf(now, nextAvailableNs)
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
      }
    }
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
