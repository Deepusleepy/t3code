package dev.deepu.fast.app.data

import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.WireFault
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Every secret in one sealed file, decrypted once and then served from memory. A read that fails
 * for a transient reason throws and keeps the file. A file that can never be opened again is
 * discarded with its key and reported to [onDiscard]; its hosts then need pairing again.
 */
class SealedSecretVault(
  private val fileProvider: () -> File,
  private val sealer: SecretSealer,
  private val onDiscard: (UnusableSecrets) -> Unit,
) : SecretVault {
  constructor(file: File, sealer: SecretSealer, onDiscard: (UnusableSecrets) -> Unit) : this({ file }, sealer, onDiscard)

  private val file: File by lazy(LazyThreadSafetyMode.PUBLICATION, fileProvider)
  private val lock = Mutex()
  private var cache: Map<String, String>? = null

  override val files: List<String>
    get() = listOf(file.path, temp().path)

  override suspend fun warm() {
    lock.withLock { all() }
  }

  override suspend fun read(ref: CredentialRef): String? = lock.withLock { all()[ref.key] }

  override suspend fun write(ref: CredentialRef, secret: String) =
    lock.withLock {
      val current = all()
      if (current[ref.key] == secret) return@withLock
      persist(current + (ref.key to secret))
    }

  override suspend fun delete(ref: CredentialRef) =
    lock.withLock {
      val current = all()
      if (ref.key in current) persist(current - ref.key)
    }

  override suspend fun clear() =
    lock.withLock {
      withContext(Dispatchers.IO) {
        deleteFile(temp())
        deleteFile(file)
        cache = emptyMap()
        sealer.discardKey()
      }
    }

  private suspend fun all(): Map<String, String> = cache ?: withContext(Dispatchers.IO) { load() }.also { cache = it }

  private fun load(): Map<String, String> {
    if (!file.exists()) return emptyMap()
    val sealed = file.readBytes()
    return try {
      decode(sealer.open(sealed))
    } catch (unusable: UnusableSecrets) {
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

  private fun decode(plain: ByteArray): Map<String, String> =
    try {
      JsonWriter.decodeStringMap(plain.decodeToString())
    } catch (unreadable: WireFault) {
      throw UnusableSecrets(unreadable)
    } catch (unreadable: IllegalArgumentException) {
      throw UnusableSecrets(unreadable)
    }

  /** Runs to its end once begun, so the file never holds a secret that [cache] does not know of. */
  private suspend fun persist(next: Map<String, String>) =
    withContext(NonCancellable) {
      withContext(Dispatchers.IO) {
        val sealed = sealer.seal(JsonWriter.encodeStringMap(next).encodeToByteArray())
        val temp = temp()
        FileOutputStream(temp).use {
          it.write(sealed)
          it.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("Could not replace ${file.name}")
      }
      cache = next
    }

  private fun temp() = File(file.parentFile, file.name + ".tmp")

  private fun deleteFile(target: File) {
    if (target.exists() && !target.delete()) throw IOException("Could not delete ${target.name}")
  }
}
