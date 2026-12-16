package dev.deepu.fast.app.data

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.persist.LegacySecrets
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer

/**
 * The old app's sealed credential file, read for the import. Whatever it finds, it never changes
 * the file or its key: a file that can never be opened again reads as holding no credentials. Only
 * [discard] removes them.
 */
class LegacyCredentials(
  private val file: File,
  private val sealer: SecretSealer,
  private val now: () -> Long = System::currentTimeMillis,
) : LegacySecrets {
  private val lock = Mutex()
  private var cache: Map<EnvironmentId, Credential>? = null

  override val files: List<String>
    get() = listOf(file.path)

  override suspend fun read(environment: EnvironmentId, origin: String): Credential? {
    val credential = lock.withLock { all()[environment] } ?: return null
    val expected = Origin.parse(origin) ?: return null
    return credential.takeIf {
      it.binding == TokenBinding.Bearer && !it.isExpired(now()) && Origin.parse(it.origin) == expected
    }
  }

  override suspend fun discard() =
    lock.withLock {
      withContext(Dispatchers.IO) {
        if (file.exists() && !file.delete()) throw IOException("Could not delete ${file.name}")
        cache = emptyMap()
        sealer.discardKey()
      }
    }

  private suspend fun all(): Map<EnvironmentId, Credential> = cache ?: withContext(Dispatchers.IO) { load() }.also { cache = it }

  private fun load(): Map<EnvironmentId, Credential> {
    if (!file.exists()) return emptyMap()
    return try {
      WireJson.decodeFromString(serializer, sealer.open(file.readBytes()).decodeToString()).associateBy { it.environmentId }
    } catch (unusable: UnusableSecrets) {
      emptyMap()
    } catch (unreadable: IllegalArgumentException) {
      emptyMap()
    }
  }

  private companion object {
    val serializer = ListSerializer(Credential.serializer())
  }
}
