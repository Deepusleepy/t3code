package dev.deepu.fast.core.bench

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.util.concurrent.atomic.AtomicLong

data class SqliteStats(
  val prepares: Long,
  val steps: Long,
  val writeTxns: Long,
  val readQueries: Long,
  val writeOps: Long,
  val totalSqliteNs: Long,
  val draftReads: Long,
  val draftWrites: Long,
)

class CountingSQLiteDriver(private val delegate: SQLiteDriver) : SQLiteDriver {
  private val prepares = AtomicLong(0)
  private val steps = AtomicLong(0)
  private val writeTxns = AtomicLong(0)
  private val readQueries = AtomicLong(0)
  private val writeOps = AtomicLong(0)
  private val totalSqliteNs = AtomicLong(0)
  private val draftReads = AtomicLong(0)
  private val draftWrites = AtomicLong(0)

  fun reset() {
    prepares.set(0)
    steps.set(0)
    writeTxns.set(0)
    readQueries.set(0)
    writeOps.set(0)
    totalSqliteNs.set(0)
    draftReads.set(0)
    draftWrites.set(0)
  }

  fun stats(): SqliteStats =
    SqliteStats(
      prepares = prepares.get(),
      steps = steps.get(),
      writeTxns = writeTxns.get(),
      readQueries = readQueries.get(),
      writeOps = writeOps.get(),
      totalSqliteNs = totalSqliteNs.get(),
      draftReads = draftReads.get(),
      draftWrites = draftWrites.get(),
    )

  override fun open(fileName: String): SQLiteConnection {
    val conn = delegate.open(fileName)
    return object : SQLiteConnection {
      override fun prepare(sql: String): SQLiteStatement {
        prepares.incrementAndGet()
        val trimmed = sql.trimStart()
        val isBegin = trimmed.startsWith("BEGIN", ignoreCase = true)
        val isSelect = trimmed.startsWith("SELECT", ignoreCase = true)
        val isWrite =
          trimmed.startsWith("INSERT", ignoreCase = true) ||
            trimmed.startsWith("UPDATE", ignoreCase = true) ||
            trimmed.startsWith("DELETE", ignoreCase = true)
        val touchesDraft = trimmed.contains("draft", ignoreCase = true)
        val t0 = System.nanoTime()
        val stmt = conn.prepare(sql)
        totalSqliteNs.addAndGet(System.nanoTime() - t0)
        return object : SQLiteStatement by stmt {
          private var firstStep = true

          override fun step(): Boolean {
            if (firstStep) {
              firstStep = false
              if (isBegin) writeTxns.incrementAndGet()
              if (isSelect) readQueries.incrementAndGet()
              if (isWrite) writeOps.incrementAndGet()
              if (touchesDraft && isSelect) draftReads.incrementAndGet()
              if (touchesDraft && isWrite) draftWrites.incrementAndGet()
            }
            steps.incrementAndGet()
            val s0 = System.nanoTime()
            try {
              return stmt.step()
            } finally {
              totalSqliteNs.addAndGet(System.nanoTime() - s0)
            }
          }

          override fun reset() {
            firstStep = true
            stmt.reset()
          }
        }
      }

      override fun close() = conn.close()
    }
  }
}
