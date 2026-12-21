package dev.deepu.fast.app.pair

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrReaderTest {
  private val reader = QrReader()

  @Test
  fun aCodeIsReadDarkOnLightAndLightOnDarkFromAPaddedFrame() {
    assertEquals(LINK, read(dark = 40, light = 210))
    assertEquals(LINK, read(dark = 210, light = 40))
  }

  @Test
  fun aFrameWithoutACodeReadsAsNothing() {
    assertNull(reader.read(ByteBuffer.wrap(ByteArray(STRIDE * HEIGHT) { 120 }), STRIDE, WIDTH, HEIGHT))
  }

  private fun read(dark: Int, light: Int): String? {
    val code = QRCodeWriter().encode(LINK, BarcodeFormat.QR_CODE, 400, 400)
    val frame = ByteArray(STRIDE * (HEIGHT - 1) + WIDTH) { light.toByte() }
    for (y in 0 until code.height) for (x in 0 until code.width) if (code[x, y]) frame[(y + 150) * STRIDE + x + 300] = dark.toByte()
    return reader.read(ByteBuffer.wrap(frame), STRIDE, WIDTH, HEIGHT)
  }

  private companion object {
    const val LINK = "t3code://pair?pairingUrl=http%3A%2F%2F192.168.1.20%3A3773%2Fpair%23token%3Dabcdefgh12345678"
    const val WIDTH = 1280
    const val HEIGHT = 720
    const val STRIDE = 1344
  }
}
