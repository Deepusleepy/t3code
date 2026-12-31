package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.speech.SpeechService
import kotlinx.coroutines.CoroutineScope

fun T3Core.accessAdmin(scope: CoroutineScope): AccessAdminStore {
  val registry = runtime as Registry
  return AccessAdminStore(scope, hosts = {
    environments.value.mapNotNull { host ->
      val session = registry.port(host.id)?.sessions?.value ?: return@mapNotNull null
      val (origin, http) = registry.activeHttp(host.id, session) ?: return@mapNotNull null
      AccessHost(host.id, host.label, origin, http, session.accessRpc())
    }
  })
}

fun T3Core.speechService(id: EnvironmentId): SpeechService? {
  val registry = runtime as Registry
  val session = registry.port(id)?.sessions?.value ?: return null
  val (origin, http) = registry.activeHttp(id, session) ?: return null
  return SpeechService(id, origin, http) { request, bytes ->
    http.execute(request.copy(binaryBody = bytes))
  }
}
