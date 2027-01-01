package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.AccessTokenResult
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.ProofKey
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.routeAddress
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.io.encoding.Base64

data class CloudEnvironment(val id: EnvironmentId, val label: String, val origin: Origin, val linkedAtMs: Long)
data class CloudStatus(val online: Boolean, val origin: Origin, val checkedAtMs: Long)
class HostRequest internal constructor(
  val account: CloudAccount,
  val id: String,
  val environmentId: EnvironmentId,
  val hostName: String,
  val status: String,
  val thumbprint: String,
  val verificationCode: String,
  val expiresAtMs: Long,
)

internal class Bootstrap(val origin: Origin, val credential: String, val expiresAtMs: Long)
class RelayUnavailable : Exception("Relay unavailable")
private const val ACCESS_TYPE = "urn:ietf:params:oauth:token-type:access_token"
private const val SCOPES = "environment:connect environment:status"
private const val JSON = "application/json"

internal val CloudFailure.endpointFailure: Boolean
  get() = status == 502 || status == 504 ||
    (code == "environment_connect_not_authorized" && when (reason) {
      "endpoint_provider_not_managed", "managed_endpoint_allocation_not_found",
      "managed_endpoint_base_domain_not_configured", "managed_endpoint_allocation_not_ready",
      "managed_endpoint_hostname_invalid", "managed_endpoint_mismatch" -> true
      else -> false
    })

internal fun ProofKeys.digest(value: String) = unpadded.encode(sha256(value.encodeToByteArray()))

internal class RelayClient(
  private val http: CloudHttp,
  private val clerk: ClerkClient,
  val account: CloudAccount,
  private val keys: ProofKeys,
  key: ProofKey,
  private val nowMs: () -> Long,
  newId: () -> String,
) {
  val proofs = Proofs(key, nowMs, newId)
  val thumbprint = keys.digest("""{"crv":"P-256","kty":"EC","x":"${key.x}","y":"${key.y}"}""")
  private class Token(val value: String, val expires: Long)
  private val exchange = Mutex()
  private var cached: Token? = null

  private suspend fun <T> withJwt(send: suspend (String) -> T): T {
    val (token, reused) = clerk.token(account)
    return try {
      send(token)
    } catch (failure: CloudFailure) {
      if (failure.status != 401) throw failure
      clerk.invalidateJwt(token)
      if (!reused) throw failure
      send(clerk.jwt(account))
    }
  }

  private suspend fun bearer(path: String, body: String? = null): JsonReader = withJwt { jwt ->
    val request = HttpRequest(
      if (body == null) "GET" else "POST", "$RELAY_ORIGIN/v1/$path",
      listOf("Authorization" to "Bearer $jwt"), body, JSON,
    )
    JsonReader(http.execute(request).checked().body)
  }

  suspend fun environments(): List<CloudEnvironment> = bearer("environments").list("environments") {
    val record = record()
    val id = record.id()
    val label = record.label.required()
    val linkedAt = record.linkedAt.validTime()
    if (record.manual) null
    else checkNotNull(record.origin).takeIf { it.reachableFromDevice() }?.let { CloudEnvironment(id, label, it, linkedAt) }
  }.filterNotNull()

  suspend fun requests(): List<HostRequest> = bearer("client/host-requests").list("requests") { hostRequest() }

  suspend fun decide(request: HostRequest, approve: Boolean): HostRequest {
    require(request.account == account && request.status == "pending" && request.expiresAtMs > nowMs())
    val action = if (approve) "approve" else "reject"
    val body = if (approve) buildString {
      append("{\"hostKeyThumbprint\":")
      JsonWriter.quote(this, request.thumbprint)
      append('}')
    } else ""
    val reader = bearer("client/host-requests/${segment(request.id)}/$action", body)
    val result = reader.hostRequest()
    reader.expectEnd()
    check(result.id == request.id && result.thumbprint == request.thumbprint && result.environmentId == request.environmentId)
    return result
  }

  private fun JsonReader.hostRequest(): HostRequest {
    var id: String? = null
    var env: String? = null
    var host: String? = null
    var key: String? = null
    var fingerprint: String? = null
    var status: String? = null
    var expires = 0L
    fields {
      when (it) {
        "requestId" -> id = readString()
        "environmentId" -> env = readString()
        "hostKeyThumbprint" -> fingerprint = readString()
        "environmentPublicKey" -> key = readString()
        "status" -> status = readString()
        "reported" -> fields { if (it == "hostName") host = readString() else skipValue() }
        "expiresAt" -> expires = readTimestamp().epochMs
        else -> skipValue()
      }
    }
    val der = key.required().replace("\\n", "").replace("-----BEGIN PUBLIC KEY-----", "")
      .replace("-----END PUBLIC KEY-----", "").filterNot { it.isWhitespace() }
    val verified = unpadded.encode(keys.sha256(Base64.decode(der)))
    check(verified == fingerprint)
    val digest = keys.sha256("t3-host-request-code-v1:${id.required()}:$verified".encodeToByteArray())
    var bits = 0L
    for (i in 0..4) bits = (bits shl 8) or (digest[i].toLong() and 255)
    val code = buildString {
      for (shift in 35 downTo 0 step 5) {
        if (length == 4) append('-')
        append("0123456789ABCDEFGHJKMNPQRSTVWXYZ"[(bits shr shift).toInt() and 31])
      }
    }
    return HostRequest(account, id.required(), EnvironmentId(env.required()), host.required(), status.required(), verified, code, expires.validTime())
  }

  private suspend fun post(request: HttpRequest): HttpResponse = try {
    http.execute(request).checked()
  } catch (_: TransportUnreachable) {
    throw RelayUnavailable()
  } catch (failure: CloudFailure) {
    val outage = failure.code == null || failure.code == "internal_error" || failure.code == "environment_link_unavailable"
    if (failure.status >= 500 && !failure.endpointFailure && outage) throw RelayUnavailable()
    throw failure
  }

  private suspend fun mint(): Token = withJwt { jwt ->
    val url = "$RELAY_ORIGIN/v1/client/dpop-token"
    val body = form(
      "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
      "subject_token" to jwt,
      "subject_token_type" to "urn:ietf:params:oauth:token-type:jwt",
      "requested_token_type" to ACCESS_TYPE,
      "resource" to RELAY_ORIGIN,
      "scope" to SCOPES,
      "client_id" to RELAY_CLIENT_ID,
    )
    val start = nowMs()
    val response = post(HttpRequest("POST", url, listOf("DPoP" to proofs.sign("POST", url)), body, FORM))
    val access = AccessTokenResult.decodeJson(response.body)
    var issued: String? = null
    JsonReader(response.body).fields { if (it == "issued_token_type") issued = readString() else skipValue() }
    check(issued == ACCESS_TYPE && access.tokenType == "DPoP" && access.accessToken.isNotBlank())
    check(access.scope?.split(' ')?.toSet() == SCOPES.split(' ').toSet())
    check(access.expiresInSeconds in 1..(Long.MAX_VALUE - start) / 1000)
    Token(access.accessToken, start + access.expiresInSeconds * 1000)
  }

  private suspend fun authorizedPost(id: EnvironmentId, action: String, body: String): Record {
    val url = "$RELAY_ORIGIN/v1/environments/${segment(id.value)}/$action"
    var retry = false
    while (true) {
      var reused = true
      val token = exchange.withLock {
        cached?.takeIf { it.expires > nowMs() + 5000 } ?: mint().also {
          cached = it
          reused = false
        }
      }
      val proof = proofs.sign("POST", url, keys.digest(token.value))
      val headers = listOf("Authorization" to "DPoP ${token.value}", "DPoP" to proof)
      try {
        val reader = JsonReader(post(HttpRequest("POST", url, headers, body, JSON)).body)
        val record = reader.record()
        reader.expectEnd()
        check(record.id() == id && checkNotNull(record.origin).reachableFromDevice())
        return record
      } catch (failure: CloudFailure) {
        if (failure.status != 401 || failure.reason != "invalid_bearer") throw failure
        exchange.withLock { if (cached === token) cached = null }
        if (!reused || retry) throw failure
        retry = true
      }
    }
  }

  suspend fun status(id: EnvironmentId): CloudStatus {
    val record = authorizedPost(id, "status", "")
    check(record.status == "online" || record.status == "offline")
    return CloudStatus(record.status == "online", checkNotNull(record.origin), record.checkedAt.validTime())
  }

  suspend fun connect(id: EnvironmentId): Bootstrap {
    val record = authorizedPost(id, "connect", """{"clientProofKeyThumbprint":"$thumbprint"}""")
    check(record.expires > nowMs())
    return Bootstrap(checkNotNull(record.origin), record.credential.required(), record.expires)
  }
}

