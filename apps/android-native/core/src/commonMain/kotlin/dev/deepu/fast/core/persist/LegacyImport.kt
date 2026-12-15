package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId

internal class LegacyHost(val env: EnvironmentId, val label: String, val origin: String, val descriptor: String, val addedAtMs: Long)

internal class LegacyCommand(
  val commandId: String,
  val env: EnvironmentId,
  val thread: ThreadId,
  val messageId: String,
  val payload: String,
  val status: StoredStatus,
  val attempts: Int,
  val firstSentAtMs: Long?,
  val createdAtMs: Long,
)

enum class LegacyImportResult { Imported, AlreadyImported, NothingToImport }

/**
 * Carries the old fast.db (schema 2 and the schema 1 it migrated from) into user.db once: hosts,
 * their credential entries, and unsent messages with their original command ids, exact payloads,
 * attempt counts and first-send times. Every imported message is quarantined: shown, never sent
 * until the user confirms it. Confirmed and moment commands are not carried.
 */
class LegacyImport(private val driver: SQLiteDriver, private val legacyPath: String, private val exists: (String) -> Boolean) {
  suspend fun run(user: UserStore): LegacyImportResult {
    if (user.legacyImportDone()) return LegacyImportResult.AlreadyImported
    val (hosts, commands) = if (exists(legacyPath)) read() else emptyList<LegacyHost>() to emptyList()
    if (!user.commitLegacyImport(hosts, commands)) return LegacyImportResult.AlreadyImported
    return if (hosts.isEmpty() && commands.isEmpty()) LegacyImportResult.NothingToImport else LegacyImportResult.Imported
  }

  private fun read(): Pair<List<LegacyHost>, List<LegacyCommand>> {
    val sql = Sql(driver.open(legacyPath))
    try {
      sql.exec("PRAGMA query_only=1")
      val tables = sql.query("SELECT name FROM sqlite_master WHERE type = 'table'") { it.getText(0) }.toSet()
      val hosts =
        if ("environments" !in tables) emptyList()
        else sql.query("SELECT id, label, origin, descriptor, added_at FROM environments") { LegacyHost(EnvironmentId(it.getText(0)), it.getText(1), it.getText(2), it.getText(3), it.getLong(4)) }
      val commands = if ("outbox" in tables) readCommands(sql) else emptyList()
      return hosts to commands
    } finally {
      sql.close()
    }
  }

  private fun readCommands(sql: Sql): List<LegacyCommand> {
    val columns = sql.query("PRAGMA table_info(outbox)") { it.getText(1) }.toSet()
    val firstSent = if ("first_sent_at" in columns) "first_sent_at" else "NULL"
    return sql
      .query("SELECT command_id, env, thread, message_id, payload, state, attempts, $firstSent, created_at FROM outbox WHERE kind = 'message.dispatch' AND message_id IS NOT NULL ORDER BY created_at") {
        val status = legacyStatus(it.getText(5)) ?: return@query null
        LegacyCommand(it.getText(0), EnvironmentId(it.getText(1)), ThreadId(it.getText(2)), it.getText(3), it.getText(4), status, it.getLong(6).toInt(), it.long(7), it.getLong(8))
      }
      .filterNotNull()
  }

  private fun legacyStatus(state: String): StoredStatus? =
    when (state) {
      "Accepted", "Delivered" -> null
      "Rejected" -> StoredStatus.Rejected
      "Failed" -> StoredStatus.Failed
      else -> StoredStatus.Pending
    }
}
