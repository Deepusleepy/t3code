package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Where a host's secret lives in the platform vault. The store never sees the secret itself. */
@JvmInline
value class CredentialRef(val key: String) {
  companion object {
    /** The entry the pre-import app kept under the environment id. */
    fun legacy(env: EnvironmentId) = CredentialRef("legacy:${env.value}")
  }
}

@JvmInline value class OperationId(val value: String)

data class Registration(
  val owner: Owner,
  val label: String,
  val origin: String,
  val descriptor: String,
  val credential: CredentialRef,
  val addedAtMs: Long,
)

/** [text] is null once a send at [revision] cleared it. [sentRevision] is the newest revision that became a submission. */
data class Draft(val revision: Long, val text: String?, val sentRevision: Long?, val sentOperation: OperationId?)

enum class OperationOrigin { Native, Legacy }

/** A message keeps its thread's order and is resent while its outcome is unknown. A control is a stop or a decision. */
enum class OperationKind { Message, Control }

enum class StoredStatus { Pending, Failed, Rejected }

/** An immutable submission plus its delivery bookkeeping. Only a proven rejection may give it a new command id. */
data class StoredOperation(
  val id: OperationId,
  val env: EnvironmentId,
  val thread: ThreadId,
  val gen: Long,
  val origin: OperationOrigin,
  val kind: OperationKind,
  val messageId: String?,
  val draftRevision: Long?,
  val commandId: String,
  val payload: String,
  val status: StoredStatus,
  val attempts: Int,
  val firstSentAtMs: Long?,
  val createdAtMs: Long,
  val order: Long,
)

class NewSubmission(
  val id: OperationId,
  val env: EnvironmentId,
  val thread: ThreadId,
  val messageId: String,
  val draftRevision: Long,
  val commandId: String,
  val payload: String,
  val createdAtMs: Long,
)

sealed interface SubmitResult {
  data class Created(val operation: StoredOperation) : SubmitResult

  /** The same draft revision was already submitted, as a double tap does. */
  data class Duplicate(val id: OperationId) : SubmitResult

  /** A revision older than the last one sent. Nothing was written. */
  data object Stale : SubmitResult

  data object NotRegistered : SubmitResult
}

/**
 * user.db: registrations, drafts and the outbox. One connection, used only on [dispatcher].
 * Commits are fully synchronous, so a submission is on disk before its first send.
 */
