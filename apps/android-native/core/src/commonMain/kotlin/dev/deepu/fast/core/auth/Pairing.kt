package dev.deepu.fast.core.auth

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers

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

enum class PairFailure { InvalidLink, Unreachable, ProtocolMismatch, CodeRejected, Unknown }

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
        throw PairingFailed(PairFailure.Unreachable, "Could not reach ${origin.value}")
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

  /** Spends the one-time code. Never retried under another scheme. */
  suspend fun exchangeBearer(target: PairingTarget, descriptor: EnvironmentDescriptor, nowEpochMs: Long, clientLabel: String = "Android"): Credential {
    val form =
      listOf(
          "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
          "subject_token" to target.code,
          "subject_token_type" to "urn:t3:params:oauth:token-type:environment-bootstrap",
          "requested_token_type" to "urn:ietf:params:oauth:token-type:access_token",
          "client_label" to clientLabel,
          "client_device_type" to "mobile",
          "client_os" to "android",
        )
        .joinToString("&") { (key, value) -> PairingLinks.formEncode(key) + "=" + PairingLinks.formEncode(value) }
    val response =
      try {
        http.execute(HttpRequest("POST", target.origin.value + "/oauth/token", body = form, contentType = "application/x-www-form-urlencoded"))
      } catch (error: TransportUnreachable) {
        throw PairingFailed(PairFailure.Unreachable, "Lost the host while pairing")
      }
    if (response.code == HOST_STARTING) throw PairingFailed(PairFailure.Unreachable, STARTING_MESSAGE)
    if (response.code in 400..499) throw PairingFailed(PairFailure.CodeRejected, "The pairing code was rejected (HTTP ${response.code})")
    if (response.code != 200) throw PairingFailed(PairFailure.Unknown, "Token exchange returned HTTP ${response.code}")
    val token =
      try {
        AccessTokenResult.decodeJson(response.body)
      } catch (error: Exception) {
        throw PairingFailed(PairFailure.Unknown, "Host returned an unreadable token")
      }
    if (!token.tokenType.equals("Bearer", ignoreCase = true)) {
      throw PairingFailed(PairFailure.Unknown, "Host issued a ${token.tokenType} token without a proof")
    }
    return Credential(
      environmentId = EnvironmentId(descriptor.environmentId),
      origin = target.origin.value,
      accessToken = token.accessToken,
      binding = TokenBinding.Bearer,
      scopes = token.scope?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
      expiresAtEpochMs = nowEpochMs + token.expiresInSeconds * 1000,
    )
  }
}

fun webSocketUrl(origin: Origin): String =
  origin.webSocketBase + "/ws?orchestrationProtocol=$ORCHESTRATION_PROTOCOL&clientSurface=mobile&clientDeviceType=phone&clientOs=android"
