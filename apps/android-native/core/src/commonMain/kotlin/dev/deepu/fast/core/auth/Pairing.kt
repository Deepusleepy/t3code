package dev.deepu.fast.core.auth

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

const val ORCHESTRATION_PROTOCOL = 2

@Serializable
data class EnvironmentDescriptor(
  val environmentId: String,
  val label: String,
  val serverVersion: String? = null,
  val orchestrationProtocolVersion: Int = 1,
  val capabilities: JsonObject = JsonObject(emptyMap()),
) {
  fun capability(name: String): Boolean = (capabilities[name] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
}

@Serializable
data class AccessTokenResult(
  @SerialName("access_token") val accessToken: String,
  @SerialName("token_type") val tokenType: String,
  @SerialName("expires_in") val expiresInSeconds: Long,
  val scope: String? = null,
)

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
        WireJson.decodeFromString(EnvironmentDescriptor.serializer(), response.body)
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
        WireJson.decodeFromString(AccessTokenResult.serializer(), response.body)
      } catch (error: IllegalArgumentException) {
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
