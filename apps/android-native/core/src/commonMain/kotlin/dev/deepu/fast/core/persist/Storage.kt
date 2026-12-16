package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.auth.Credential
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The platform's encrypted secret storage, addressed by the references user.db keeps. */
interface SecretVault {
  /** Decrypts the vault once, so later reads are cheap. The first launch's start never waits for it. */
  suspend fun warm()

  /** The secret written under [ref], or null when there is none or it can no longer be read. */
  suspend fun read(ref: CredentialRef): String?

  suspend fun write(ref: CredentialRef, secret: String)

  suspend fun delete(ref: CredentialRef)

  /** Deletes every secret and whatever key protects them. */
  suspend fun clear()

  /** Every file that holds the secrets, so a reset can prove each one is gone. */
  val files: List<String>
}

/** The credentials the old app kept, read once by the import and removed only by a full reset. */
interface LegacySecrets {
  /** The old credential for [environment], validated against it and [origin]. Null when there is none or it does not match. Throws when it cannot be read right now. */
  suspend fun read(environment: EnvironmentId, origin: String): Credential?

  /** Removes the old file and key. Called by a full reset only. */
  suspend fun discard()

  /** Every file that holds the old credentials, so a reset can prove each one is gone. */
  val files: List<String>
}

class StoragePaths(val user: String, val cache: String, val legacy: String) {
  /** Exists from the moment a reset starts until it has proven everything else gone. It sits outside both databases, so no failure to open or erase them can hide it. */
  val resetStarted = "$user.reset-started"
}

/** Removes a database file together with its WAL, shared-memory and rollback journal files. */
fun interface DatabaseFiles {
  fun delete(path: String)
}

class StorageDispatchers(val user: CoroutineDispatcher, val cacheReader: CoroutineDispatcher, val cacheWriter: CoroutineDispatcher)

/**
 * A hold on one grant by whatever sends through it. [isCurrent] turns false for good when the hold
 * is released, or the moment the environment is paired again or forgotten, before the new
 * registration exists; what was given to [onRevoked] has then finished, even if the caller that
 * revoked it was cancelled. A write that can cause a send or changes a draft checks [isCurrent] in
 * its transaction. A write that only settles or downgrades an operation already sent needs only the
 * grant's registration, so a stopping engine still settles what the host answered.
 */
@OptIn(ExperimentalAtomicApi::class)
class GrantLease internal constructor(val owner: Owner, current: Boolean, private val released: (GrantLease) -> Unit) {
  private val current = AtomicBoolean(current)
  private val stop = AtomicReference<(suspend () -> Unit)?>(null)

  val isCurrent: Boolean
    get() = current.load()

  /** [stop] ends everything that sends through the grant. It runs once: when the grant is revoked, or at once when it already was. */
  suspend fun onRevoked(stop: suspend () -> Unit) {
    this.stop.store(stop)
    if (!isCurrent) this.stop.exchange(null)?.let { withContext(NonCancellable) { it() } }
  }

  fun release() {
    current.store(false)
    released(this)
  }

  internal suspend fun revoke() {
    current.store(false)
    stop.exchange(null)?.let { withContext(NonCancellable) { it() } }
  }
}

/**
 * Owns user.db and cache.db and every operation that spans them or the secret vault. Lifecycle
 * operations are serialized. Pairing a host again, or forgetting it, first stops whoever holds its
 * old grant. Callers stop the engines that write here before a reset; a store used after it closed
 * throws.
 */
