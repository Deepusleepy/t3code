package dev.deepu.fast.core.auth

import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The network of a pairing. Each request ends on its own after [REQUEST_MS]. A one-time code is spent by the time its answer
 * arrives, so an answer that did arrive is returned even when the pairing was called off or ran out of time just then.
 */
internal class PairingTransport(private val http: HttpTransport) : HttpTransport {
  override suspend fun execute(request: HttpRequest): HttpResponse {
    var answer: HttpResponse? = null
    try {
      withTimeoutOrNull(REQUEST_MS) {
        withContext(Dispatchers.Unconfined) { answer = http.execute(request.copy(connectTimeoutMs = ADDRESS_MS)) }
      }
    } catch (cancelled: CancellationException) {
      if (answer == null) throw cancelled
    }
    return answer ?: throw TransportUnreachable("no answer in $REQUEST_MS ms")
  }

  private companion object {
    /** As long as the official apps wait for each request of a pairing. */
    const val REQUEST_MS = 10_000L
    const val ADDRESS_MS = 4_000L
  }
}