class UserStore private constructor(private val sql: Sql, private val dispatcher: CoroutineDispatcher) {
  companion object {
    internal val migrations =
      listOf(
        Migration(
          1,
          listOf(
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID",
            "CREATE TABLE registrations(env TEXT PRIMARY KEY, gen INTEGER NOT NULL, label TEXT NOT NULL, origin TEXT NOT NULL, descriptor TEXT NOT NULL, credential TEXT NOT NULL, added_at INTEGER NOT NULL) WITHOUT ROWID",
            "CREATE TABLE orphan_credentials(credential TEXT PRIMARY KEY) WITHOUT ROWID",
            "CREATE TABLE drafts(env TEXT NOT NULL, thread TEXT NOT NULL, revision INTEGER NOT NULL, text TEXT, sent_revision INTEGER, sent_op TEXT, PRIMARY KEY(env, thread)) WITHOUT ROWID",
            "CREATE TABLE outbox(seq INTEGER PRIMARY KEY, op TEXT NOT NULL UNIQUE, env TEXT NOT NULL, thread TEXT NOT NULL, gen INTEGER NOT NULL, origin TEXT NOT NULL, kind TEXT NOT NULL, message_id TEXT, draft_revision INTEGER, command_id TEXT NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL, attempts INTEGER NOT NULL, first_sent_at INTEGER, created_at INTEGER NOT NULL)",
            "CREATE INDEX outbox_env ON outbox(env, seq)",
          ),
        )
      )

    internal const val LEGACY_IMPORT = "legacy_import"
    private const val NEXT_GEN = "next_gen"
    private const val OPERATION_COLUMNS =
      "op, env, thread, gen, origin, kind, message_id, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at, seq"

    suspend fun open(driver: SQLiteDriver, path: String, dispatcher: CoroutineDispatcher): UserStore =
      withContext(dispatcher) { UserStore(openUser(driver, path, migrations), dispatcher) }

    internal fun openUser(driver: SQLiteDriver, path: String, migrations: List<Migration>): Sql {
      val sql = Sql(driver.open(path))
      try {
        sql.queryOne("PRAGMA busy_timeout=5000") {}
        sql.queryOne("PRAGMA journal_mode=WAL") {}
        sql.exec("PRAGMA synchronous=FULL")
        sql.migrate(migrations)
        return sql
      } catch (failure: Throwable) {
        runCatching { sql.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
      }
    }
  }

  private suspend fun <T> onStore(block: Sql.() -> T): T = withContext(dispatcher) { sql.block() }

  suspend fun registrations(): List<Registration> = onStore { query("SELECT env, gen, label, origin, descriptor, credential, added_at FROM registrations ORDER BY added_at, env", row = ::registration) }

  suspend fun registration(env: EnvironmentId): Registration? = onStore { registrationOf(env) }

  /** Records a credential key before its secret is written, so a crash in between leaves a reference recovery can delete. */
  internal suspend fun stageCredential(ref: CredentialRef) = onStore { update("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", ref.key) }

  /**
   * Points the host at its freshly staged credential under a new generation. The replaced
   * credential becomes an orphan in the same transaction, so it is deleted even after a crash.
   */
  internal suspend fun commitRegistration(env: EnvironmentId, label: String, origin: String, descriptor: String, credential: CredentialRef, nowMs: Long): Registration =
    onStore {
      transaction {
        val previous = registrationOf(env)
        val gen = allocateGen()
        update(
          "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env) DO UPDATE SET gen = excluded.gen, label = excluded.label, origin = excluded.origin, descriptor = excluded.descriptor, credential = excluded.credential",
          env.value, gen, label, origin, descriptor, credential.key, nowMs,
        )
        update("DELETE FROM orphan_credentials WHERE credential = ?", credential.key)
        if (previous != null && previous.credential != credential) update("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", previous.credential.key)
        Registration(Owner(env, gen), label, origin, descriptor, credential, previous?.addedAtMs ?: nowMs)
      }
    }

  internal suspend fun orphanedCredentials(): List<CredentialRef> = onStore { query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) } }

  internal suspend fun releaseCredential(ref: CredentialRef) = onStore { update("DELETE FROM orphan_credentials WHERE credential = ?", ref.key) }

  /** Removes the host with its drafts and outbox. Its credential becomes an orphan for the caller to delete. */
  internal suspend fun forget(env: EnvironmentId): CredentialRef? =
    onStore {
      transaction {
        val registration = registrationOf(env)
        update("DELETE FROM registrations WHERE env = ?", env.value)
        update("DELETE FROM drafts WHERE env = ?", env.value)
        update("DELETE FROM outbox WHERE env = ?", env.value)
        registration?.credential?.also { update("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", it.key) }
      }
    }

  suspend fun draft(env: EnvironmentId, thread: ThreadId): Draft? =
    onStore {
      queryOne("SELECT revision, text, sent_revision, sent_op FROM drafts WHERE env = ? AND thread = ?", env.value, thread.value) {
        Draft(it.getLong(0), it.text(1), it.long(2), it.text(3)?.let(::OperationId))
      }
    }

  /** Saves [text] only when [revision] is newer than everything stored, so a delayed autosave never resurrects sent or newer text. */
  suspend fun saveDraft(env: EnvironmentId, thread: ThreadId, revision: Long, text: String): Boolean =
    onStore {
      update(
        "INSERT INTO drafts(env, thread, revision, text) VALUES (?, ?, ?, ?) ON CONFLICT(env, thread) DO UPDATE SET revision = excluded.revision, text = excluded.text WHERE excluded.revision > drafts.revision",
        env.value, thread.value, revision, text,
      ) > 0
    }

  /**
   * Stores the submission and clears that draft revision in one transaction. Text typed after the
   * tap has a newer revision and stays. A second submission of the same revision returns the first.
   */
  suspend fun submit(submission: NewSubmission): SubmitResult =
    onStore {
      transaction {
        val env = submission.env.value
        val thread = submission.thread.value
        val revision = submission.draftRevision
        val sent = queryOne("SELECT sent_revision, sent_op FROM drafts WHERE env = ? AND thread = ?", env, thread) { it.long(0) to it.text(1) }
        val sentRevision = sent?.first
        when {
          sentRevision != null && revision == sentRevision -> return@transaction SubmitResult.Duplicate(OperationId(sent.second!!))
          sentRevision != null && revision < sentRevision -> return@transaction SubmitResult.Stale
        }
        val gen = queryOne("SELECT gen FROM registrations WHERE env = ?", env) { it.getLong(0) } ?: return@transaction SubmitResult.NotRegistered
        update(
          "INSERT INTO outbox(op, env, thread, gen, origin, kind, message_id, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NULL, ?)",
          submission.id.value, env, thread, gen, OperationOrigin.Native.name, OperationKind.Message.name, submission.messageId, revision, submission.commandId, submission.payload, StoredStatus.Pending.name, submission.createdAtMs,
        )
        update(
          "INSERT INTO drafts(env, thread, revision, text, sent_revision, sent_op) VALUES (?, ?, ?, NULL, ?, ?) ON CONFLICT(env, thread) DO UPDATE SET sent_revision = excluded.sent_revision, sent_op = excluded.sent_op, text = CASE WHEN drafts.revision <= excluded.revision THEN NULL ELSE drafts.text END, revision = MAX(drafts.revision, excluded.revision)",
          env, thread, revision, revision, submission.id.value,
        )
        SubmitResult.Created(operationOf(submission.id)!!)
      }
    }

  suspend fun operations(env: EnvironmentId): List<StoredOperation> =
    onStore { query("SELECT $OPERATION_COLUMNS FROM outbox WHERE env = ? ORDER BY seq", env.value, row = ::operation) }

  internal suspend fun recordAttempt(id: OperationId, attempts: Int, firstSentAtMs: Long) =
    onStore { update("UPDATE outbox SET attempts = ?, first_sent_at = COALESCE(first_sent_at, ?) WHERE op = ?", attempts, firstSentAtMs, id.value) }

  internal suspend fun setStatus(id: OperationId, status: StoredStatus, attempts: Int? = null) =
    onStore { update("UPDATE outbox SET status = ?, attempts = COALESCE(?, attempts) WHERE op = ?", status.name, attempts, id.value) }

  /** After a proven rejection only: the next attempt is a new command. */
  internal suspend fun rekey(id: OperationId, commandId: String, payload: String) =
    onStore { update("UPDATE outbox SET command_id = ?, payload = ?, status = ?, attempts = 0, first_sent_at = NULL WHERE op = ?", commandId, payload, StoredStatus.Pending.name, id.value) }

  /** The user confirmed a held submission: it joins the current grant at the back of the queue. */
  internal suspend fun confirm(id: OperationId, gen: Long): StoredOperation? =
    onStore {
      transaction {
        update("UPDATE outbox SET gen = ?, seq = (SELECT MAX(seq) + 1 FROM outbox) WHERE op = ?", gen, id.value)
        operationOf(id)
      }
    }

  internal suspend fun delete(id: OperationId) = onStore { update("DELETE FROM outbox WHERE op = ?", id.value) }

  internal suspend fun legacyImportDone(): Boolean = onStore { importDone() }

  /** Writes the imported hosts and quarantined commands together with the completion mark. Returns false if an import already committed. */
  internal suspend fun commitLegacyImport(hosts: List<LegacyHost>, commands: List<LegacyCommand>): Boolean =
    onStore {
      transaction {
        if (importDone()) return@transaction false
        for (host in hosts) {
          if (registrationOf(host.env) != null) continue
          update(
            "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            host.env.value, allocateGen(), host.label, host.origin, host.descriptor, CredentialRef.legacy(host.env).key, host.addedAtMs,
          )
        }
        for (command in commands) {
          update(
            "INSERT OR IGNORE INTO outbox(op, env, thread, gen, origin, kind, message_id, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at) VALUES (?, ?, ?, 0, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?)",
            command.commandId, command.env.value, command.thread.value, OperationOrigin.Legacy.name, command.kind.name, command.messageId, command.commandId, command.payload,
            command.status.name, command.attempts, command.firstSentAtMs, command.createdAtMs,
          )
        }
        update("INSERT INTO meta(key, value) VALUES (?, 1)", LEGACY_IMPORT)
        true
      }
    }

  suspend fun close() = withContext(dispatcher + NonCancellable) { sql.close() }

  private fun Sql.importDone(): Boolean = queryOne("SELECT value FROM meta WHERE key = ?", LEGACY_IMPORT) { true } ?: false

  private fun Sql.allocateGen(): Long {
    val gen = queryOne("SELECT value FROM meta WHERE key = ?", NEXT_GEN) { it.getLong(0) } ?: 1L
    update("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", NEXT_GEN, gen + 1)
    return gen
  }

  private fun Sql.registrationOf(env: EnvironmentId): Registration? =
    queryOne("SELECT env, gen, label, origin, descriptor, credential, added_at FROM registrations WHERE env = ?", env.value, row = ::registration)

  private fun Sql.operationOf(id: OperationId): StoredOperation? = queryOne("SELECT $OPERATION_COLUMNS FROM outbox WHERE op = ?", id.value, row = ::operation)

  private fun registration(row: SQLiteStatement) =
    Registration(Owner(EnvironmentId(row.getText(0)), row.getLong(1)), row.getText(2), row.getText(3), row.getText(4), CredentialRef(row.getText(5)), row.getLong(6))

  private fun operation(row: SQLiteStatement) =
    StoredOperation(
      id = OperationId(row.getText(0)),
      env = EnvironmentId(row.getText(1)),
      thread = ThreadId(row.getText(2)),
      gen = row.getLong(3),
      origin = OperationOrigin.valueOf(row.getText(4)),
      kind = OperationKind.valueOf(row.getText(5)),
      messageId = row.text(6),
      draftRevision = row.long(7),
      commandId = row.getText(8),
      payload = row.getText(9),
      status = StoredStatus.valueOf(row.getText(10)),
      attempts = row.getLong(11).toInt(),
      firstSentAtMs = row.long(12),
      createdAtMs = row.getLong(13),
      order = row.getLong(14),
    )
}
