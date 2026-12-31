package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.cloud.RELAY_ORIGIN
import dev.deepu.fast.core.cloud.segment
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.speech.SpeechService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun T3Core.accessAdmin(scope: CoroutineScope): AccessAdminStore {
  val registry = runtime as Registry
  return AccessAdminStore(scope, hosts = {
    val tunnels = connectRoutes().filter { it.source == Provenance.ManagedTunnel }.associateBy { it.id }
    environments.value.mapNotNull { host ->
      val session = registry.port(host.id)?.sessions?.value ?: return@mapNotNull null
      val (origin, http) = registry.activeHttp(host.id, session) ?: return@mapNotNull null
      val registration = tunnels[host.id]?.let { route ->
        route.registration(registry::cloudAccount) {
          registry.port(host.id)?.sessions?.value === session && !session.ended.isCompleted && route in connectRoutes()
        }
      }
      AccessHost(host.id, host.label, origin, http, session.accessRpc(), registration)
    }
  })
}

internal fun ConnectRoute.registration(
  account: (CloudHttp, String) -> CloudAccountEngine,
  current: () -> Boolean,
): ServerRegistration? {
  val link = membership ?: return null
  if (source != Provenance.ManagedTunnel || link.accountId.isBlank() || link.linkedAtMs <= 0) return null
  return ServerRegistration(id, link) { http, version ->
    withContext(Dispatchers.Default) {
      check(current())
      var discovery: HttpRequest? = null
      var linkedAt: String? = null
      val client = account(CloudHttp { request ->
        http.execute(request).also { response ->
          if (request.method == "GET" && request.url == "$RELAY_ORIGIN/v1/environments") {
            discovery = request
            linkedAt = AccessWire.linkedAt(response.checked().body, id, link.linkedAtMs)
          }
        }
      }, version)
      try {
        check(client.restore()?.userId == link.accountId && current())
        val machines = client.discover()
        val timestamp = linkedAt ?: return@withContext false
        if (machines.singleOrNull { it.id == id }?.linkedAtMs != link.linkedAtMs) return@withContext false
        val url = "$RELAY_ORIGIN/v1/client/environment-links/${segment(id.value)}?linkedAt=${segment(timestamp)}"
        check(current())
        val request = HttpRequest("DELETE", url, checkNotNull(discovery).headers)
        AccessWire.ok(http.execute(request).checked().body)
      } finally {
        client.invalidateAccess()
      }
    }
  }
}

fun T3Core.speechService(id: EnvironmentId): SpeechService? {
  val registry = runtime as Registry
  val session = registry.port(id)?.sessions?.value ?: return null
  val (origin, http) = registry.activeHttp(id, session) ?: return null
  return SpeechService(id, origin, http) { request, bytes ->
    http.execute(request.copy(binaryBody = bytes))
  }
}
