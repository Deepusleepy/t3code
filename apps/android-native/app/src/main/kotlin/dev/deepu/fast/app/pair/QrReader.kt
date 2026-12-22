package dev.deepu.fast.app.pair

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

/** Reads the QR code in a camera frame's brightness plane, dark on light or, as a terminal in a dark theme prints it, light on dark. */
internal class QrReader {
  private val reader = QRCodeReader()
  private var bytes = ByteArray(0)

  fun read(brightness: ByteBuffer, rowStride: Int, width: Int, height: Int): String? {
    val size = brightness.remaining()
    if (bytes.size < size) bytes = ByteArray(size)
    brightness.get(bytes, 0, size)
    val frame = PlanarYUVLuminanceSource(bytes, rowStride, height, 0, 0, width, height, false)
    return decode(frame) ?: decode(frame.invert())
  }

  private fun decode(frame: LuminanceSource): String? =
    try {
      reader.decode(BinaryBitmap(HybridBinarizer(frame)), HINTS).text
    } catch (_: ReaderException) {
      null
    }

  private companion object {
    val HINTS = mapOf(DecodeHintType.TRY_HARDER to true)
  }
}
