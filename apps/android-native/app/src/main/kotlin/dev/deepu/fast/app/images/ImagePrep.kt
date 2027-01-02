package dev.deepu.fast.app.images

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Size
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.PreparedImage
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns a picked or shared image into one a host takes: decoded straight to at most [longEdge] pixels on the long side, turned
 * upright, and written again so no location or camera metadata leaves the device. A file that really is a GIF goes as it is so it
 * keeps moving; anything else is written again whatever type its sender claims. Every image goes as "image" with its type's
 * extension, so no capture time or file name leaves either.
 * One image at a time, off the main thread, so a burst of large photos never holds more than one decoded bitmap.
 */
class ImagePrep(
  private val resolver: ContentResolver,
  private val dir: File,
  private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
  private val longEdge: Int = LONG_EDGE,
  private val resize: () -> Boolean = { true },
  private val conserveData: () -> Boolean = { false },
) {
  sealed interface Result {
    class Ready(val image: PreparedImage) : Result

    /** The image could not be read or is past what a host takes. */
    data object Unusable : Result

    /** This phone has no space left to write it. */
    data object NoSpace : Result
  }

  suspend fun prepare(uri: Uri): Result =
    withContext(io) {
      dir.mkdirs()
      val id = UUID.randomUUID().toString()
      val out = File(dir, id)
      val thumb = File(dir, "$id.thumb")
      try {
        val ready = if (resolver.getType(uri) == GIF) gif(uri, out, thumb) else still(uri, out, thumb)
        if (ready == null) {
          out.delete()
          thumb.delete()
          Result.Unusable
        } else {
          Result.Ready(ready.copy(name = NAME + extensionOf(ready.mimeType)))
        }
      } catch (cancelled: CancellationException) {
        out.delete()
        thumb.delete()
        throw cancelled
      } catch (failure: IOException) {
        out.delete()
        thumb.delete()
        if (generateSequence<Throwable>(failure) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }) Result.NoSpace else Result.Unusable
      } catch (failure: RuntimeException) {
        out.delete()
        thumb.delete()
        Result.Unusable
      }
    }

  private fun still(uri: Uri, out: File, thumb: File): PreparedImage? {
    val lowData = conserveData()
    val shouldResize = resize()
    val edge = if (lowData) minOf(longEdge, LOW_DATA_LONG_EDGE) else if (shouldResize) longEdge else Int.MAX_VALUE
    val quality = if (lowData) LOW_DATA_QUALITY else QUALITY
    val bitmap = decode(ImageDecoder.createSource(resolver, uri), edge) { size ->
      if (edge == Int.MAX_VALUE && size.width.toLong() * size.height > Runtime.getRuntime().maxMemory() / 8) {
        throw IOException("Image exceeds available memory")
      }
    }
    try {
      val alpha = hasVisibleAlpha(bitmap)
      var format =
        when {
          lowData -> Bitmap.CompressFormat.WEBP_LOSSY
          alpha -> Bitmap.CompressFormat.PNG
          shouldResize -> Bitmap.CompressFormat.WEBP_LOSSY
          else -> Bitmap.CompressFormat.JPEG
        }
      write(bitmap, format, out, quality)
      if (out.length() > ImageRules.MAX_BYTES && format != Bitmap.CompressFormat.WEBP_LOSSY) {
        format = Bitmap.CompressFormat.WEBP_LOSSY
        write(bitmap, format, out, quality)
      }
      if (out.length() !in 1..ImageRules.MAX_BYTES) return null
      writeThumb(bitmap, thumb)
      return PreparedImage(out.path, thumb.path, "", mimeOf(format), out.length(), bitmap.width, bitmap.height)
    } finally {
      bitmap.recycle()
    }
  }

  private fun gif(uri: Uri, out: File, thumb: File): PreparedImage? {
    val copied =
      resolver.openInputStream(uri)?.use { input ->
        out.outputStream().use { output ->
          val buffer = ByteArray(BUFFER)
          var total = 0L
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > ImageRules.MAX_BYTES) return null
            output.write(buffer, 0, read)
          }
          total
        }
      } ?: return null
    if (copied <= 0) return null
    if (!isGif(out)) return still(uri, out, thumb)
    var size = Size(0, 0)
    val first = decode(ImageDecoder.createSource(out), THUMB_EDGE) { size = it }
    try {
      writeThumb(first, thumb)
    } finally {
      first.recycle()
    }
    return PreparedImage(out.path, thumb.path, "", GIF, copied, size.width, size.height)
  }

  private fun writeThumb(bitmap: Bitmap, thumb: File) {
    val scale = THUMB_EDGE.toFloat() / max(bitmap.width, bitmap.height)
    val small = if (scale >= 1f) bitmap else Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
    try {
      write(small, if (hasVisibleAlpha(small)) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.JPEG, thumb, THUMB_QUALITY)
    } finally {
      if (small !== bitmap) small.recycle()
    }
  }

  private fun hasVisibleAlpha(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha()) return false
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return false
    val stepX = (width / ALPHA_SAMPLE_GRID).coerceAtLeast(1)
    val stepY = (height / ALPHA_SAMPLE_GRID).coerceAtLeast(1)
    val row = IntArray(width)
    fun rowHasAlpha(y: Int): Boolean {
      bitmap.getPixels(row, 0, width, 0, y, width, 1)
      var x = 0
      while (x < width) {
        if ((row[x] ushr 24) < 0xFF) return true
        x += stepX
      }
      return (row[width - 1] ushr 24) < 0xFF
    }
    var y = 0
    while (y < height) {
      if (rowHasAlpha(y)) return true
      y += stepY
    }
    return y - stepY != height - 1 && rowHasAlpha(height - 1)
  }

  private fun write(bitmap: Bitmap, format: Bitmap.CompressFormat, file: File, quality: Int = QUALITY) {
    val partial = File(file.path + ".part")
    var moved = false
    try {
      partial.outputStream().use { if (!bitmap.compress(format, quality, it)) throw IOException("could not encode") }
      if (!partial.renameTo(file)) throw IOException("could not keep the image")
      moved = true
    } finally {
      if (!moved) partial.delete()
    }
  }

  private fun isGif(file: File): Boolean {
    val head = ByteArray(GIF_MAGIC_LENGTH)
    val read = file.inputStream().use { it.read(head) }
    return read == GIF_MAGIC_LENGTH && (head.contentEquals(GIF87A) || head.contentEquals(GIF89A))
  }

  companion object {
    const val LONG_EDGE = 2000
    const val LOW_DATA_LONG_EDGE = 1280
    const val THUMB_EDGE = 320
    private const val QUALITY = 88
    private const val LOW_DATA_QUALITY = 78
    private const val THUMB_QUALITY = 80
    private const val BUFFER = 64 * 1024
    private const val NAME = "image"
    private const val GIF = "image/gif"
    private const val GIF_MAGIC_LENGTH = 6
    private const val ALPHA_SAMPLE_GRID = 32
    private val GIF87A = "GIF87a".encodeToByteArray()
    private val GIF89A = "GIF89a".encodeToByteArray()

    /** Decodes [source] to at most [edge] pixels on its long side. Only a software bitmap can be encoded again. */
    fun decode(source: ImageDecoder.Source, edge: Int, allocator: Int = ImageDecoder.ALLOCATOR_SOFTWARE, header: (Size) -> Unit = {}): Bitmap =
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        header(info.size)
        decoder.allocator = allocator
        val long = max(info.size.width, info.size.height)
        if (long > edge) {
          val scale = edge.toFloat() / long
          decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1), (info.size.height * scale).roundToInt().coerceAtLeast(1))
        }
      }

    fun mimeOf(format: Bitmap.CompressFormat): String =
      when (format) {
        Bitmap.CompressFormat.PNG -> "image/png"
        Bitmap.CompressFormat.JPEG -> "image/jpeg"
        else -> "image/webp"
      }

    fun extensionOf(mime: String): String =
      when (mime) {
        "image/png" -> ".png"
        "image/gif" -> ".gif"
        "image/webp" -> ".webp"
        else -> ".jpg"
      }
  }
}
