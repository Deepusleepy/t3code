package dev.deepu.fast.core.auth

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers

/** How requests prove possession of an access token. DPoP adds a proof per request signed by [Dpop.keyAlias]. */
sealed interface TokenBinding {
  data object Bearer : TokenBinding

  data class Dpop(val keyAlias: String) : TokenBinding
}

data class Credential(
  val environmentId: EnvironmentId,
  val origin: String,
  val accessToken: String,
  val binding: TokenBinding,
  val scopes: List<String>,
  val expiresAtEpochMs: Long,
) {
  fun isExpired(nowEpochMs: Long): Boolean = nowEpochMs >= expiresAtEpochMs

  override fun toString(): String = "Credential(${environmentId.value}, $origin, ${binding}, expires=$expiresAtEpochMs)"

  companion object {
    fun encodeJson(credential: Credential): String = buildString(256) { appendCredential(credential) }

    fun encodeJsonList(credentials: List<Credential>): String =
      buildString(credentials.size * 256 + 2) {
        append('[')
        for (i in credentials.indices) {
          if (i > 0) append(',')
          appendCredential(credentials[i])
        }
        append(']')
      }

    fun decodeJson(text: String): Credential {
      val r = JsonReader(text)
      val out = readCredential(r)
      r.expectEnd()
      return out
    }

    fun decodeJsonList(text: String): List<Credential> {
      val r = JsonReader(text)
      val out = ArrayList<Credential>()
      r.beginArray()
      while (r.nextElement()) out.add(readCredential(r))
      r.expectEnd()
      return out
    }

    private fun StringBuilder.appendCredential(c: Credential) {
      append("{\"environmentId\":")
      JsonWriter.quote(this, c.environmentId.value)
      append(",\"origin\":")
      JsonWriter.quote(this, c.origin)
      append(",\"accessToken\":")
      JsonWriter.quote(this, c.accessToken)
      append(",\"binding\":")
      when (val b = c.binding) {
        TokenBinding.Bearer -> append("{\"type\":\"bearer\"}")
        is TokenBinding.Dpop -> {
          append("{\"type\":\"dpop\",\"keyAlias\":")
          JsonWriter.quote(this, b.keyAlias)
          append('}')
        }
      }
      append(",\"scopes\":[")
      for (i in c.scopes.indices) {
        if (i > 0) append(',')
        JsonWriter.quote(this, c.scopes[i])
      }
      append("],\"expiresAtEpochMs\":")
      append(c.expiresAtEpochMs)
      append('}')
    }

    private fun readCredential(r: JsonReader): Credential {
      var envId = ""
      var origin = ""
      var token = ""
      var binding: TokenBinding? = null
      var scopes: List<String> = emptyList()
      var expires = 0L
      r.readMembers(CredentialKeys) { key ->
        when (key) {
          CredentialKeys.environmentId -> envId = r.readString()
          CredentialKeys.origin -> origin = r.readString()
          CredentialKeys.accessToken -> token = r.readString()
          CredentialKeys.binding -> binding = readBinding(r)
          CredentialKeys.scopes -> {
            val list = ArrayList<String>()
            r.beginArray()
            while (r.nextElement()) list.add(r.readString())
            scopes = list
          }
          CredentialKeys.expiresAtEpochMs -> expires = r.readLong()
        }
      }
      return Credential(EnvironmentId(envId), origin, token, binding ?: throw WireFault("missing binding"), scopes, expires)
    }

    private fun readBinding(r: JsonReader): TokenBinding {
      var type = ""
      var alias: String? = null
      r.readMembers(BindingKeys) { key ->
        when (key) {
          BindingKeys.type -> type = r.readString()
          BindingKeys.keyAlias -> alias = r.readString()
        }
      }
      return when (type) {
        "bearer" -> TokenBinding.Bearer
        "dpop" -> TokenBinding.Dpop(alias ?: throw WireFault("missing binding.keyAlias"))
        else -> throw WireFault("unknown token binding: $type")
      }
    }
  }
}

private object CredentialKeys : KeyTable("credential") {
  val environmentId = required("environmentId")
  val origin = required("origin")
  val accessToken = required("accessToken")
  val binding = required("binding")
  val scopes = required("scopes")
  val expiresAtEpochMs = required("expiresAtEpochMs")
}

private object BindingKeys : KeyTable("binding") {
  val type = required("type")
  val keyAlias = key("keyAlias")
}

/** Produces the auth headers for one request. A DPoP signer slots in here without changing callers. */
fun interface RequestAuthorizer {
  fun headers(credential: Credential, method: String, url: String): List<Pair<String, String>>
}

object BearerAuthorizer : RequestAuthorizer {
  override fun headers(credential: Credential, method: String, url: String): List<Pair<String, String>> =
    when (credential.binding) {
      TokenBinding.Bearer -> listOf("Authorization" to "Bearer ${credential.accessToken}")
      is TokenBinding.Dpop -> throw UnsupportedOperationException("DPoP signing is not available yet")
    }
}