private class Record {
  var environmentId: String? = null
  var label: String? = null
  var origin: Origin? = null
  var manual = false
  var linkedAt = 0L
  var checkedAt = 0L
  var status: String? = null
  var credential: String? = null
  var expires = 0L
  fun id() = EnvironmentId(environmentId.required())
}

private fun Long.validTime() = also { check(it > 0) }

private fun JsonReader.record(): Record {
  val record = Record()
  fields {
    when (it) {
      "environmentId" -> record.environmentId = readString()
      "label" -> record.label = readString()
      "linkedAt" -> record.linkedAt = readTimestamp().epochMs
      "checkedAt" -> record.checkedAt = readTimestamp().epochMs
      "status" -> record.status = readString()
      "credential" -> record.credential = readString()
      "expiresAt" -> record.expires = readTimestamp().epochMs
      "endpoint" -> {
        var http: String? = null
        var ws: String? = null
        var provider: String? = null
        fields { key ->
          when (key) {
            "httpBaseUrl" -> http = readString().removeSuffix("/")
            "wsBaseUrl" -> ws = readString().removeSuffix("/").removeSuffix("/ws")
            "providerKind" -> provider = readString()
            else -> skipValue()
          }
        }
        check(!record.manual && record.origin == null)
        if (provider == "manual") {
          http.required()
          ws.required()
          record.manual = true
        } else {
          val origin = checkNotNull(routeAddress(http.required()))
          check(provider == "cloudflare_tunnel" || provider == "t3_relay")
          check(origin.scheme == "https" && origin.value == http && origin.webSocketBase == ws)
          record.origin = origin
        }
      }
      else -> skipValue()
    }
  }
  return record
}

private inline fun <T> JsonReader.list(name: String, read: JsonReader.() -> T): List<T> {
  val items = mutableListOf<T>()
  var found = false
  fields {
    if (it == name) {
      check(!found)
      found = true
      elements { items.add(read()) }
    } else skipValue()
  }
  expectEnd()
  check(found)
  return items
}
