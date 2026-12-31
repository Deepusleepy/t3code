package dev.deepu.fast.app.cloud

import dev.deepu.fast.core.cloud.ShellHttp
import dev.deepu.fast.core.net.HttpRequest
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

internal object AndroidShellHttp : ShellHttp {
  private val io = Dispatchers.IO.asExecutor()

  override suspend fun load(request: HttpRequest, started: () -> Unit): String? = suspendCancellableCoroutine { result ->
    io.execute {
      if (!result.isActive) return@execute
      val body = try {
        val connection = URL(request.url).openConnection() as HttpsURLConnection
        result.invokeOnCancellation { io.execute { connection.disconnect() } }
        try {
          connection.instanceFollowRedirects = false
          connection.useCaches = false
          connection.connectTimeout = 15_000
          connection.readTimeout = 20_000
          for ((name, value) in request.headers) connection.setRequestProperty(name, value)
          if (result.isActive && connection.responseCode == 200) {
            started()
            connection.readShell()
          } else null
        } finally {
          connection.disconnect()
        }
      } catch (_: Exception) {
        null
      }
      result.resume(body)
    }
  }

  private fun HttpsURLConnection.readShell(): String? = inputStream.bufferedReader().use { input ->
    val buffer = CharArray(8192)
    buildString {
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (length + count > 16 * 1024 * 1024) return null
        append(buffer, 0, count)
      }
    }
  }
}
