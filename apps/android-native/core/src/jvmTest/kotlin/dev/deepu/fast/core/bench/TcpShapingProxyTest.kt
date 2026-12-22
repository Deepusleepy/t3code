package dev.deepu.fast.core.bench

import kotlin.test.Test
import kotlin.test.assertEquals

class TcpShapingProxyTest {
  private fun ms(value: Long) = value * 1_000_000

  @Test
  fun aNewConnectionPaysItsHandshakeUntilItsFirstAnswerAndNeverAgain() {
    for (handshakes in 1..2) {
      val network = NetworkProfile("test", oneWayDelayMs = 40, downMbps = 0.0, upMbps = 0.0, handshakeRoundTrips = handshakes)
      val up = ShapedDirection(clientToServer = true, openedAtNs = 0)
      val down = ShapedDirection(clientToServer = false, openedAtNs = 0)
      val handshake = 80L * handshakes
      assertEquals(ms(handshake + 40), up.deliverAtNs(network, sentAtNs = 0, bytes = 100, answered = false))
      assertEquals(ms(handshake + 45), up.deliverAtNs(network, sentAtNs = ms(5), bytes = 100, answered = false))
      assertEquals(ms(handshake + 80), down.deliverAtNs(network, sentAtNs = ms(handshake + 40), bytes = 100, answered = false))
      assertEquals(ms(1_040), up.deliverAtNs(network, sentAtNs = ms(1_000), bytes = 100, answered = true))
    }
  }

  @Test
  fun bytesWaitForTheBytesBeforeThem() {
    val network = NetworkProfile("test", oneWayDelayMs = 10, downMbps = 8.0, upMbps = 0.0)
    val down = ShapedDirection(clientToServer = false, openedAtNs = 0)
    assertEquals(ms(11), down.deliverAtNs(network, sentAtNs = 0, bytes = 1_000, answered = true))
    assertEquals(ms(12), down.deliverAtNs(network, sentAtNs = 0, bytes = 1_000, answered = true))
  }
}
