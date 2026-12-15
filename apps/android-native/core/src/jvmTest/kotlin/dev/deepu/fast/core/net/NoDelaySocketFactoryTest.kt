package dev.deepu.fast.core.net

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoDelaySocketFactoryTest {
  @Test
  fun everySocketItMakesSendsAtOnceConnectedOrNot() {
    val factory = NoDelaySocketFactory()
    factory.createSocket().use { assertTrue(it.tcpNoDelay) }
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      factory.createSocket(server.inetAddress, server.localPort).use { assertTrue(it.tcpNoDelay) }
      factory.createSocket(server.inetAddress.hostAddress, server.localPort).use { assertTrue(it.tcpNoDelay) }
    }
  }

  @Test
  fun theEngineTransportUsesItAndTheDefaultTransportIsUnchanged() {
    assertTrue(OkHttpTransport.noDelay().client.socketFactory is NoDelaySocketFactory)
    val default = OkHttpTransport().client
    assertFalse(default.socketFactory is NoDelaySocketFactory)
    assertEquals(default.connectTimeoutMillis to default.readTimeoutMillis, OkHttpTransport.noDelay().client.let { it.connectTimeoutMillis to it.readTimeoutMillis })
  }
}
