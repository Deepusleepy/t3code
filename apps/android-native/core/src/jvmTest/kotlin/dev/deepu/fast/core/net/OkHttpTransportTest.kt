package dev.deepu.fast.core.net

import com.sun.net.httpserver.HttpServer
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.EnvironmentHttp
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingTransport
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import javax.net.SocketFactory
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
}
