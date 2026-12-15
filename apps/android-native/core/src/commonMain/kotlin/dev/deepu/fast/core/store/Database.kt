package dev.deepu.fast.core.store

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import dev.deepu.fast.core.commands.DISPATCH_KIND
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * One SQLite file in WAL mode with exactly two connections: the writer, touched only on
 * [writer], and the reader, touched only on [reader]. Both dispatchers are single-threaded so a
 * connection is never used from two threads at once.
 */
class Database private constructor(
  private val writeConnection: SQLiteConnection,
  private val readConnection: SQLiteConnection,
  val writer: CoroutineDispatcher,
  val reader: CoroutineDispatcher,
) {
  private val writeStatements = Statements(writeConnection)
  private val readStatements = Statements(readConnection)

  companion object {
    const val SCHEMA_VERSION = 3

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun open(
      driver: SQLiteDriver,
      path: String,
      writer: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
      reader: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    ): Database {
      val write = driver.open(path)
      try {
        write.execSQL("PRAGMA busy_timeout=$BUSY_TIMEOUT_MS")
        write.execSQL("PRAGMA journal_mode=WAL")
        write.execSQL("PRAGMA synchronous=NORMAL")
        write.execSQL("PRAGMA foreign_keys=OFF")
        write.execSQL("PRAGMA temp_store=MEMORY")
        write.execSQL("PRAGMA cache_size=-8000")
        runCatching { write.execSQL("PRAGMA mmap_size=33554432") }
        val version = write.prepare("PRAGMA user_version").use { if (it.step()) it.getLong(0) else 0L }
        if (version != SCHEMA_VERSION.toLong()) Schema.migrate(write)
        val read = driver.open(path)
        try {
          read.execSQL("PRAGMA busy_timeout=$BUSY_TIMEOUT_MS")
          read.execSQL("PRAGMA query_only=1")
          read.execSQL("PRAGMA temp_store=MEMORY")
          read.execSQL("PRAGMA cache_size=-4000")
          runCatching { read.execSQL("PRAGMA mmap_size=33554432") }
        } catch (failure: Throwable) {
          runCatching { read.close() }
          throw failure
        }
        return Database(write, read, writer, reader)
      } catch (failure: Throwable) {
        runCatching { write.close() }
        throw failure
      }
    }
  }

  suspend fun <T> write(block: WriteScope.() -> T): T = withContext(writer) { writeBlocking(block) }

  /** For callers already running on [writer]. */
  fun <T> writeBlocking(block: WriteScope.() -> T): T {
    writeConnection.execSQL("BEGIN IMMEDIATE")
    try {
      val result = WriteScope(writeStatements).block()
      writeConnection.execSQL("COMMIT")
      return result
    } catch (error: Throwable) {
      runCatching { writeConnection.execSQL("ROLLBACK") }.exceptionOrNull()?.let(error::addSuppressed)
      throw error
    }
  }

  suspend fun <T> read(block: ReadScope.() -> T): T = withContext(reader) { ReadScope(readStatements).block() }

  /** Runs multiple statements against one consistent WAL snapshot on [reader]. */
  suspend fun <T> readTransaction(block: ReadScope.() -> T): T =
    withContext(reader) {
      readConnection.execSQL("BEGIN DEFERRED")
      try {
        val result = ReadScope(readStatements).block()
        readConnection.execSQL("COMMIT")
        result
      } catch (error: Throwable) {
        runCatching { readConnection.execSQL("ROLLBACK") }.exceptionOrNull()?.let(error::addSuppressed)
        throw error
      }
    }

  /** Reads with the writer connection, for state the writer is about to mutate. Call on [writer]. */
  fun <T> readOnWriter(block: ReadScope.() -> T): T = ReadScope(writeStatements).block()

  /** Closes each connection on the dispatcher that owns it, so no statement is mid-step on another thread. */
  suspend fun close() {
    withContext(writer + NonCancellable) {
      writeStatements.close()
      writeConnection.close()
    }
    withContext(reader + NonCancellable) {
      readStatements.close()
      readConnection.close()
    }
  }
}

internal class Statements(private val connection: SQLiteConnection) {
  private val cache = HashMap<String, SQLiteStatement>()

  fun <T> use(sql: String, block: (SQLiteStatement) -> T): T {
    val statement = cache.getOrPut(sql) { connection.prepare(sql) }
    try {
      return block(statement)
    } finally {
      statement.reset()
      statement.clearBindings()
    }
  }

  fun close() {
    for (statement in cache.values) statement.close()
    cache.clear()
  }
}

open class ReadScope internal constructor(internal val statements: Statements) {
  fun <T> query(sql: String, vararg args: Any?, row: (SQLiteStatement) -> T): List<T> =
    statements.use(sql) { statement ->
      bindAll(statement, args)
      val out = ArrayList<T>()
      while (statement.step()) out.add(row(statement))
      out
    }

  fun <T> queryOne(sql: String, vararg args: Any?, row: (SQLiteStatement) -> T): T? =
    statements.use(sql) { statement ->
      bindAll(statement, args)
      if (statement.step()) row(statement) else null
    }
}

class WriteScope internal constructor(statements: Statements) : ReadScope(statements) {
  fun execute(sql: String, vararg args: Any?) {
    statements.use(sql) { statement ->
      bindAll(statement, args)
      while (statement.step()) Unit
    }
  }
}

