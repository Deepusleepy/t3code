package dev.deepu.fast.core.auth

import dev.deepu.fast.core.EnvironmentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** How requests prove possession of an access token. DPoP adds a proof per request signed by [Dpop.keyAlias]. */
@Serializable
sealed interface TokenBinding {
  @Serializable @SerialName("bearer") data object Bearer : TokenBinding

  @Serializable @SerialName("dpop") data class Dpop(val keyAlias: String) : TokenBinding
}

@Serializable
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

/** Credentials live apart from chat data. The app backs this with encrypted storage. */
interface CredentialStore {
  suspend fun load(environmentId: EnvironmentId): Credential?

  suspend fun save(credential: Credential)

  suspend fun remove(environmentId: EnvironmentId)
}

class InMemoryCredentialStore : CredentialStore {
  private val values = HashMap<EnvironmentId, Credential>()

  override suspend fun load(environmentId: EnvironmentId): Credential? = synchronizedAccess { values[environmentId] }

  override suspend fun save(credential: Credential) = synchronizedAccess { values[credential.environmentId] = credential }

  override suspend fun remove(environmentId: EnvironmentId) {
    synchronizedAccess { values.remove(environmentId) }
  }

  private val lock = kotlinx.coroutines.sync.Mutex()

  private suspend fun <T> synchronizedAccess(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}
