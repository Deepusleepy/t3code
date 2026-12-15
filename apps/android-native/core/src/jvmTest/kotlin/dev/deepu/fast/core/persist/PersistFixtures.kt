package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/** Counts what reaches SQLite: connections opened per file, and write statements run. */
class CountingDriver(private val delegate: SQLiteDriver = BundledSQLiteDriver()) : SQLiteDriver {
  val opens = HashMap<String, Int>()
  var writes = 0
  private val writeVerbs = listOf("INSERT", "UPDATE", "DELETE", "REPLACE")

  override fun open(fileName: String): SQLiteConnection {
    synchronized(this) { opens[File(fileName).name] = (opens[File(fileName).name] ?: 0) + 1 }
    val connection = delegate.open(fileName)
    return object : SQLiteConnection by connection {
      override fun prepare(sql: String): SQLiteStatement {
        val statement = connection.prepare(sql)
        val isWrite = writeVerbs.any { sql.trimStart().startsWith(it, ignoreCase = true) }
        if (!isWrite) return statement
        return object : SQLiteStatement by statement {
          private var counted = false

          override fun step(): Boolean {
            if (!counted) synchronized(this@CountingDriver) { writes++ }
            counted = true
            return statement.step()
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

object JvmDatabaseFiles : DatabaseFiles {
  override fun delete(path: String) {
    for (suffix in listOf("", "-wal", "-shm", "-journal")) File(path + suffix).delete()
  }
}

class MemoryVault : SecretVault {
  val secrets = LinkedHashMap<CredentialRef, String>()
  val deleted = ArrayList<CredentialRef>()

  override suspend fun write(ref: CredentialRef, secret: String) {
    secrets[ref] = secret
  }

  override suspend fun delete(ref: CredentialRef) {
    secrets.remove(ref)
    deleted += ref
  }
}

class TempStorage {
  val dir: File = Files.createTempDirectory("fast-persist").toFile().also { it.deleteOnExit() }
  val paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path, File(dir, "fast.db").path)
  private var keys = 0

  suspend fun open(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    vault: SecretVault = MemoryVault(),
    driver: SQLiteDriver = BundledSQLiteDriver(),
    budget: CacheBudget = CacheBudget(),
    events: MutableList<CacheEvent> = ArrayList(),
  ): Storage =
    Storage.open(driver, paths, JvmDatabaseFiles, vault, StorageDispatchers(dispatcher, dispatcher, dispatcher), scope, { "cred-${++keys}" }, budget) { synchronized(events) { events += it } }
}

suspend fun Storage.pair(env: String, secret: String = "secret-$env", nowMs: Long = 1_000): Registration =
  register(EnvironmentId(env), "Host $env", "https://$env.example", "{}", secret, nowMs)
