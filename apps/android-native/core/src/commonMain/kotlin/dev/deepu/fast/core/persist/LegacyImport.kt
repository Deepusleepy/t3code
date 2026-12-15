package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class LegacyHost(val env: EnvironmentId, val label: String, val origin: String, val descriptor: String, val addedAtMs: Long)

internal class LegacyCommand(
  val commandId: String,
  val env: EnvironmentId,
  val thread: ThreadId,
  val kind: OperationKind,
  val payload: String,
  val status: ReceiptStatus.Progress,
  val attempts: Int,
  val firstSentAtMs: Long?,
  val createdAtMs: Long,
)

enum class LegacyImportResult { Imported, AlreadyImported, NothingToImport }

/**
 * Carries the old fast.db (schema 2 and the schema 1 it migrated from) into user.db once: hosts,
 * their credential entries, unsent messages and queued decisions, with their original command ids,
 * exact payloads, attempt counts and first-send times. Everything imported is quarantined: shown,
 * never sent until the user confirms it. Confirmed commands and moment commands (stop, interrupt,
 * visit) are not carried.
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
      sql.script("PRAGMA query_only=1")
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
      .query("SELECT command_id, env, thread, kind, message_id, payload, state, attempts, $firstSent, created_at FROM outbox WHERE kind NOT IN ('thread.stop', 'run.interrupt', 'thread.visit') ORDER BY created_at") {
        val status = legacyStatus(it.getText(6)) ?: return@query null
        val payload = it.getText(5)
        val kind =
          if (it.getText(3) != "message.dispatch") OperationKind.Control
          else OperationKind.Message(it.text(4) ?: return@query null, messageText(payload), null)
        LegacyCommand(it.getText(0), EnvironmentId(it.getText(1)), ThreadId(it.getText(2)), kind, payload, status, it.getLong(7).toInt(), it.long(8), it.getLong(9))
      }
      .filterNotNull()
  }

  private fun messageText(payload: String): String =
    (runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject)?.get("text")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content.orEmpty()

  private fun legacyStatus(state: String): ReceiptStatus.Progress? =
    when (state) {
      "Accepted", "Delivered" -> null
      "Rejected" -> ReceiptStatus.Rejected(null)
      "Failed" -> ReceiptStatus.Failed
      else -> ReceiptStatus.Saved
    }
}