@OptIn(ExperimentalAtomicApi::class)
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
  abandoned: List<CredentialRef>,
  legacyAtOpen: LegacyMarker?,
  startupOperations: Map<EnvironmentId, List<StoredOperation>>,
) {
  companion object {
    /**
     * Opens user.db and the cache reader, and lists the secrets an earlier process staged and never
     * committed. [releaseAbandoned] deletes them later, off the start's critical path.
     */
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
      val (user, startup, openedCache) =
        supervisorScope {
          val cacheTask = async { CacheStore.openRaw(driver, paths.cache, files::delete, dispatchers.cacheReader) }
          val (user, startup) =
            try {
              UserStore.open(driver, paths.user, dispatchers.user)
            } catch (failure: Throwable) {
              closeQuietly(failure) { cacheTask.await().close() }
              throw failure
            }
          val cache =
            try {
              cacheTask.await()
            } catch (failure: Throwable) {
              closeQuietly(failure) { user.close() }
              throw failure
            }
          Triple(user, startup, cache)
        }
      val cacheAfter: suspend (Boolean, GrantFloors) -> CacheStore = { stale, floors ->
        if (stale) {
          files.delete(paths.cache)
          user.cacheStale.lower()
        }
        CacheStore.open(driver, paths.cache, files::delete, dispatchers.cacheReader, dispatchers.cacheWriter, scope, events, floors, user.cacheStale, budget)
      }
      val reopenCache = suspend { cacheAfter(user.cacheIsStale(), user.grantFloors()) }
      val cache =
        try {
          if (startup.cacheStale) {
            openedCache.close()
            cacheAfter(true, startup.floors)
          } else {
            CacheStore.attach(driver, paths.cache, openedCache, dispatchers.cacheWriter, scope, events, startup.floors, user.cacheStale, budget)
          }
        } catch (failure: Throwable) {
          runCatching { openedCache.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          runCatching { user.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          throw failure
        }
      return Storage(driver, paths, files, vault, newCredentialKey, reopenCache, user, cache, events, startup.staged, startup.legacy, startup.operations)
    }

    private suspend fun closeQuietly(failure: Throwable, close: suspend () -> Unit) {
      try {
        withContext(NonCancellable) { close() }
      } catch (closing: Throwable) {
        failure.addSuppressed(closing)
      }
    }

    /** A reset started and never proved everything gone. Checked before anything is opened, so the next start finishes it with [wipe]. */
    fun resetUnfinished(paths: StoragePaths, exists: (String) -> Boolean): Boolean = exists(paths.resetStarted)

    /**
     * Removes everything this app and the old one stored, without opening either database: for a
     * start that could not open its stores, or a reset that stopped part way. Throws when anything
     * is left; running it again continues.
     */
    suspend fun wipe(driver: SQLiteDriver, paths: StoragePaths, files: DatabaseFiles, exists: (String) -> Boolean, vault: SecretVault, legacySecrets: LegacySecrets?, onError: (Throwable) -> Unit) =
      erase(driver, paths, files, exists, vault, legacySecrets, onError)

    private suspend fun erase(driver: SQLiteDriver, paths: StoragePaths, files: DatabaseFiles, exists: (String) -> Boolean, vault: SecretVault, legacySecrets: LegacySecrets?, onError: (Throwable) -> Unit) {
      try {
        markResetStarted(driver, paths.resetStarted)
      } catch (failure: Exception) {
        onError(failure)
      }
      files.delete(paths.legacy)
      requireGone(databaseFiles(paths.legacy), exists)
      legacySecrets?.discard()
      requireGone(legacySecrets?.files.orEmpty(), exists)
      vault.clear()
      requireGone(vault.files, exists)
      files.delete(paths.cache)
      requireGone(databaseFiles(paths.cache), exists)
      files.delete(paths.user)
      requireGone(databaseFiles(paths.user), exists)
      files.delete(paths.resetStarted)
      requireGone(databaseFiles(paths.resetStarted), exists)
    }

    private fun markResetStarted(driver: SQLiteDriver, path: String) = driver.open(path).use { it.execSQL("PRAGMA user_version = 1") }

    private val DATABASE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")

    private fun databaseFiles(path: String) = DATABASE_SUFFIXES.map { path + it }

    private fun requireGone(paths: List<String>, exists: (String) -> Boolean) {
      val left = paths.filter(exists)
      check(left.isEmpty()) { "reset left $left" }
    }
  }

  private val lifecycle = Mutex()
  private val leases = AtomicReference<List<GrantLease>>(emptyList())
  private val abandoned = AtomicReference(abandoned)
  private val startupOperations = AtomicReference(startupOperations)
  private var legacyAtOpen: LegacyMarker? = legacyAtOpen
  private var legacyRead = true

  /** Revisions for every cache change of this process. They outlive a cache that is thrown away and reopened. */
  val cacheRevisions = CacheRevisions()

  var cache: CacheStore = cache
    private set

  internal fun takeOperationsReadAtOpen(): Map<EnvironmentId, List<StoredOperation>> = startupOperations.exchange(emptyMap())

  /** Carries the old app's hosts, credentials and unsent commands over once (see [LegacyImport]). */
  suspend fun importLegacy(exists: (String) -> Boolean, secrets: LegacySecrets?): LegacyImportResult =
    lifecycle.withLock {
      val marker = if (legacyRead) legacyAtOpen else user.legacyMarker()
      legacyRead = false
      legacyAtOpen = null
      LegacyImport(driver, paths.legacy, exists).run(user, vault, secrets, newCredentialKey, marker)
    }

  /** The old database could not be read: the notice that says so stops showing. */
  suspend fun acknowledgeLegacyUnreadable() = lifecycle.withLock { user.acknowledgeLegacyUnreadable() }

  /**
   * Deletes the secrets that processes before this one staged and never committed, as listed at
   * open. It takes no lifecycle lock, so a slow vault holds up nothing, and it never touches a secret
   * staged since open, by an import or a pairing still running.
   */
  suspend fun releaseAbandoned() {
    for (ref in abandoned.exchange(emptyList())) {
      vault.delete(ref)
      user.unstage(ref)
    }
  }

  /**
   * Takes [owner]'s grant for an engine about to send through it. A grant the environment no longer
   * has is handed out already revoked.
   */
  suspend fun hold(owner: Owner): GrantLease =
    lifecycle.withLock {
      val lease = GrantLease(owner, user.registration(owner.env)?.owner == owner, ::drop)
      while (true) {
        val held = leases.load()
        if (leases.compareAndSet(held, held + lease)) break
      }
      lease
    }

  /**
   * Pairs a host, or re-pairs it under a new generation. Whoever holds the old grant is stopped
   * first, so two generations of one environment never send side by side; it must not be called
   * from work that the stop waits for. The new secret is staged under its own key before the
   * registration points at it; the old secret, the old generation's cache and any staged key a
   * crash abandoned are all cleaned up after the switch commits.
   */
  suspend fun register(env: EnvironmentId, label: String, origin: String, descriptor: String, secret: String, nowMs: Long): Registration =
    lifecycle.withLock {
      revoke(env)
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
      revoke(env)
      val cleared = cache.retire(env, belowGen = user.forget(env))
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
   * Closes the storage, then removes what [wipe] removes, the same way: the reset is marked started
   * first ([resetUnfinished]); the old app's data is proven gone before user data is touched, so a
   * process killed part way never starts empty with the old data still there to import; and the
   * mark goes only once everything else is proven gone. A mark that cannot be written is reported
   * to [onError] and never stops the erase. Throws when anything is left; [wipe] continues.
   */
  suspend fun fullReset(exists: (String) -> Boolean, legacySecrets: LegacySecrets?, onError: (Throwable) -> Unit) =
    lifecycle.withLock {
      try {
        cache.close()
      } finally {
        user.close()
      }
      erase(driver, paths, files, exists, vault, legacySecrets, onError)
    }

  suspend fun close() =
    lifecycle.withLock {
      cache.close()
      user.close()
    }

  private suspend fun revoke(env: EnvironmentId) {
    for (lease in leases.load()) {
      if (lease.owner.env != env) continue
      drop(lease)
      lease.revoke()
    }
  }

  private fun drop(lease: GrantLease) {
    while (true) {
      val held = leases.load()
      if (lease !in held || leases.compareAndSet(held, held - lease)) return
    }
  }

  private suspend fun releaseOrphans() {
    for (ref in user.stagedRefs()) {
      vault.delete(ref)
      user.unstage(ref)
    }
  }
}
