package dev.deepu.fast.app.images

import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decoded images for the screen. Thumbnails stay in memory up to [memoryBytes], so scrolling back over a message shows its
 * images on the first frame. Full-size images are decoded only for the viewer and never kept.
 */
class Pictures(private val core: T3Core, private val prep: ImagePrep?, memoryBytes: Int, private val decoding: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(2)) {
  private val memory =
    object : LruCache<String, ImageBitmap>(memoryBytes) {
      override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().allocationByteCount
    }

  fun cached(key: String): ImageBitmap? = memory.get(key)

  /** [path] decoded to at most [edge] pixels on its long side and kept as [key]. Null when it cannot be read. */
  suspend fun thumb(key: String, path: String, edge: Int): ImageBitmap? {
    memory.get(key)?.let { return it }
    val decoded = decode(path, edge) ?: return null
    memory.put(key, decoded)
    return decoded
  }

  /** [path] decoded for a full screen, not kept. */
  suspend fun full(path: String, edge: Int): ImageBitmap? = decode(path, edge)

  suspend fun file(environment: EnvironmentId, ref: ImageRef): ImageFile? = core.imageFile(environment, ref)

  suspend fun prepare(uri: Uri): PreparedImage? = (prep?.prepare(uri) as? ImagePrep.Result.Ready)?.image

  fun trim() = memory.evictAll()

  private suspend fun decode(path: String, edge: Int): ImageBitmap? =
    withContext(decoding) {
      try {
        ImagePrep.decode(ImageDecoder.createSource(File(path)), edge, ImageDecoder.ALLOCATOR_DEFAULT).asImageBitmap()
      } catch (failure: IOException) {
        null
      } catch (failure: RuntimeException) {
        null
      }
    }
}
