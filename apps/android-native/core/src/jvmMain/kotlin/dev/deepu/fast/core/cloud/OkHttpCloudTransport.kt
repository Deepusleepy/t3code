package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.TransportUnreachable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink

class OkHttpCloudTransport(base: OkHttpClient = OkHttpClient()) : CloudHttp {
  constructor(transport: dev.deepu.fast.core.net.OkHttpTransport) : this(transport.client)

  private val client = base.newBuilder()
    .cookieJar(CookieJar.NO_COOKIES)
    .authenticator(Authenticator.NONE)
    .followRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(4, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    .build()

  override suspend fun execute(request: HttpRequest): CloudResponse = suspendCancellableCoroutine { continuation ->
    val builder = Request.Builder().url(request.url).header("Cache-Control", "no-store")
    for ((key, value) in request.headers) builder.header(key, value)
    val body = request.body?.let { OneShot(it.toRequestBody(request.contentType?.toMediaType())) }
    val call = client.newCall(builder.method(request.method, body).build())
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
      override fun onFailure(call: Call, e: IOException) {
        if (!continuation.isActive) return
        continuation.resumeWithException(TransportUnreachable("Cloud request interrupted"))
      }

      override fun onResponse(call: Call, response: Response) {
        val body = try {
          response.use {
            if (it.body?.source()?.request(1_048_577) == true) throw IOException()
            it.body?.string().orEmpty()
          }
        } catch (_: IOException) {
          null
        }
        val result = CloudResponse(
          HttpResponse(response.code, body.orEmpty()), response.header("Authorization"), response.header("Retry-After"),
          interrupted = body == null,
        )
        continuation.resume(result)
      }
    })
  }

  private class OneShot(private val body: RequestBody) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
  }
}

class OkHttpShellHttp(private val transport: () -> dev.deepu.fast.core.net.OkHttpTransport) : ShellHttp {
  private val client by lazy {
    transport().client.newBuilder()
      .followRedirects(false)
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(20, TimeUnit.SECONDS)
      .build()
  }

  override suspend fun load(request: HttpRequest, started: () -> Unit): String? = suspendCancellableCoroutine { result ->
    val builder = Request.Builder().url(request.url).header("Cache-Control", "no-store")
    for ((name, value) in request.headers) builder.header(name, value)
    val call = client.newCall(builder.get().build())
    result.invokeOnCancellation { call.cancel() }
    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (result.isActive) result.resume(null)
        }

        override fun onResponse(call: Call, response: Response) {
          val body = try {
            response.use { res ->
              if (!result.isActive || res.code != 200) return@use null
              val source = res.body?.source() ?: return@use null
              started()
              if (source.request(MAX_SHELL_BYTES + 1)) return@use null
              res.body?.string()
            }
          } catch (_: Exception) {
            null
          }
          if (result.isActive) result.resume(body)
        }
      },
    )
  }

  private companion object {
    const val MAX_SHELL_BYTES = 16L * 1024 * 1024
  }
}
