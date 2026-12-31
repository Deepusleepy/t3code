package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.persist.BlobFormatException
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val HEADER_BYTES = 6
private const val SCRATCH_MAX = 262_144
private const val MIN_INFLATE_CAP = 4_096
private val deflateScratch = AtomicReference<ByteArray?>(null)

internal actual fun deflateBlobWithHeader(input: ByteArray, magic: Int, format: Int): ByteArray? {
  val rawSize = input.size
  if (rawSize <= HEADER_BYTES) return null
  val deflater = Deflater(Deflater.BEST_SPEED, true)
  val out = deflateScratch.getAndSet(null)?.takeIf { it.size >= rawSize } ?: ByteArray(rawSize)
  try {
    out[0] = magic.toByte()
    out[1] = format.toByte()
    out[2] = (rawSize ushr 24).toByte()
    out[3] = (rawSize ushr 16).toByte()
    out[4] = (rawSize ushr 8).toByte()
    out[5] = rawSize.toByte()
    deflater.setInput(input)
    deflater.finish()
    var total = HEADER_BYTES
    while (!deflater.finished()) {
      val remaining = rawSize - total
      if (remaining <= 0) return null
      val written = deflater.deflate(out, total, remaining)
      if (written == 0 && !deflater.finished()) return null
      total += written
    }
    return if (total < rawSize) out.copyOf(total) else null
  } finally {
    deflater.end()
    if (out.size <= SCRATCH_MAX) deflateScratch.set(out)
  }
}

internal actual fun inflateBlob(input: ByteArray, offset: Int, length: Int, expectedSize: Int): ByteArray {
  val inflater = Inflater(true)
  try {
    inflater.setInput(input, offset, length)
    val initialCap = minOf(expectedSize.toLong(), maxOf(length.toLong() * 32L, MIN_INFLATE_CAP.toLong())).toInt()
    var out = ByteArray(initialCap)
    var total = 0
    while (!inflater.finished()) {
      if (total == out.size) {
        if (total >= expectedSize) {
          val probe = ByteArray(1)
          val extra = inflater.inflate(probe, 0, 1)
          if (extra > 0) throw BlobFormatException("compressed blob exceeded expected size")
          if (inflater.finished()) break
          if (inflater.needsInput() || inflater.needsDictionary()) throw BlobFormatException("truncated compressed blob")
          continue
        }
        val nextSize = minOf(expectedSize.toLong(), maxOf(out.size.toLong() * 2L, total.toLong() + MIN_INFLATE_CAP)).toInt()
        out = out.copyOf(nextSize)
      }
      val read = inflater.inflate(out, total, out.size - total)
      if (read == 0) {
        if (inflater.finished()) break
        if (inflater.needsInput() || inflater.needsDictionary()) throw BlobFormatException("truncated compressed blob")
      }
      total += read
    }
    if (total != expectedSize || inflater.remaining != 0) throw BlobFormatException("corrupt compressed blob size")
    return if (out.size == total) out else out.copyOf(total)
  } catch (failure: DataFormatException) {
    throw BlobFormatException(failure.message ?: "corrupt compressed blob")
  } finally {
    inflater.end()
  }
}
