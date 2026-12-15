package dev.deepu.fast.app.data

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.CredentialStore
import dev.deepu.fast.core.net.WireJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer

class UnusableCredentials(cause: Throwable) : Exception(cause)

interface CredentialSealer {
  fun seal(plain: ByteArray): ByteArray

  /** Throws [UnusableCredentials] only when the sealed bytes can never be opened again. */
  fun open(sealed: ByteArray): ByteArray

  fun discardKey()
}

class SealedCredentialStore(
  private val file: File,
  private val sealer: CredentialSealer,
  private val onDiscard: (UnusableCredentials) -> Unit,
) : CredentialStore {
  private val lock = Mutex()
  private var cache: Map<EnvironmentId, Credential>? = null

  override suspend fun load(environmentId: EnvironmentId): Credential? = lock.withLock { all()[environmentId] }

  override suspend fun save(credential: Credential) = lock.withLock { write(all() + (credential.environmentId to credential)) }

  override suspend fun remove(environmentId: EnvironmentId) = lock.withLock {
    val current = all()
    if (environmentId in current) write(current - environmentId)
  }

  private suspend fun all(): Map<EnvironmentId, Credential> = cache ?: withContext(Dispatchers.IO) { read() }.also { cache = it }

  private fun read(): Map<EnvironmentId, Credential> {
    if (!file.exists()) return emptyMap()
    val sealed = file.readBytes()
    return try {
      decode(sealer.open(sealed))
    } catch (unusable: UnusableCredentials) {
      file.delete()
      try {
        sealer.discardKey()
      } catch (keyFailure: Exception) {
        unusable.addSuppressed(keyFailure)
      }
      onDiscard(unusable)
      emptyMap()
    }
  }

  private fun decode(plain: ByteArray): Map<EnvironmentId, Credential> =
    try {
      WireJson.decodeFromString(serializer, plain.decodeToString()).associateBy { it.environmentId }
    } catch (unreadable: IllegalArgumentException) {
      throw UnusableCredentials(unreadable)
    }

  private suspend fun write(next: Map<EnvironmentId, Credential>) {
    withContext(Dispatchers.IO) {
      val sealed = sealer.seal(WireJson.encodeToString(serializer, next.values.toList()).encodeToByteArray())
      val temp = File(file.parentFile, file.name + ".tmp")
      temp.writeBytes(sealed)
      check(temp.renameTo(file)) { "Could not replace ${file.name}" }
    }
    cache = next
  }

  private companion object {
    val serializer = ListSerializer(Credential.serializer())
  }
}
