package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import java.util.concurrent.ConcurrentHashMap

class InMemoryVault : SecretVault {
  private val secrets = ConcurrentHashMap<String, String>()

  override val files: List<String> = emptyList()

  override suspend fun warm() = Unit

  override suspend fun read(ref: CredentialRef): String? = secrets[ref.key]

  override suspend fun write(ref: CredentialRef, secret: String) {
    secrets[ref.key] = secret
  }

  override suspend fun delete(ref: CredentialRef) {
    secrets.remove(ref.key)
  }

  override suspend fun clear() = secrets.clear()
}
