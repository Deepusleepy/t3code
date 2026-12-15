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
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class HttpFailure(val code: Int, val body: String) : RuntimeException("HTTP $code")

class NotConnected : RuntimeException("no live connection")

/** Everything one connected environment owns: its socket, list sync, outbox and open threads. */
class EnvironmentRuntime(
  val environmentId: EnvironmentId,
  label: String,
  origin: String,
  capabilities: JsonObject,
  val scope: CoroutineScope,
  val db: Database,
  val threadStore: ThreadStore,
  val deriver: FeedDeriver,
  private val http: HttpTransport,
  sockets: WireSocketFactory,
  private val credentials: CredentialStore,
  private val authorizer: RequestAuthorizer,
  val monotonicMs: () -> Long,
  val wallClockMs: () -> Long,
  val backoff: Backoff = Backoff(),
  liveness: Liveness = Liveness(),
  val reportError: (String, Throwable) -> Unit = { _, _ -> },
) {
  @Volatile var label: String = label
    private set
  @Volatile var origin: String = origin
    private set
  @Volatile var capabilities: JsonObject = capabilities
    private set
  val link = EnvironmentLink(scope, sockets, { credentials.load(environmentId) }, authorizer, monotonicMs, liveness, backoff)
  val shell =
    ShellSync(
      environmentId = environmentId,
      environmentLabel = { this.label },
      supports = ::supports,
      db = db,
      scope = scope,
      link = link,
      backoff = backoff,
      nowMs = wallClockMs,
      monotonicMs = monotonicMs,
      reportError = reportError,
    )
  val outbox = Outbox(environmentId, db, scope, link.session, wallClockMs, reportError)
  val threads = HashMap<String, ThreadSync>()

  fun start() {
    link.start()
    shell.start()
    outbox.start()
  }

  /** Points this environment at a fresh pairing: new address and metadata, and a new connection. */
  fun repoint(origin: String, label: String, capabilities: JsonObject) {
    this.origin = origin
    this.label = label
    this.capabilities = capabilities
    link.restart()
  }

  /** Sends a command on the live connection only; a command that must not replay later never waits for one. */
  suspend fun callLive(tag: String, payload: JsonObject): kotlinx.serialization.json.JsonElement {
    val session = link.session.value?.takeIf { it.isOpen } ?: throw NotConnected()
    return session.call(tag, payload)
  }

  fun supports(capability: String): Boolean = (capabilities[capability] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

  suspend fun credential(): Credential? = credentials.load(environmentId)

  suspend fun authorizedGet(pathAndQuery: String): String = authorized("GET", pathAndQuery, null)

  /** HTTP on the origin the stored credential was issued for, the same one the socket uses. */
  suspend fun authorized(method: String, pathAndQuery: String, body: String?): String {
    val credential = credential() ?: throw HttpFailure(401, "")
    return authorized(credential, method, pathAndQuery, body)
  }

  suspend fun authorized(credential: Credential, method: String, pathAndQuery: String, body: String?): String {
    val url = credential.origin + pathAndQuery
    val headers = authorizer.headers(credential, method, url) + ("x-t3-orchestration-protocol" to ORCHESTRATION_PROTOCOL.toString())
    val response = withContext(Dispatchers.IO) { http.execute(HttpRequest(method, url, headers, body, if (body != null) "application/json" else null)) }
    if (response.code !in 200..299) throw HttpFailure(response.code, response.body)
    return response.body
  }

  suspend fun fetchHistory(threadId: String, cursor: String, view: String = "activity"): JsonObject {
    val query =
      if (view == "work") {
        "cursor=${encodeSegment(cursor)}&view=work&compactIds=1&dedupeBodies=1&compactItemBodies=1"
      } else {
        "cursor=${encodeSegment(cursor)}&view=${encodeSegment(view)}&compactIds=1&dedupeBodies=1&compactItemBodies=1&deferWork=1&deferTurns=1"
      }
    val body = authorizedGet("/api/orchestration/threads/${encodeSegment(threadId)}/history?$query")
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
