package dev.deepu.fast.core.persist

import androidx.sqlite.SQLITE_DATA_INTEGER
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

internal class Sql(private val connection: SQLiteConnection) : AutoCloseable {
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

  fun update(sql: String, vararg args: Any?): Int = transaction {
    exec(sql, *args)
    run("SELECT changes()", emptyArray()) { if (it.step()) it.getLong(0).toInt() else 0 }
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
   * Every row of [from] whole, however long its [long] columns are. Android hands a row over through a window of 2 MB and throws
   * on a larger one, so a long cell is left out of its row and comes in parts.
   */
  fun <T> queryWhole(columns: String, long: String, from: String, vararg args: Any?, row: (SQLiteStatement) -> T): List<T> {
    val cells = columns.split(", ")
    val growing = long.split(", ").associateBy(cells::indexOf)
    val cellsOrSizes = cells.mapIndexed { index, cell ->
      if (index !in growing) return@mapIndexed cell
      val size = "CASE typeof($cell) WHEN 'text' THEN length(CAST($cell AS BLOB)) ELSE length($cell) END"
      "CASE WHEN $size > ${PART_BYTES / growing.size} THEN $size ELSE $cell END"
    }
    fun read(inParts: Boolean): List<T>? =
      run("SELECT ${cellsOrSizes.joinToString()} FROM $from", args) { statement ->
        val out = ArrayList<T>()
        while (statement.step()) {
          val long = growing.filterKeys { statement.getColumnType(it) == SQLITE_DATA_INTEGER }
          if (long.isNotEmpty() && !inParts) return null
          out.add(row(if (long.isEmpty()) statement else WholeRow(statement, long.mapValues { (index, column) -> cell(column, from, args, out.size, statement.getLong(index).toInt()) })))
        }
        out
      }
    return read(inParts = false) ?: snapshot { checkNotNull(read(inParts = true)) }
  }

  private fun cell(column: String, from: String, args: Array<out Any?>, at: Int, size: Int): ByteArray {
    val whole = ByteArray(size)
    for (start in 0 until size step PART_BYTES) {
      queryOne("SELECT substr(CAST($column AS BLOB), ?, $PART_BYTES) FROM $from LIMIT 1 OFFSET ?", start + 1, *args, at) { it.getBlob(0).copyInto(whole, start) }
    }
    return whole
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

  override fun close() {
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

/** A row of [Sql.queryWhole] whose long cells were read apart. */
private class WholeRow(private val row: SQLiteStatement, private val long: Map<Int, ByteArray>) : SQLiteStatement by row {
  override fun getText(index: Int) = long[index]?.decodeToString() ?: row.getText(index)

  override fun getBlob(index: Int) = long[index] ?: row.getBlob(index)
}

private const val PART_BYTES = 1 shl 20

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
