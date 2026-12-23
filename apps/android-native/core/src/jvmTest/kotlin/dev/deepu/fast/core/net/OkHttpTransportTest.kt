package dev.deepu.fast.core.net

import com.sun.net.httpserver.HttpServer
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.EnvironmentHttp
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingTransport
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Dns

class OkHttpTransportTest {
  private val dead = InetAddress.getByAddress(byteArrayOf(10, 9, 9, 9))

  /** Sockets that give up on [dead] at once and add up how long they would have waited. */
  private inner class Sockets : SocketFactory() {
    var waitedMs = 0L

    override fun createSocket(): Socket =
      object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
          if ((endpoint as InetSocketAddress).address != dead) return super.connect(endpoint, timeout)
          waitedMs += timeout
          throw SocketTimeoutException("dead address")
        }
      }

    override fun createSocket(host: String, port: Int) = error("unused")

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) = error("unused")

    override fun createSocket(host: InetAddress, port: Int) = error("unused")

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) = error("unused")
  }

  @Test
  fun aDeadAddressBehindAHostNameLeavesAPairingTimeForTheNextOne() {
    val descriptor = EnvironmentDescriptor("env", "Desk", orchestrationProtocolVersion = ORCHESTRATION_PROTOCOL)
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/") { exchange ->
      val body = EnvironmentDescriptor.encodeJson(descriptor).encodeToByteArray()
      exchange.sendResponseHeaders(200, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
      val sockets = Sockets()
      val names = object : Dns {
        override fun lookup(hostname: String) = listOf(dead, InetAddress.getLoopbackAddress())
      }
      val transport = OkHttpTransport(OkHttpTransport().client.newBuilder().dns(names).socketFactory(sockets).build())
      val origin = checkNotNull(Origin.parse("http://desk.local:${server.address.port}"))
      assertEquals(descriptor, runBlocking { EnvironmentHttp(PairingTransport(transport)).discover(origin) })
      assertTrue(sockets.waitedMs in 1..5_000, "waited ${sockets.waitedMs} ms of 10000 on the dead address")
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun aSocketTakesOverTheConnectionOfTheRequestThatOpenedTheWay() {
    val accepted = AtomicInteger()
    ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
      thread(isDaemon = true) {
        while (true) {
          val socket = runCatching { server.accept() }.getOrNull() ?: break
          accepted.incrementAndGet()
          thread(isDaemon = true) { runCatching { answer(socket) } }
        }
      }
      val transport = OkHttpTransport.noDelay()
      val base = "127.0.0.1:${server.localPort}"
      assertEquals("ok", runBlocking { transport.execute(HttpRequest("GET", "http://$base/token", opensSession = true)) }.body)
      val opened = CountDownLatch(1)
      val socket = transport.open("ws://$base/ws", emptyList(), listener(onOpen = opened::countDown))
      assertTrue(opened.await(10, TimeUnit.SECONDS))
      assertEquals(1, accepted.get())
      socket.cancel()
    }
  }

  @Test
  fun aHostThatSwallowsConnectsIsKnockedOnAgainSoonAndThenWaitedForPatiently() {
    val timeouts = LinkedBlockingQueue<Int>()
    val swallowing =
      object : SocketFactory() {
        override fun createSocket(): Socket =
          object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
              timeouts += timeout
              throw SocketTimeoutException("no answer")
            }
          }

        override fun createSocket(host: String, port: Int) = error("unused")

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) = error("unused")

        override fun createSocket(host: InetAddress, port: Int) = error("unused")

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) = error("unused")
      }
    val transport = OkHttpTransport(OkHttpTransport().client.newBuilder().socketFactory(swallowing).build())
    fun waitsMs(): Int? {
      val failed = CountDownLatch(1)
      transport.open("ws://127.0.0.1:1/ws", emptyList(), listener(onClosed = failed::countDown))
      return timeouts.poll(10, TimeUnit.SECONDS).also { assertTrue(failed.await(10, TimeUnit.SECONDS)) }
    }
    assertEquals(listOf<Int?>(2_000, 10_000), List(2) { waitsMs() })
  }

  private fun listener(onOpen: () -> Unit = {}, onClosed: () -> Unit = {}) =
    object : WireListener {
      override fun onOpen() = onOpen()

      override fun onMessage(text: String) = Unit

      override fun onClosed(failure: Throwable?, httpCode: Int?) = onClosed()
    }

  private fun answer(socket: Socket) {
    val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
    while (true) {
      val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
      if (head.isEmpty()) return
      val key = head.firstOrNull { it.startsWith("Sec-WebSocket-Key:") }?.substringAfter(": ")
      val reply =
        if (key == null) "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
        else {
          val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()))
          "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
        }
      socket.getOutputStream().write(reply.encodeToByteArray())
    }
  }
}
