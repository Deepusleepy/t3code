package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The platform's encrypted secret storage, addressed by the references user.db keeps. */
interface SecretVault {
  suspend fun write(ref: CredentialRef, secret: String)

  suspend fun delete(ref: CredentialRef)
}

class StoragePaths(val user: String, val cache: String, val legacy: String)

/** Removes a database file together with its WAL, shared-memory and rollback journal files. */
fun interface DatabaseFiles {
  fun delete(path: String)
}

class StorageDispatchers(val user: CoroutineDispatcher, val cacheReader: CoroutineDispatcher, val cacheWriter: CoroutineDispatcher)

/**
 * Owns user.db and cache.db and every operation that spans them or the secret vault. Lifecycle
 * operations are serialized. Callers stop the engines that write here before a reset; a store used
 * after it closed throws.
 */
class Storage
private constructor(
  private val driver: SQLiteDriver,
  private val paths: StoragePaths,
  private val files: DatabaseFiles,
  private val vault: SecretVault,
  private val newCredentialKey: () -> String,
  private val openCache: suspend () -> CacheStore,
  val user: UserStore,
  cache: CacheStore,
  val cacheEvents: CacheEventStream,
) {
  companion object {
    /** Opens user.db and the cache reader, then deletes secrets a crash left without a registration. */
    suspend fun open(
      driver: SQLiteDriver,
      paths: StoragePaths,
      files: DatabaseFiles,
      vault: SecretVault,
      dispatchers: StorageDispatchers,
      scope: CoroutineScope,
      newCredentialKey: () -> String,
      budget: CacheBudget = CacheBudget(),
    ): Storage {
      val events = CacheEventStream(budget.maxUnreadEvents)
      val user = UserStore.open(driver, paths.user, dispatchers.user)
      val openCache = suspend {
        if (user.cacheIsStale()) {
          files.delete(paths.cache)
          user.cacheStale.lower()
        }
        CacheStore.open(driver, paths.cache, files::delete, dispatchers.cacheReader, dispatchers.cacheWriter, scope, events, user.grantFloors(), user.cacheStale, budget)
      }
      val cache =
        try {
          openCache()
        } catch (failure: Throwable) {
          runCatching { user.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          throw failure
        }
      val storage = Storage(driver, paths, files, vault, newCredentialKey, openCache, user, cache, events)
      storage.lifecycle.withLock { storage.releaseOrphans() }
      return storage
    }
  }

  private val lifecycle = Mutex()

  /** Revisions for every cache change of this process. They outlive a cache that is thrown away and reopened. */
  val cacheRevisions = CacheRevisions()

  var cache: CacheStore = cache
    private set

  suspend fun importLegacy(exists: (String) -> Boolean): LegacyImportResult = lifecycle.withLock { LegacyImport(driver, paths.legacy, exists).run(user) }

  /**
   * Pairs a host, or re-pairs it under a new generation. The new secret is staged under its own
   * key before the registration points at it; the old secret, the old generation's cache and any
   * staged key a crash abandoned are all cleaned up after the switch commits.
   */
  suspend fun register(env: EnvironmentId, label: String, origin: String, descriptor: String, secret: String, nowMs: Long): Registration =
    lifecycle.withLock {
      val ref = CredentialRef(newCredentialKey())
      user.stageCredential(ref)
      vault.write(ref, secret)
      val registration = user.commitRegistration(env, label, origin, descriptor, ref, nowMs)
      cache.retire(env, registration.owner.gen)
      releaseOrphans()
      registration
    }

  /**
   * Forgets one host: its registration, drafts, outbox, cache and secret. Throws when its cache rows
   * could not be deleted; they already read as gone and are deleted with the next write or at the
   * next open, and calling this again retries at once.
   */
  suspend fun forgetHost(env: EnvironmentId) =
    lifecycle.withLock {
      val cleared = cache.retire(env, user.forget(env))
      releaseOrphans()
      cleared.await()
    }

  /** Throws the cache away and starts an empty one. User data is untouched. */
  suspend fun repairCache() =
    lifecycle.withLock {
      cache.close()
      files.delete(paths.cache)
      cache = openCache()
    }

  /**
   * Deletes every secret, the old app's database (so the next start has nothing to import again),
   * then both databases. The storage is closed afterwards.
   */
  suspend fun fullReset() =
    lifecycle.withLock {
      val refs = user.registrations().map { it.credential } + user.orphanedCredentials()
      for (ref in refs) vault.delete(ref)
      cache.close()
      user.close()
      files.delete(paths.legacy)
      files.delete(paths.cache)
      files.delete(paths.user)
    }

  suspend fun close() =
    lifecycle.withLock {
      cache.close()
      user.close()
    }

  private suspend fun releaseOrphans() {
    for (ref in user.orphanedCredentials()) {
      vault.delete(ref)
      user.releaseCredential(ref)
    }
  }
}
