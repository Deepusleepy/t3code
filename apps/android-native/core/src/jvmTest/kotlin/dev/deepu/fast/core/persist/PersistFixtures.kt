package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.auth.Credential
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

class CountingDriver(private val delegate: SQLiteDriver = BundledSQLiteDriver()) : SQLiteDriver {
  val opens = HashMap<String, Int>()
  val closes = HashMap<String, Int>()
  var writes = 0

  var statements = 0
  val commits = HashMap<String, Int>()
  var failNextWrite: Throwable? = null

  /** Every statement stepped, in order, as the file it ran on and its SQL. */
  val stepped = ArrayList<Pair<String, String>>()

  /** Called on the writing thread right after a transaction commits, with the file and the writes it held. */
  var afterCommit: ((file: String, writes: List<String>) -> Unit)? = null

  /** The failure the next statement whose SQL it matches throws instead of running. Cleared once used. */
  var failStatement: ((sql: String) -> Throwable?)? = null
  private val writeVerbs = listOf("INSERT", "UPDATE", "DELETE", "REPLACE")

  override fun open(fileName: String): SQLiteConnection {
    val name = File(fileName).name
    synchronized(this) { opens[name] = (opens[name] ?: 0) + 1 }
    val connection = delegate.open(fileName)
    var inTransaction = false
    val pending = ArrayList<String>()
    return object : SQLiteConnection by connection {
      override fun close() {
        synchronized(this@CountingDriver) { closes[name] = (closes[name] ?: 0) + 1 }
        connection.close()
      }

      override fun prepare(sql: String): SQLiteStatement {
        val statement = connection.prepare(sql)
        val verb = sql.trimStart().substringBefore(' ').uppercase()
        val isWrite = writeVerbs.any { verb == it }
        return object : SQLiteStatement by statement {
          private var counted = false

          override fun step(): Boolean {
            if (!counted) {
              counted = true
              synchronized(this@CountingDriver) {
                failStatement?.invoke(sql)?.let {
                  failStatement = null
                  counted = false
                  throw it
                }
                statements++
                stepped += name to sql
                when {
                  verb == "BEGIN" -> {
                    inTransaction = true
                    pending.clear()
                  }
                  verb == "COMMIT" || verb == "ROLLBACK" -> {
                    if (verb == "COMMIT") commits[name] = (commits[name] ?: 0) + 1
                    inTransaction = false
                  }
                  isWrite -> {
                    failNextWrite?.let { failNextWrite = null; throw it }
                    writes++
                    pending += sql
                    if (!inTransaction) commits[name] = (commits[name] ?: 0) + 1
                  }
                }
              }
            }
            val row = statement.step()
            if (verb == "COMMIT") afterCommit?.invoke(name, pending.toList())
            return row
          }

          override fun reset() {
            counted = false
            statement.reset()
          }
        }
      }
    }
  }
}

fun withConnection(path: String, block: (SQLiteConnection) -> Unit) {
  val connection = BundledSQLiteDriver().open(path)
  try {
    block(connection)
  } finally {
    connection.close()
  }
}

object JvmDatabaseFiles : DatabaseFiles {
  override fun delete(path: String) {
    for (suffix in listOf("", "-wal", "-shm", "-journal")) File(path + suffix).delete()
  }
}

class MemoryVault : SecretVault {
  val secrets = LinkedHashMap<CredentialRef, String>()

  /** Files this vault reports as its own and never deletes, as a vault whose clear silently left them does. */
  var keptFiles: List<String> = emptyList()
  val deleted = ArrayList<CredentialRef>()

  override val files: List<String>
    get() = keptFiles

  /** When set, a write stores its secret and then waits here, as a slow vault does. */
  var holdAfterWrite: CompletableDeferred<Unit>? = null

  /** When set, warming waits here, as a Keystore that is slow to unlock does. */
  var warming: CompletableDeferred<Unit>? = null

  /** When set, a write throws, as a Keystore that refuses does. */
  var failWrites = false

  var failReads = false

  var warmed = false

  override suspend fun warm() {
    warming?.await()
    warmed = true
  }

  override suspend fun read(ref: CredentialRef): String? {
    if (failReads) throw IllegalStateException("the keystore is locked")
    return secrets[ref]
  }

  override suspend fun write(ref: CredentialRef, secret: String) {
    if (failWrites) throw IllegalStateException("vault refused the write")
    secrets[ref] = secret
    holdAfterWrite?.await()
  }

  override suspend fun delete(ref: CredentialRef) {
    secrets.remove(ref)
    deleted += ref
  }

  /** When set, clearing throws, as a Keystore that refuses to delete its key does. */
  var failClears = false

  override suspend fun clear() {
    if (failClears) throw IllegalStateException("the keystore would not delete its key")
    deleted += secrets.keys
    secrets.clear()
  }
}

class MemoryLegacySecrets(private val credentials: Map<EnvironmentId, Credential> = emptyMap()) : LegacySecrets {
  val reads = ArrayList<EnvironmentId>()

  /** Files these secrets report as their own and never delete, as a discard that silently left them does. */
  var keptFiles: List<String> = emptyList()
  var discarded = false

  override val files: List<String>
    get() = keptFiles

  /** Environments whose read throws, as an unavailable Keystore does, until removed. */
  val failing = HashSet<EnvironmentId>()

  /** When set, every read waits here first. */
  var gate: CompletableDeferred<Unit>? = null

  override suspend fun read(environment: EnvironmentId, origin: String): Credential? {
    gate?.await()
    reads += environment
    if (environment in failing) throw IllegalStateException("keystore unavailable")
    return credentials[environment]?.takeIf { it.origin == origin }
  }

  override suspend fun discard() {
    discarded = true
  }
}

class TempStorage {
  val dir: File = Files.createTempDirectory(runRoot.toPath(), "store").toFile()
  val paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path, File(dir, "fast.db").path)
  private var keys = 0

  suspend fun open(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    vault: SecretVault = MemoryVault(),
    driver: SQLiteDriver = BundledSQLiteDriver(),
    budget: CacheBudget = CacheBudget(),
  ): Storage = Storage.open(driver, paths, JvmDatabaseFiles, vault, StorageDispatchers(dispatcher, dispatcher, dispatcher), scope, { "cred-${++keys}" }, budget)

  private companion object {
    val runRoot: File =
      Files.createTempDirectory("fast-persist").toFile().also { root -> Runtime.getRuntime().addShutdownHook(Thread { root.deleteRecursively() }) }
  }
}

class CacheEvents(private val storage: Storage) {
  private val seen = ArrayList<CacheEvent>()

  val all: List<CacheEvent>
    get() {
      while (true) seen += storage.cacheEvents.tryReceive() ?: break
      return seen
    }
}

suspend fun Storage.pair(env: String, secret: String = "secret-$env", nowMs: Long = 1_000): Registration =
  register(EnvironmentId(env), "Host $env", "https://$env.example", "{}", secret, nowMs)

/** A live hold on [owner]; the store still checks [owner] against the registration on disk. */
fun held(owner: Owner) = GrantLease(owner, true) {}
