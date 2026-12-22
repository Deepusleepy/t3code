package dev.deepu.fast.core.auth

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers
import kotlin.coroutines.cancellation.CancellationException

const val ORCHESTRATION_PROTOCOL = 2

data class EnvironmentDescriptor(
  val environmentId: String,
  val label: String,
  val serverVersion: String? = null,
  val orchestrationProtocolVersion: Int = 1,
  val capabilities: Map<String, String> = emptyMap(),
) {
  fun capability(name: String): Boolean = capabilities[name] == "true"

  fun capabilityInt(name: String): Int? = capabilities[name]?.toIntOrNull()

  companion object {
    fun encodeJson(d: EnvironmentDescriptor): String =
      buildString(256) {
        append("{\"environmentId\":")
        JsonWriter.quote(this, d.environmentId)
        append(",\"label\":")
        JsonWriter.quote(this, d.label)
        if (d.serverVersion != null) {
          append(",\"serverVersion\":")
          JsonWriter.quote(this, d.serverVersion)
        }
        append(",\"orchestrationProtocolVersion\":")
        append(d.orchestrationProtocolVersion)
        append(",\"capabilities\":{")
        var first = true
        for ((k, v) in d.capabilities) {
          if (!first) append(',')
          first = false
          JsonWriter.quote(this, k)
          append(':')
          append(v)
        }
        append("}}")
      }

    fun decodeJson(text: String): EnvironmentDescriptor {
      val r = JsonReader(text)
      var id = ""
      var label = ""
      var serverVersion: String? = null
      var protocolVersion = 1
      var capabilities: Map<String, String> = emptyMap()
      r.readMembers(DescriptorKeys) { key ->
        when (key) {
          DescriptorKeys.environmentId -> id = r.readString()
          DescriptorKeys.label -> label = r.readString()
          DescriptorKeys.serverVersion -> serverVersion = r.readStringOrNull()
          DescriptorKeys.orchestrationProtocolVersion -> protocolVersion = r.readInt()
          DescriptorKeys.capabilities -> {
            if (r.readNull()) {
              capabilities = emptyMap()
            } else {
              val map = LinkedHashMap<String, String>()
              r.beginObject()
              while (true) {
                val capKey = r.nextKeyString() ?: break
                map[capKey] = r.readRaw()
              }
              capabilities = map
            }
          }
        }
      }
      r.expectEnd()
      return EnvironmentDescriptor(id, label, serverVersion, protocolVersion, capabilities)
    }

    fun ackWindowOf(descriptorJson: String): Int {
      return try {
        val r = JsonReader(descriptorJson)
        var ackWindow: Int? = null
        r.readMembers(AckWindowRootKeys) { key ->
          if (key == AckWindowRootKeys.capabilities && r.isObject()) {
            r.readMembers(AckWindowCapKeys) { cap ->
              if (cap == AckWindowCapKeys.wsAckWindow && r.isNumber()) ackWindow = r.readInt()
              else r.skipValue()
            }
          } else {
            r.skipValue()
          }
        }
        ackWindow ?: 1
      } catch (_: WireFault) {
        1
      }
    }
  }
}

data class AccessTokenResult(
  val accessToken: String,
  val tokenType: String,
  val expiresInSeconds: Long,
  val scope: String? = null,
) {
  override fun toString() = "AccessTokenResult(expiresInSeconds=$expiresInSeconds)"

  companion object {
    fun decodeJson(text: String): AccessTokenResult {
      val r = JsonReader(text)
      var accessToken = ""
      var tokenType = ""
      var expiresIn = 0L
      var scope: String? = null
      r.readMembers(TokenResultKeys) { key ->
        when (key) {
          TokenResultKeys.accessToken -> accessToken = r.readString()
          TokenResultKeys.tokenType -> tokenType = r.readString()
          TokenResultKeys.expiresIn -> expiresIn = r.readLong()
          TokenResultKeys.scope -> scope = r.readStringOrNull()
        }
      }
      r.expectEnd()
      return AccessTokenResult(accessToken, tokenType, expiresIn, scope)
    }
  }
}

private object DescriptorKeys : KeyTable("descriptor") {
  val environmentId = required("environmentId")
  val label = required("label")
  val serverVersion = key("serverVersion")
  val orchestrationProtocolVersion = key("orchestrationProtocolVersion")
  val capabilities = key("capabilities")
}

private object AckWindowRootKeys : KeyTable("descriptor") {
  val capabilities = key("capabilities")
}

private object AckWindowCapKeys : KeyTable("capabilities") {
  val wsAckWindow = key("wsAckWindow")
}

