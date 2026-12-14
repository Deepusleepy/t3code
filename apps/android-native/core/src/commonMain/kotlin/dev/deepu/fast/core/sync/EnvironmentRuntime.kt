package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.CredentialStore
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.RequestAuthorizer
import dev.deepu.fast.core.commands.Outbox
import dev.deepu.fast.core.feed.FeedDeriver
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.ThreadStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class HttpFailure(val code: Int, val body: String) : RuntimeException("HTTP $code")

/** Everything one connected environment owns: its socket, list sync, outbox and open threads. */
class EnvironmentRuntime(
  val environmentId: EnvironmentId,
  var label: String,
  val origin: String,
  var capabilities: JsonObject,
  val scope: CoroutineScope,
  val db: Database,
  val threadStore: ThreadStore,
  val deriver: FeedDeriver,
  private val http: HttpTransport,
  sockets: WireSocketFactory,
  private val credentials: CredentialStore,
  private val authorizer: RequestAuthorizer,
  val nowMs: () -> Long,
  val backoff: Backoff = Backoff(),
  liveness: Liveness = Liveness(),
) {
  val link = EnvironmentLink(scope, sockets, { credentials.load(environmentId) }, authorizer, nowMs, liveness, backoff)
  val shell = ShellSync(environmentId, { label }, db, scope, link, backoff, nowMs)
  val outbox = Outbox(environmentId, db, scope, link.session, nowMs)
  val threads = HashMap<String, ThreadSync>()

  fun start() {
    link.start()
    shell.start()
    outbox.start()
  }

  fun supports(capability: String): Boolean = (capabilities[capability] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

  suspend fun credential(): Credential? = credentials.load(environmentId)

  suspend fun authorizedGet(pathAndQuery: String): String = authorized("GET", pathAndQuery, null)

  suspend fun authorized(method: String, pathAndQuery: String, body: String?): String {
    val credential = credential() ?: throw HttpFailure(401, "")
    val url = origin + pathAndQuery
    val headers = authorizer.headers(credential, method, url) + ("x-t3-orchestration-protocol" to ORCHESTRATION_PROTOCOL.toString())
    val response = withContext(Dispatchers.IO) { http.execute(HttpRequest(method, url, headers, body, if (body != null) "application/json" else null)) }
    if (response.code !in 200..299) throw HttpFailure(response.code, response.body)
    return response.body
  }

  suspend fun fetchHistory(threadId: String, cursor: String): JsonObject {
    val body = authorizedGet("/api/orchestration/threads/${encodeSegment(threadId)}/history?cursor=${encodeSegment(cursor)}&view=activity")
    return WireJson.parseToJsonElement(body) as JsonObject
  }

  private fun encodeSegment(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
      val code = byte.toInt() and 0xff
      val char = code.toChar()
      if (code < 128 && (char.isLetterOrDigit() || char == '-' || char == '_' || char == '.' || char == '~')) append(char)
      else {
        append('%')
        append("0123456789ABCDEF"[code shr 4])
        append("0123456789ABCDEF"[code and 0xf])
      }
    }
  }
}
