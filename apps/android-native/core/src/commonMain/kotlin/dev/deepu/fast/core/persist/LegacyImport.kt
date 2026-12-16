package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import kotlin.coroutines.cancellation.CancellationException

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

sealed interface LegacyImportResult {
  data object AlreadyImported : LegacyImportResult

  data object NothingToImport : LegacyImportResult

  /** The old database can never be read. Every start says so until the notice is acknowledged. */
  data object Unreadable : LegacyImportResult

  /** The old database or its credentials could not be read this time. Nothing was imported and the next start tries again. */
  data object Delayed : LegacyImportResult

  /** [unverified] items can only be discarded. [needPairing] hosts came over with no usable credential. */
  data class Imported(val hosts: Int, val messages: Int, val unverified: Int, val needPairing: Int) : LegacyImportResult
}

/**
 * Carries the old fast.db (schema 2 and the schema 1 it migrated from) into user.db once: hosts with
 * their credentials, unsent messages and queued decisions, with their original command ids, exact
 * payloads, attempt counts and first-send times. Everything imported is quarantined: shown, never
 * sent until the user confirms it, and a decision or a message that does not read back exactly as
 * this app writes it can only be discarded. Confirmed commands and moment commands (stop,
 * interrupt, visit) are not carried. Nothing of the old app is ever deleted here.
 */
class LegacyImport(private val driver: SQLiteDriver, private val legacyPath: String, private val exists: (String) -> Boolean) {
  internal suspend fun run(user: UserStore, vault: SecretVault, secrets: LegacySecrets?, newKey: () -> String, marker: LegacyMarker?): LegacyImportResult {
    when (marker) {
      LegacyMarker.Done, LegacyMarker.UnreadableSeen -> return LegacyImportResult.AlreadyImported
      LegacyMarker.Unreadable -> return LegacyImportResult.Unreadable
      null -> Unit
    }
    if (!exists(legacyPath)) {
      user.markLegacy(LegacyMarker.Done)
      return LegacyImportResult.NothingToImport
    }
    val lastTry = user.legacyTries() + 1 >= MAX_TRIES
    val (hosts, commands) =
      try {
        read()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        if (isPermanent(failure) || lastTry) {
          user.markLegacy(LegacyMarker.Unreadable)
          return LegacyImportResult.Unreadable
        }
        user.countLegacyTry()
        return LegacyImportResult.Delayed
      }
    val staged = ArrayList<Pair<LegacyHost, CredentialRef>>(hosts.size)
    var needPairing = 0
    for (host in hosts) {
      if (user.registration(host.env) != null) continue
      val ref = CredentialRef(newKey())
      val stored =
        try {
          val credential = secrets?.read(host.env, host.origin)
          if (credential != null) {
            user.stageCredential(ref)
            vault.write(ref, WireJson.encodeToString(Credential.serializer(), credential))
          }
          credential != null
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          if (!lastTry) {
            user.countLegacyTry()
            return LegacyImportResult.Delayed
          }
          false
        }
      if (!stored) needPairing++
      staged += host to ref
    }
    if (!user.commitLegacyImport(staged, commands)) return LegacyImportResult.AlreadyImported
    if (hosts.isEmpty() && commands.isEmpty()) return LegacyImportResult.NothingToImport
    val messages = commands.count { it.kind is OperationKind.Message }
    return LegacyImportResult.Imported(staged.size, messages, commands.size - messages, needPairing)
  }

  private fun read(): Pair<List<LegacyHost>, List<LegacyCommand>> {
    val sql = Sql(driver.open(legacyPath))
    try {
      sql.script("PRAGMA query_only=1")
      val hosts = sql.query("SELECT id, label, origin, descriptor, added_at FROM environments") { LegacyHost(EnvironmentId(it.getText(0)), it.getText(1), it.getText(2), it.getText(3), it.getLong(4)) }
      return hosts to readCommands(sql)
    } finally {
      sql.close()
    }
  }

  private fun readCommands(sql: Sql): List<LegacyCommand> {
    val columns = sql.query("PRAGMA table_info(outbox)") { it.getText(1) }.toSet()
    val firstSent = if ("first_sent_at" in columns) "first_sent_at" else "NULL"
    val messageIds = HashSet<Pair<String, String>>()
    return sql
      .query("SELECT command_id, env, thread, kind, message_id, payload, state, attempts, $firstSent, created_at FROM outbox WHERE kind NOT IN ('thread.stop', 'run.interrupt', 'thread.visit') ORDER BY created_at, command_id") {
        val status = legacyStatus(it.getText(6)) ?: return@query null
        val commandId = it.getText(0)
        val thread = ThreadId(it.getText(2))
        val messageId = it.text(4)
        val payload = it.getText(5)
        val createdAt = it.getLong(9)
        val shown = if (it.getText(3) == MESSAGE_KIND && messageId != null) CommandWire.readMessage(payload, createdAt, thread, commandId, messageId) else null
        val kind =
          if (shown != null && messageIds.add(thread.value to messageId!!)) OperationKind.Message(messageId, shown.text, null, shown)
          else OperationKind.ImportedControl
        LegacyCommand(commandId, EnvironmentId(it.getText(1)), thread, kind, payload, status, it.getLong(7).toInt(), it.long(8), createdAt)
      }
      .filterNotNull()
  }

  private fun legacyStatus(state: String): ReceiptStatus.Progress? =
    when (state) {
      "Accepted", "Delivered" -> null
      "Rejected", "Failed" -> ReceiptStatus.Failed
      else -> ReceiptStatus.Saved
    }

  internal companion object {
    const val MAX_TRIES = 3
    private const val MESSAGE_KIND = "message.dispatch"
    private val RESULT_CODE = Regex("""Error code: (\d+)""")
    private const val SQLITE_CORRUPT = 11
    private const val SQLITE_NOTADB = 26

    /**
     * True when the old database can never be read: it is not a database, it is corrupt, or it
     * lacks a table or column this import reads. Anything else, such as a locked or busy file or an
     * I/O error, may pass by the next start.
     */
    fun isPermanent(failure: Throwable): Boolean {
      if (failure !is SQLiteException) return false
      val message = failure.message.orEmpty()
      val code = RESULT_CODE.find(message)?.groupValues?.get(1)?.toIntOrNull()?.and(0xFF)
      return code == SQLITE_CORRUPT || code == SQLITE_NOTADB || "no such table" in message || "no such column" in message
    }
  }
}
