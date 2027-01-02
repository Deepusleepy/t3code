package dev.deepu.fast.core.net

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response

/**
 * Image files on disk. [own] holds the images the app prepared, which core keeps while any image names them. [cache] holds
 * what was fetched from hosts, trimmed oldest-used first past [cacheBytes]. Every file touch runs on [io].
 */
class FileBlobs(
  private val transport: () -> OkHttpTransport,
  private val own: File,
  private val cache: File,
  private val cacheBytes: Long = 96L * 1024 * 1024,
  private val io: CoroutineDispatcher = Dispatchers.IO,
) : Blobs {
  override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int {
    val file = File(path)
    if (withContext(io) { file.length() } != sizeBytes) throw IOException("image changed on disk")
    val request = Request.Builder().url(url).post(file.asRequestBody(contentType.toMediaType())).build()
    return call(request) { it.code }
  }

  override suspend fun download(url: String, maxBytes: Long): String? {
    val partial = withContext(io) { cache.mkdirs(); File.createTempFile("fetch", PART, cache) }
    var whole = false
    try {
      val request = Request.Builder().url(url).get().build()
      whole =
        call(request) { response ->
          if (response.code != 200) return@call false
          val body = response.body ?: return@call false
          if (body.contentLength() > maxBytes) return@call false
          var total = 0L
          body.byteStream().use { input ->
            Files.newOutputStream(partial.toPath(), StandardOpenOption.WRITE).use { output ->
              val buffer = ByteArray(BUFFER)
              while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return@call false
                output.write(buffer, 0, read)
              }
            }
          }
          true
        }
    } finally {
      if (!whole) withContext(NonCancellable + io) { partial.delete() }
    }
    return partial.path.takeIf { whole }
  }

  override suspend fun keep(path: String, name: String): String? =
    withContext(io) {
      val from = File(path)
      val target = File(cache, name)
      if (!from.renameTo(target)) {
        from.delete()
        return@withContext null
      }
      trim()
      target.path
    }

  override suspend fun cached(name: String): String? =
    withContext(io) {
      val file = File(cache, name)
      if (!file.isFile || file.length() == 0L) return@withContext null
      val now = System.currentTimeMillis()
      if (now - file.lastModified() >= TOUCH_INTERVAL_MS) file.setLastModified(now)
      file.path
    }

  override suspend fun exists(path: String): Boolean = withContext(io) { File(path).isFile }

  override suspend fun read(path: String): ByteArray? =
    withContext(io) {
      try {
        File(path).readBytes()
      } catch (gone: IOException) {
        null
      }
    }

  override suspend fun delete(path: String): Boolean = withContext(io) { gone(File(path)) }

  override suspend fun purge(prefix: String): Boolean =
    withContext(io) {
      val files = cache.listFiles() ?: return@withContext !cache.exists()
      files.filter { it.name.startsWith(prefix) }.map(::gone).all { it }
    }

  private fun gone(file: File): Boolean = file.delete() || !file.exists()

  override suspend fun sweep(keep: Set<String>, olderThanMs: Long) {
    withContext(io) {
      val before = System.currentTimeMillis() - olderThanMs
      own.listFiles()?.forEach { file -> if (file.path !in keep && file.lastModified() < before) file.delete() }
      cache.listFiles()?.forEach { file -> if (file.name.endsWith(PART) && file.lastModified() < before) file.delete() }
      trim()
    }
  }

  override suspend fun clear(): Boolean =
    withContext(io) {
      for (dir in listOf(own, cache)) dir.listFiles()?.forEach { it.deleteRecursively() }
      listOf(own, cache).all { dir -> dir.list()?.isEmpty() ?: !dir.exists() }
    }

  private fun trim() {
    val files = cache.listFiles()?.filter { it.isFile && !it.name.endsWith(PART) } ?: return
    var total = files.sumOf { it.length() }
    if (total <= cacheBytes) return
    for (file in files.sortedBy { it.lastModified() }) {
      if (total <= cacheBytes) break
      total -= file.length()
      file.delete()
    }
  }

  private suspend fun <T> call(request: Request, read: (Response) -> T): T {
    val call = transport().client.newCall(request)
    return suspendCancellableCoroutine { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(TransportUnreachable(e.message ?: "request failed", e))
          }

          override fun onResponse(call: Call, response: Response) {
            val result =
              try {
                response.use(read)
              } catch (e: IOException) {
                continuation.resumeWithException(TransportUnreachable(e.message ?: "response body failed", e))
                return
              }
            continuation.resume(result)
          }
        }
      )
    }
  }

  private companion object {
    const val BUFFER = 64 * 1024
    const val PART = ".part"
    const val TOUCH_INTERVAL_MS = 6L * 3_600_000L
  }
}
