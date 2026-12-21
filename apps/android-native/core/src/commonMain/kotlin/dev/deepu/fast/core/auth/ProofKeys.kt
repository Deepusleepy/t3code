package dev.deepu.fast.core.auth

import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.io.encoding.Base64

interface ProofKeys {
  suspend fun warm() = Unit
  suspend fun create(alias: String): ProofKey
  suspend fun load(alias: String): ProofKey?
  suspend fun delete(alias: String)
  suspend fun clear()
  fun sha256(bytes: ByteArray): ByteArray
}

interface ProofKey {
  val x: String
  val y: String
  /** ES256, returning the two unsigned 32-byte integers r and s concatenated. */
  suspend fun sign(input: ByteArray): ByteArray
}

class ProofKeyLost : Exception("The paired proof key is no longer available")

internal class PairedVault(private val vault: SecretVault, private val keys: ProofKeys) : SecretVault by vault {
  override suspend fun delete(ref: CredentialRef) {
    keys.delete(ref.key)
    vault.delete(ref)
  }

  override suspend fun clear() {
    keys.clear()
    vault.clear()
  }
}

internal val unpadded = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal class Proofs(private val key: ProofKey, private val nowMs: () -> Long, private val newId: () -> String) {
  private val header = unpadded.encode(
    """{"typ":"dpop+jwt","alg":"ES256","jwk":{"kty":"EC","crv":"P-256","x":"${key.x}","y":"${key.y}"}}""".encodeToByteArray()
  )

  suspend fun sign(method: String, url: String, tokenHash: String? = null): String {
    val target = url.substringBefore('?').substringBefore('#')
    val htu = if (target.startsWith("ws")) "http" + target.substring(2) else target
    val payload = buildString(192) {
      append("""{"htm":"${method.uppercase()}","htu":""")
      JsonWriter.quote(this, htu)
      append(""","jti":""")
      JsonWriter.quote(this, newId())
      append(""","iat":""").append(nowMs() / 1000)
      if (tokenHash != null) append(""","ath":"$tokenHash""").append('"')
      append('}')
    }
    val input = header + "." + unpadded.encode(payload.encodeToByteArray())
    return input + "." + unpadded.encode(key.sign(input.encodeToByteArray()))
  }
}
