package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.net.Blobs
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

class StoragePaths(val user: String, val cache: String) {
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
  val user: UserStore,
  val cache: CacheStore,
  val cacheEvents: CacheEventStream,
  abandoned: List<CredentialRef>,
  startupOperations: Map<EnvironmentId, List<StoredOperation>>,
  startupFacts: Map<EnvironmentId, String>,
  startupConfigCaches: Map<EnvironmentId, String>,
  startupLaunchDrafts: List<StoredLaunchDraft>,
  startupLaunchLast: StoredLaunchLast?,
  startupThreadActions: List<Blob>,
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
      val cache =
        try {
          if (startup.cacheStale) {
            openedCache.close()
            files.delete(paths.cache)
            user.cacheStale.lower()
            CacheStore.open(driver, paths.cache, files::delete, dispatchers.cacheReader, dispatchers.cacheWriter, scope, events, startup.floors, user.cacheStale, budget)
          } else {
            CacheStore.attach(driver, paths.cache, openedCache, dispatchers.cacheWriter, scope, events, startup.floors, user.cacheStale, budget)
          }
        } catch (failure: Throwable) {
          runCatching { openedCache.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          runCatching { user.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          throw failure
        }
      return Storage(driver, paths, files, vault, newCredentialKey, user, cache, events, startup.staged, startup.operations, startup.facts, startup.configCaches, startup.launchDrafts, startup.launchLast, startup.threadActions)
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
     * Removes everything this app stored, without opening either database: for a
     * start that could not open its stores, or a reset that stopped part way. Throws when anything
     * is left; running it again continues.
     */
    suspend fun wipe(driver: SQLiteDriver, paths: StoragePaths, files: DatabaseFiles, exists: (String) -> Boolean, vault: SecretVault, blobs: Blobs, onError: (Throwable) -> Unit) {
      try {
        markResetStarted(driver, paths.resetStarted)
      } catch (failure: Exception) {
        onError(failure)
      }
      vault.clear()
      requireGone(vault.files, exists)
      files.delete(paths.cache)
      requireGone(databaseFiles(paths.cache), exists)
      files.delete(paths.user)
      requireGone(databaseFiles(paths.user), exists)
      check(blobs.clear()) { "reset left image files" }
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
  private val forgottenRows = HashMap<EnvironmentId, ForgottenRows>()
  private val staging = AtomicReference<Set<CredentialRef>>(emptySet())
  private val leases = AtomicReference<List<GrantLease>>(emptyList())
  private val abandoned = AtomicReference(abandoned)
  private val startupOperations = AtomicReference(startupOperations)
  private val startupFacts = AtomicReference(startupFacts)
  private val startupConfigCaches = AtomicReference(startupConfigCaches)
  private val startupThreadActions = AtomicReference(startupThreadActions)

  /** Revisions for every cache change of this process. */
  val cacheRevisions = CacheRevisions()

  internal fun takeOperationsReadAtOpen(): Map<EnvironmentId, List<StoredOperation>> = startupOperations.exchange(emptyMap())

  internal fun takeFactsReadAtOpen(): Map<EnvironmentId, String> = startupFacts.exchange(emptyMap())

  internal fun takeConfigCachesReadAtOpen(): Map<EnvironmentId, String> = startupConfigCaches.exchange(emptyMap())

  /** The launch drafts as user.db held them at open. */
  internal val launchDraftsAtOpen: List<StoredLaunchDraft> = startupLaunchDrafts

  /** Where the last new thread was made as user.db held it at open, until that host is forgotten. */
  @Volatile internal var launchLastAtOpen: StoredLaunchLast? = startupLaunchLast
    private set

  internal fun takeThreadActionsReadAtOpen(): List<Blob> = startupThreadActions.exchange(emptyList())

  /**
   * Deletes the secrets that processes before this one staged and never committed, as listed at
   * open. It takes no lifecycle lock, so a slow vault holds up nothing, and it never touches a secret
   * staged since open, by a pairing still running.
   */
  suspend fun releaseAbandoned() {
    for (ref in abandoned.exchange(emptyList())) release(ref)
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
   * crash abandoned are all cleaned up after the switch commits. It keeps the host's other addresses that
   * a sign-in at [origin] may use.
   */
  suspend fun register(env: EnvironmentId, label: String, origin: String, descriptor: String, secret: String, nowMs: Long): Registration {
    val ref = reserve()
    try {
      store(ref, secret)
      return register(env, label, origin, descriptor, nowMs, ref)
    } finally {
      unstage(ref)
    }
  }

  /** A key for a secret no registration names yet. It is on disk first, so whatever is stored under it is found and deleted if the process ends. Ends in [register] or [unstage]. */
  internal suspend fun reserve(): CredentialRef {
    val ref = CredentialRef(newCredentialKey())
    changeStaging { it + ref }
    try {
      withContext(NonCancellable) { user.stageCredential(ref) }
    } catch (failure: Exception) {
      changeStaging { it - ref }
      throw failure
    }
    return ref
  }

  /** Stores [secret] under a key from [reserve]. It takes no lifecycle lock, so a slow vault holds up nothing. */
  internal suspend fun store(ref: CredentialRef, secret: String) = vault.write(ref, secret)

  /** Deletes what is stored under a key from [reserve], unless a registration took it. */
  internal suspend fun unstage(ref: CredentialRef) {
    if (ref !in staging.load()) return
    changeStaging { it - ref }
    withContext(NonCancellable) { release(ref) }
  }

  /** [staged] becomes the secret of [env]. */
  internal suspend fun register(env: EnvironmentId, label: String, origin: String, descriptor: String, nowMs: Long, staged: CredentialRef): Registration =
    lifecycle.withLock {
      try {
        revoke(env)
        val registration = user.commitRegistration(env, label, origin, descriptor, staged, nowMs)
        cache.retire(env, registration.owner.gen)
        registration
      } finally {
        changeStaging { it - staged }
        releaseOrphans()
      }
    }

  private inline fun changeStaging(change: (Set<CredentialRef>) -> Set<CredentialRef>) {
    while (true) {
      val now = staging.load()
      if (staging.compareAndSet(now, change(now))) return
    }
  }

  /**
   * Forgets one host in one commit: its registration, drafts, outbox and images. [launches] replace the launch drafts that
   * were on the host. Its cache rows read as gone from then on. Throws only when nothing was forgotten. What it left on disk goes
   * with [clearForgotten].
   */
  suspend fun forgetHost(env: EnvironmentId, launches: List<StoredLaunchDraft> = emptyList(), fetched: ((Registration) -> String)? = null) =
    lifecycle.withLock {
      revoke(env)
      val belowGen = user.forget(env, launches, fetched)
      if (launchLastAtOpen?.environment == env.value) launchLastAtOpen = null
      forgottenRows[env] = ForgottenRows(belowGen, cache.retire(env, belowGen))
    }

  private class ForgottenRows(val belowGen: Long, val gone: Deferred<Unit>)

  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun releaseForgottenRows() {
    for ((env, rows) in forgottenRows.toList()) {
      val gone = if (rows.gone.isCompleted && rows.gone.getCompletionExceptionOrNull() != null) cache.retire(env, rows.belowGen) else rows.gone
      forgottenRows[env] = ForgottenRows(rows.belowGen, gone)
      gone.await()
      forgottenRows.remove(env)
    }
  }

  /**
   * Deletes the secrets, cache rows and image files forgotten hosts left on disk. True once none is left. What cannot be
   * deleted is reported to [onError], stays listed, and goes with a later call or the next start. A paired host loses nothing.
   */
  suspend fun clearForgotten(blobs: Blobs, onError: (Throwable) -> Unit): Boolean =
    lifecycle.withLock {
      val steps = listOf<suspend () -> Unit>({ releaseOrphans() }, { releaseForgottenRows() }, { deleteForgottenFiles(blobs) })
      steps.map { step ->
        try {
          step()
          true
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onError(failure)
          false
        }
      }.all { it }
    }

  /** Deletes the image files forgotten hosts left. Throws when one stays; it is still listed for the next try. */
  suspend fun releaseForgottenFiles(blobs: Blobs) = lifecycle.withLock { deleteForgottenFiles(blobs) }

  private suspend fun deleteForgottenFiles(blobs: Blobs) {
    var left = 0
    for (files in user.forgottenFiles()) {
      if (if (files.fetched) blobs.purge(files.name) else blobs.delete(files.name)) user.filesGone(files) else left++
    }
    check(left == 0) { "forget left $left image files" }
  }

  /**
   * Closes the storage, then removes what [wipe] removes, the same way: the reset is marked started
   * first ([resetUnfinished]), and the mark goes only once everything else is proven gone. A mark that cannot be written is reported
   * to [onError] and never stops the erase. Throws when anything is left; [wipe] continues.
   */
  suspend fun fullReset(exists: (String) -> Boolean, blobs: Blobs, onError: (Throwable) -> Unit) =
    lifecycle.withLock {
      try {
        cache.close()
      } finally {
        user.close()
      }
      wipe(driver, paths, files, exists, vault, blobs, onError)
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
    for (ref in user.stagedRefs()) if (ref !in staging.load()) release(ref)
  }

  private suspend fun release(ref: CredentialRef) {
    vault.delete(ref)
    user.unstage(ref)
  }
}