internal fun bindAll(statement: SQLiteStatement, args: Array<out Any?>) {
  for ((index, value) in args.withIndex()) {
    val position = index + 1
    when (value) {
      null -> statement.bindNull(position)
      is String -> statement.bindText(position, value)
      is Long -> statement.bindLong(position, value)
      is Int -> statement.bindLong(position, value.toLong())
      is Boolean -> statement.bindLong(position, if (value) 1 else 0)
      is Double -> statement.bindDouble(position, value)
      else -> throw IllegalArgumentException("cannot bind ${value::class}")
    }
  }
}

fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)

fun SQLiteStatement.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)

private const val BUSY_TIMEOUT_MS = 5_000

/**
 * Environments and unsent messages are user data and survive a schema change. Stops and other
 * commands tied to a moment are dropped; everything else is server state rebuilt from the next snapshot.
 */
internal object Schema {
  val tables = listOf("environments", "shell_state", "shell_projects", "shell_threads", "list_rows", "thread_state", "thread_records", "feed_rows", "outbox")

  private class KeptEnvironment(val id: String, val label: String, val origin: String, val descriptor: String, val addedAt: Long)

  private class KeptCommand(
    val commandId: String, val env: String, val thread: String, val kind: String, val messageId: String?,
    val payload: String, val state: String, val createdAt: Long, val attempts: Long,
  )

  fun migrate(connection: SQLiteConnection) {
    connection.execSQL("BEGIN IMMEDIATE")
    try {
      val existing = connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { val names = HashSet<String>(); while (it.step()) names.add(it.getText(0)); names }
      val environments = readIf("environments" in existing, connection, "SELECT id, label, origin, descriptor, added_at FROM environments") {
        KeptEnvironment(it.getText(0), it.getText(1), it.getText(2), it.getText(3), it.getLong(4))
      }
      val commands = readIf("outbox" in existing, connection, "SELECT command_id, env, thread, kind, message_id, payload, state, created_at, attempts FROM outbox WHERE kind = '$DISPATCH_KIND'") {
        KeptCommand(it.getText(0), it.getText(1), it.getText(2), it.getText(3), it.textOrNull(4), it.getText(5), it.getText(6), it.getLong(7), it.getLong(8))
      }
      for (table in tables) connection.execSQL("DROP TABLE IF EXISTS $table")
      for (statement in create) connection.execSQL(statement)
      connection.prepare("INSERT INTO environments(id, label, origin, descriptor, added_at) VALUES (?, ?, ?, ?, ?)").use { insert ->
        for (kept in environments) {
          bindAll(insert, arrayOf(kept.id, kept.label, kept.origin, kept.descriptor, kept.addedAt))
          insert.step()
          insert.reset()
        }
      }
      connection.prepare("INSERT INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
        for (kept in commands) {
          bindAll(insert, arrayOf(kept.commandId, kept.env, kept.thread, kept.kind, kept.messageId, kept.payload, kept.state, kept.createdAt, kept.attempts))
          insert.step()
          insert.reset()
        }
      }
      connection.execSQL("PRAGMA user_version=${Database.SCHEMA_VERSION}")
      connection.execSQL("COMMIT")
    } catch (failure: Throwable) {
      runCatching { connection.execSQL("ROLLBACK") }
      throw failure
    }
  }

  private fun <T> readIf(present: Boolean, connection: SQLiteConnection, sql: String, row: (SQLiteStatement) -> T): List<T> {
    if (!present) return emptyList()
    return connection.prepare(sql).use {
      val out = ArrayList<T>()
      while (it.step()) out.add(row(it))
      out
    }
  }

  val create =
    listOf(
      "CREATE TABLE IF NOT EXISTS environments(id TEXT PRIMARY KEY, label TEXT NOT NULL, origin TEXT NOT NULL, descriptor TEXT NOT NULL, added_at INTEGER NOT NULL) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS shell_state(env TEXT PRIMARY KEY, sequence INTEGER NOT NULL) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS shell_projects(env TEXT NOT NULL, id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, id))",
      "CREATE TABLE IF NOT EXISTS shell_threads(env TEXT NOT NULL, id TEXT NOT NULL, location TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, id))",
      "CREATE TABLE IF NOT EXISTS list_rows(env TEXT NOT NULL, thread TEXT NOT NULL, row TEXT NOT NULL, PRIMARY KEY(env, thread))",
      "CREATE TABLE IF NOT EXISTS thread_state(env TEXT NOT NULL, thread TEXT NOT NULL, sequence INTEGER NOT NULL, resume_flags INTEGER NOT NULL DEFAULT 0, updated_at_ms INTEGER NOT NULL DEFAULT 0, last_accessed_ms INTEGER NOT NULL DEFAULT 0, meta TEXT NOT NULL, visible TEXT NOT NULL, screen TEXT NOT NULL, PRIMARY KEY(env, thread))",
      "CREATE TABLE IF NOT EXISTS thread_records(env TEXT NOT NULL, thread TEXT NOT NULL, coll INTEGER NOT NULL, id TEXT NOT NULL, ord INTEGER NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, thread, coll, id))",
      "CREATE TABLE IF NOT EXISTS feed_rows(env TEXT NOT NULL, thread TEXT NOT NULL, sort_key INTEGER NOT NULL, key TEXT NOT NULL, fold_key TEXT, revision INTEGER NOT NULL, row TEXT NOT NULL, PRIMARY KEY(env, thread, sort_key)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS outbox(command_id TEXT PRIMARY KEY, env TEXT NOT NULL, thread TEXT NOT NULL, kind TEXT NOT NULL, message_id TEXT, payload TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL, first_sent_at INTEGER) WITHOUT ROWID",
      "CREATE INDEX IF NOT EXISTS outbox_thread ON outbox(env, thread)",
    )
}
