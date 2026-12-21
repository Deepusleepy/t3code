package dev.deepu.fast.core.net

import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response

/**
 * Image files on disk. [own] holds the images the app prepared, which core keeps while any image names them. [cache] holds
 * what was fetched from hosts, trimmed oldest-used first past [cacheBytes].
 */
class FileBlobs(private val transport: () -> OkHttpTransport, private val own: File, private val cache: File, private val cacheBytes: Long = 96L * 1024 * 1024) : Blobs {
  override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int {
    val file = File(path)
    if (file.length() != sizeBytes) throw IOException("image changed on disk")
    val request = Request.Builder().url(url).post(file.asRequestBody(contentType.toMediaType())).build()
    return call(request) { it.code }
  }

  override suspend fun download(url: String, name: String, maxBytes: Long): String? {
    cache.mkdirs()
    val target = File(cache, name)
    val request = Request.Builder().url(url).get().build()
    val saved =
      call(request) { response ->
        if (response.code != 200) return@call false
        val body = response.body ?: return@call false
        if (body.contentLength() > maxBytes) return@call false
        val partial = File(cache, "$name.part")
        var total = 0L
        body.byteStream().use { input ->
          partial.outputStream().use { output ->
            val buffer = ByteArray(BUFFER)
            while (true) {
              val read = input.read(buffer)
              if (read < 0) break
              total += read
              if (total > maxBytes) {
                partial.delete()
                return@call false
              }
              output.write(buffer, 0, read)
            }
          }
        }
        partial.renameTo(target)
      }
    if (!saved) return null
    trim()
    return target.path
  }

  override fun cached(name: String): String? {
    val file = File(cache, name)
    if (!file.isFile) return null
    file.setLastModified(System.currentTimeMillis())
    return file.path
  }

  override fun exists(path: String): Boolean = File(path).isFile

  override fun delete(path: String) {
    File(path).delete()
  }

  override fun sweep(keep: Set<String>, olderThanMs: Long) {
    val before = System.currentTimeMillis() - olderThanMs
    own.listFiles()?.forEach { file -> if (file.path !in keep && file.lastModified() < before) file.delete() }
    cache.listFiles()?.forEach { file -> if (file.name.endsWith(".part")) file.delete() }
    trim()
  }

  override fun clear(): Boolean {
    for (dir in listOf(own, cache)) dir.listFiles()?.forEach { it.deleteRecursively() }
    return own.list().isNullOrEmpty() && cache.list().isNullOrEmpty()
  }

  private fun trim() {
    val files = cache.listFiles()?.filter { it.isFile } ?: return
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
  }
}
