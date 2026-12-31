package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.TransportUnreachable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink

class OkHttpCloudTransport internal constructor(private val client: OkHttpClient) : CloudHttp {
  constructor() : this(
    OkHttpClient.Builder()
      .followRedirects(false)
      .retryOnConnectionFailure(false)
      .callTimeout(15, TimeUnit.SECONDS)
      .build()
  )

  override suspend fun execute(request: HttpRequest): CloudResponse = suspendCancellableCoroutine { continuation ->
    val builder = Request.Builder().url(request.url).header("Cache-Control", "no-store")
    for ((key, value) in request.headers) builder.header(key, value)
    val body = request.body?.let { OneShot(it.toRequestBody(request.contentType?.toMediaType())) }
    val call = client.newCall(builder.method(request.method, body).build())
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
      override fun onFailure(call: Call, e: IOException) {
        continuation.resumeWithException(TransportUnreachable("Cloud request interrupted"))
      }

      override fun onResponse(call: Call, response: Response) {
        try {
          val result = response.use {
            if (it.body?.source()?.request(1_048_577) == true) throw IOException()
            CloudResponse(HttpResponse(it.code, it.body?.string().orEmpty()), it.header("Authorization"), it.header("Retry-After"))
          }
          continuation.resume(result)
        } catch (failure: IOException) {
          onFailure(call, failure)
        }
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
