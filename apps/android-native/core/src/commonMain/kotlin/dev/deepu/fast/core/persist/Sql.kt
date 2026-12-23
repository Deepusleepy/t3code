package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL

/**
 * Bytes handed to the store. [adopt] takes ownership of the array: the caller must not touch it
 * afterwards, so a writer on another thread can bind it without a copy.
 */
class Blob private constructor(private val bytes: ByteArray) {
  val size: Int
    get() = bytes.size

  fun toByteArray(): ByteArray = bytes.copyOf()

  internal fun shared(): ByteArray = bytes

  override fun equals(other: Any?): Boolean = other is Blob && bytes.contentEquals(other.bytes)

  override fun hashCode(): Int = bytes.contentHashCode()

  override fun toString(): String = "Blob($size bytes)"

  companion object {
    fun adopt(bytes: ByteArray): Blob = Blob(bytes)
  }
}

/** Turns a model value into store bytes and back. PR 1's compact binary encoding implements this. */
interface BlobCodec<T> {
  fun encode(value: T): Blob

  fun decode(blob: Blob): T
}

internal class Sql(private val connection: SQLiteConnection) {
  private val statements = HashMap<String, SQLiteStatement>()
  private var depth = 0

  fun script(sql: String) = connection.execSQL(sql)

  fun <T> transaction(block: Sql.() -> T): T {
    if (depth > 0) return block()
    script("BEGIN IMMEDIATE")
    depth++
    try {
      val result = block()
      script("COMMIT")
      return result
    } catch (failure: Throwable) {
      runCatching { script("ROLLBACK") }.exceptionOrNull()?.let(failure::addSuppressed)
      throw failure
    } finally {
      depth--
    }
  }

  fun exec(sql: String, vararg args: Any?) {
    run(sql, args) { while (it.step()) Unit }
  }

  fun update(sql: String, vararg args: Any?): Int {
    exec(sql, *args)
    return run("SELECT changes()", emptyArray()) { if (it.step()) it.getLong(0).toInt() else 0 }
  }

  fun <T> query(sql: String, vararg args: Any?, row: (SQLiteStatement) -> T): List<T> =
    run(sql, args) { statement ->
      val out = ArrayList<T>()
      while (statement.step()) out.add(row(statement))
      out
    }

  fun <T> queryOne(sql: String, vararg args: Any?, row: (SQLiteStatement) -> T): T? =
    run(sql, args) { if (it.step()) row(it) else null }

  /**
   * The one row of [from] with [blob] whole, however large. [columns] start at position 2. Android
   * hands a row over through a window of 2 MB and throws on a larger one, so a large blob comes in parts.
   */
  fun <T> queryOneWithBlob(blob: String, columns: String, from: String, vararg args: Any?, row: (SQLiteStatement, Blob) -> T): T? {
    val part = "SELECT length($blob), substr($blob, ?, $BLOB_PART_BYTES), $columns FROM $from"
    var isWhole = true
    val small =
      queryOne(part, 1, *args) {
        isWhole = it.getLong(0) <= BLOB_PART_BYTES
        if (isWhole) row(it, Blob.adopt(it.getBlob(1))) else null
      }
    if (isWhole) return small
    return snapshot {
      val whole = ByteArray(queryOne("SELECT length($blob) FROM $from", *args) { it.getLong(0).toInt() } ?: return null)
      for (at in whole.indices step BLOB_PART_BYTES) queryOne(part, at + 1, *args) { it.getBlob(1).copyInto(whole, at) }
      queryOne(part, 1, *args) { row(it, Blob.adopt(whole)) }
    }
  }

  /** Android's driver turns every BEGIN into a write lock, which a read-only connection refuses. A savepoint is a plain read transaction. */
  private inline fun <T> snapshot(block: () -> T): T {
    script("SAVEPOINT snapshot")
    try {
      return block()
    } finally {
      script("RELEASE snapshot")
    }
  }

  fun close() {
    for (statement in statements.values) statement.close()
    statements.clear()
    connection.close()
  }

  private inline fun <T> run(sql: String, args: Array<out Any?>, block: (SQLiteStatement) -> T): T {
    val statement = statements.getOrPut(sql) { connection.prepare(sql) }
    try {
      for ((index, value) in args.withIndex()) bind(statement, index + 1, value)
      return block(statement)
    } finally {
      statement.reset()
      statement.clearBindings()
    }
  }

  private fun bind(statement: SQLiteStatement, position: Int, value: Any?) {
    when (value) {
      null -> statement.bindNull(position)
      is String -> statement.bindText(position, value)
      is Long -> statement.bindLong(position, value)
      is Int -> statement.bindLong(position, value.toLong())
      is Boolean -> statement.bindLong(position, if (value) 1 else 0)
      is Blob -> statement.bindBlob(position, value.shared())
      else -> throw IllegalArgumentException("cannot bind ${value::class}")
    }
  }
}

private const val BLOB_PART_BYTES = 1 shl 20

internal fun SQLiteStatement.text(column: Int): String? = if (isNull(column)) null else getText(column)

internal fun SQLiteStatement.long(column: Int): Long? = if (isNull(column)) null else getLong(column)

internal fun SQLiteStatement.blob(column: Int): Blob? = if (isNull(column)) null else Blob.adopt(getBlob(column))

/** The file is newer than this build understands. Opening it would lose data, so the store refuses. */
class UnsupportedDowngrade(val found: Int, val supported: Int) :
  IllegalStateException("database version $found is newer than supported version $supported")

internal class Migration(val version: Int, val statements: List<String>)

internal fun Sql.migrate(migrations: List<Migration>, currentVersion: Int? = null) {
  val latest = migrations.last().version
  val found = currentVersion ?: queryOne("PRAGMA user_version") { it.getLong(0).toInt() } ?: 0
  if (found > latest) throw UnsupportedDowngrade(found, latest)
  for (migration in migrations) {
    if (migration.version <= found) continue
    transaction {
      for (statement in migration.statements) script(statement)
      script("PRAGMA user_version=${migration.version}")
    }
  }
}