private object TokenResultKeys : KeyTable("token") {
  val accessToken = required("access_token")
  val tokenType = required("token_type")
  val expiresIn = required("expires_in")
  val scope = key("scope")
}

enum class PairFailure {
  InvalidLink, Unreachable, ProtocolMismatch, CodeRejected,

  /** The address answers as a host already saved here under other addresses. No code was spent. */
  AlreadySaved, Unknown,
}

class PairingFailed(val reason: PairFailure, message: String) : RuntimeException(message)

class EnvironmentHttp(private val http: HttpTransport) {
  private companion object {
    const val HOST_STARTING = 503
    const val STARTING_MESSAGE = "The host is still starting. Try again in a moment."
  }

  suspend fun discover(origin: Origin): EnvironmentDescriptor {
    val response =
      try {
        http.execute(HttpRequest("GET", origin.value + "/.well-known/t3/environment"))
      } catch (error: TransportUnreachable) {
        throw PairingFailed(PairFailure.Unreachable, "${origin.value} did not answer. Check the address and that this phone can reach it.")
      }
    if (response.code == HOST_STARTING) throw PairingFailed(PairFailure.Unreachable, STARTING_MESSAGE)
    if (response.code != 200) throw PairingFailed(PairFailure.Unreachable, "Discovery returned HTTP ${response.code}")
    val descriptor =
      try {
        EnvironmentDescriptor.decodeJson(response.body)
      } catch (error: Exception) {
        throw PairingFailed(PairFailure.Unreachable, "Not a compatible host")
      }
    if (descriptor.orchestrationProtocolVersion != ORCHESTRATION_PROTOCOL) {
      throw PairingFailed(PairFailure.ProtocolMismatch, "Host speaks protocol ${descriptor.orchestrationProtocolVersion}, this app needs $ORCHESTRATION_PROTOCOL")
    }
    return descriptor
  }

  internal suspend fun pair(target: PairingTarget, env: EnvironmentId, alias: String, proofs: Proofs, nowMs: () -> Long): Credential {
    val request = exchangeRequest(target.origin, target.code, proofs, pairing = true)
    val response = try {
      http.execute(request)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: TransportUnreachable) {
      throw PairingFailed(PairFailure.Unreachable, "${target.origin.value} stopped answering while pairing. If the code no longer works, make a new one on the host.")
    } catch (_: Exception) {
      throw PairingFailed(PairFailure.Unreachable, "Token exchange refused or interrupted. Check the host and try again.")
    }
    if (response.code == HOST_STARTING) throw PairingFailed(PairFailure.Unreachable, STARTING_MESSAGE)
    if (response.code in 400..499) throw PairingFailed(PairFailure.CodeRejected, "The pairing code was rejected (HTTP ${response.code})")
    if (response.code != 200) throw PairingFailed(PairFailure.Unknown, "Token exchange returned HTTP ${response.code}")
    return try {
      response.credential(env, target.origin, alias, nowMs())
    } catch (_: Exception) {
      throw PairingFailed(PairFailure.Unknown, "Host did not issue a device-bound token")
    }
  }
}

internal suspend fun exchangeRequest(origin: Origin, subject: String, proofs: Proofs, pairing: Boolean): HttpRequest {
  val url = origin.value + "/oauth/token"
  return HttpRequest(
    "POST", url, listOf("DPoP" to proofs.sign("POST", url)),
    body = tokenForm(subject, pairing),
    contentType = "application/x-www-form-urlencoded",
  )
}

internal fun tokenForm(subject: String, pairing: Boolean): String = buildString {
  append("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Atoken-exchange")
  append("&subject_token=").append(PairingLinks.formEncode(subject))
  val access = "urn%3Aietf%3Aparams%3Aoauth%3Atoken-type%3Aaccess_token"
  append("&subject_token_type=").append(if (pairing) "urn%3At3%3Aparams%3Aoauth%3Atoken-type%3Aenvironment-bootstrap" else access)
  append("&requested_token_type=").append(access)
  if (pairing) append("&client_label=Android&client_device_type=mobile&client_os=android")
}

internal fun HttpResponse.credential(env: EnvironmentId, origin: Origin, alias: String, now: Long): Credential {
  val token = AccessTokenResult.decodeJson(body)
  require(token.tokenType == "DPoP" && token.accessToken.isNotBlank() && token.expiresInSeconds > 0)
  return Credential(
    env, origin.value, token.accessToken, TokenBinding.Dpop(alias),
    token.scope?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
    now + token.expiresInSeconds * 1000,
  )
}

fun webSocketUrl(origin: Origin): String =
  origin.webSocketBase + "/ws?orchestrationProtocol=$ORCHESTRATION_PROTOCOL&clientSurface=mobile&clientDeviceType=phone&clientOs=android"
