package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SubmitResult
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Where a host's secret lives in the platform vault. The store never sees the secret itself. */
@JvmInline value class CredentialRef(val key: String)

@JvmInline value class OperationId(val value: String)

data class Registration(
  val owner: Owner,
  val label: String,
  val origin: String,
  val descriptor: String,
  val credential: CredentialRef,
  val addedAtMs: Long,
)

/** [text] is null once a send at [revision] cleared it. [sent] is the newest revision that became a submission. */
data class Draft(val revision: Long, val text: String?, val sent: SentRevision?)

data class SentRevision(val revision: Long, val operation: OperationId)

/** Per environment, the generation below which no cached row belongs to a live grant: its registration's, or for a forgotten host one no grant has had yet. */
internal class UserStartup(
  val cacheStale: Boolean,
  val floors: GrantFloors,
  val legacy: LegacyMarker?,
  val registrations: List<Registration>,
  val staged: List<CredentialRef>,
)

class GrantFloors internal constructor(private val live: Map<EnvironmentId, Long>, private val unallocated: Long) {
  fun floor(env: EnvironmentId): Long = live[env] ?: unallocated
}

/**
 * An immutable submission plus its delivery bookkeeping. Only a proven rejection may give it a new
 * command id. [firstSentAtMs] is null only while no send of that command id may have left this
 * device. [unreadable] is set when its stored status or reason is one this version cannot read; it
 * then loads as [ReceiptStatus.Failed], so only a tap sends it, and the gate is asked again first.
 * A stop or decision made on this device loads with [isControl] set, [kind] as
 * [OperationKind.ImportedControl] and, for a decision, [shown] as the outbox stored it.
 */
data class StoredOperation(
  val id: OperationId,
  val env: EnvironmentId,
  val thread: ThreadId,
  val gen: Long,
  val kind: OperationKind,
  val commandId: String,
  val payload: String,
  val status: ReceiptStatus.Progress,
  val attempts: Int,
  val firstSentAtMs: Long?,
  val createdAtMs: Long,
  val order: Long,
  val unreadable: Unreadable?,
  val isControl: Boolean = false,
  val shown: Blob? = null,
)

/** A stored status or reason this version cannot read: [stored] is the reason column as found. */
data class Unreadable(val stored: String?)

class UnreadableOperation(val operation: OperationId, val stored: String?) : IllegalStateException("operation ${operation.value} holds a reason this version cannot read: $stored")

/** The draft a send leaves behind: exactly [text], at [revision], which must be above every stored revision. */
class DraftRemainder(val revision: Long, val text: String)

internal class AttemptRefund(val id: OperationId, val attempts: Int, val neverLeft: Boolean, val withheld: OverReason?)

/** [grant] is the grant the message was sent through. It is stored only while that grant is held and still the environment's. */
class NewSubmission(
  val id: OperationId,
  val grant: GrantLease,
  val thread: ThreadId,
  val messageId: String,
  val text: String,
  val draftRevision: Long,
  val commandId: String,
  val payload: String,
  val createdAtMs: Long,
  val firstAttemptAtMs: Long? = null,
  val remainder: DraftRemainder? = null,
)

/** A stop or decision, stored before it is first dispatched. [shown] is the request as the user saw it, encoded, or null for a stop. */
internal class NewControl(val id: OperationId, val thread: ThreadId, val commandId: String, val payload: String, val shown: Blob?, val createdAtMs: Long, val firstAttemptAtMs: Long?)

/** A write through a grant the environment no longer has, because it was paired again or forgotten, or a user's write through a released grant. Nothing was written. */
class GrantRevoked(val owner: Owner) : IllegalStateException("generation ${owner.gen} of ${owner.env.value} is no longer its grant")

/**
 * user.db: registrations, drafts and the outbox. One connection, used only on its own serial view of
 * the given dispatcher. Commits are fully synchronous, so a submission is on disk before its first send.
 * Every draft and outbox write names the grant it is made through, and checks in its own
 * transaction that the grant is still the environment's registration, so nothing written through a
 * grant that was paired again or forgotten ever lands. A write that can cause a send or changes a
 * draft also needs the grant to still be held; see [GrantLease].
 */
@OptIn(ExperimentalAtomicApi::class)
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
            "CREATE TABLE drafts(env TEXT NOT NULL, thread TEXT NOT NULL, revision INTEGER NOT NULL, text TEXT, sent_revision INTEGER, sent_op TEXT, PRIMARY KEY(env, thread), CHECK ((sent_revision IS NULL) = (sent_op IS NULL))) WITHOUT ROWID",
            "CREATE TABLE outbox(seq INTEGER PRIMARY KEY, op TEXT NOT NULL UNIQUE, env TEXT NOT NULL, thread TEXT NOT NULL, gen INTEGER NOT NULL, message_id TEXT, text TEXT, draft_revision INTEGER, command_id TEXT NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL CHECK (status IN ('Pending', 'Failed', 'Rejected')), rejection TEXT, attempts INTEGER NOT NULL, first_sent_at INTEGER, created_at INTEGER NOT NULL, CHECK ((message_id IS NULL) = (text IS NULL)), CHECK (message_id IS NOT NULL OR draft_revision IS NULL), CHECK (status = 'Rejected' OR rejection IS NULL))",
            "CREATE INDEX outbox_env ON outbox(env, seq)",
          ),
        ),
        Migration(
          2,
          listOf(
            "CREATE TABLE outbox_next(seq INTEGER PRIMARY KEY, op TEXT NOT NULL UNIQUE, env TEXT NOT NULL, thread TEXT NOT NULL, gen INTEGER NOT NULL, message_id TEXT, text TEXT, draft_revision INTEGER, command_id TEXT NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL CHECK (status IN ('Pending', 'Failed', 'Rejected', 'Withheld', 'Unconfirmed')), reason TEXT, attempts INTEGER NOT NULL, first_sent_at INTEGER, created_at INTEGER NOT NULL, CHECK ((message_id IS NULL) = (text IS NULL)), CHECK (message_id IS NOT NULL OR draft_revision IS NULL), CHECK (status IN ('Rejected', 'Withheld', 'Unconfirmed') OR reason IS NULL), CHECK (status NOT IN ('Withheld', 'Unconfirmed') OR reason IS NOT NULL))",
            "INSERT INTO outbox_next(seq, op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, reason, attempts, first_sent_at, created_at) SELECT seq, op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, rejection, attempts, first_sent_at, created_at FROM outbox",
            "DROP TABLE outbox",
            "ALTER TABLE outbox_next RENAME TO outbox",
            "CREATE INDEX outbox_env ON outbox(env, seq)",
          ),
        ),
        Migration(
          3,
          listOf(
            "ALTER TABLE outbox ADD COLUMN control INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE outbox ADD COLUMN shown BLOB",
          ),
        ),
      )

    internal const val LEGACY_IMPORT = "legacy_import"
    private const val LEGACY_TRIES = "legacy_import_tries"
    const val IMPORTED_GEN = 0L
    private const val NEXT_GEN = "next_gen"
    private const val CACHE_STALE = "cache_stale"
    private const val OPERATION_COLUMNS =
      "op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, reason, attempts, first_sent_at, created_at, seq, control, shown"

    suspend fun open(driver: SQLiteDriver, path: String, dispatcher: CoroutineDispatcher): UserStore {
      val serial = dispatcher.limitedParallelism(1)
      return withContext(serial) { UserStore(openUser(driver, path, migrations), serial) }
    }

    internal suspend fun openWithStartup(driver: SQLiteDriver, path: String, dispatcher: CoroutineDispatcher): Pair<UserStore, UserStartup> {
      val serial = dispatcher.limitedParallelism(1)
      return withContext(serial) {
        val store = UserStore(openUser(driver, path, migrations), serial)
        try {
          store to store.readStartup()
        } catch (failure: Throwable) {
          runCatching { store.sql.close() }.exceptionOrNull()?.let(failure::addSuppressed)
          throw failure
        }
      }
    }

    internal fun openUser(driver: SQLiteDriver, path: String, migrations: List<Migration>): Sql {
      val sql = Sql(driver.open(path))
      try {
        sql.queryOne("PRAGMA busy_timeout=5000") {}
        sql.script("PRAGMA synchronous=FULL")
        val version = sql.queryOne("PRAGMA user_version") { it.getLong(0).toInt() } ?: 0
        if (version < migrations.last().version) sql.queryOne("PRAGMA journal_mode=WAL") {}
        sql.migrate(migrations, version)
        return sql
      } catch (failure: Throwable) {
        runCatching { sql.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
      }
    }
  }

  private var registeredRows: List<Registration>? = null
  private val cachedRegistrations = AtomicReference<List<Registration>?>(null)
  private val startupOutbox = AtomicReference<Map<EnvironmentId, List<StoredOperation>>?>(null)

  private suspend fun <T> onStore(block: Sql.() -> T): T = withContext(dispatcher) { sql.block() }

  private suspend fun <T> changingRegistrations(block: Sql.() -> T): T {
    cachedRegistrations.store(null)
    startupOutbox.store(null)
    return onStore {
      try {
        block()
      } finally {
        registeredRows = null
        cachedRegistrations.store(null)
      }
    }
  }

  private fun Sql.registeredHosts(): List<Registration> =
    registeredRows ?: allRegistrations().also {
      registeredRows = it
      cachedRegistrations.store(it)
    }

  /** A write that can cause a send or changes a draft: it lands only while [grant] is held and still the environment's registration. */
  private suspend fun <T> through(grant: GrantLease, write: Sql.() -> T): T {
    startupOutbox.store(null)
    return onStore {
      transaction {
        if (!holds(grant)) throw GrantRevoked(grant.owner)
        write()
      }
    }
  }

  /** A write that only records what became of an operation already sent: it needs the grant's registration, not the hold, and finishes even if its caller is cancelled. */
  private suspend fun <T> recording(grant: GrantLease, write: Sql.() -> T): T {
    startupOutbox.store(null)
    return withContext(NonCancellable) {
      onStore {
        transaction {
          if (!registered(grant.owner)) throw GrantRevoked(grant.owner)
          write()
        }
      }
    }
  }

  suspend fun registrations(): List<Registration> = cachedRegistrations.load() ?: onStore { registeredHosts() }

  internal suspend fun startup(): UserStartup = onStore { readStartup() }

  private fun readStartup(): UserStartup {
    val meta = sql.query("SELECT key, value FROM meta") { it.getText(0) to it.getLong(1) }.toMap()
    val registrations = sql.registeredHosts()
    val staged = sql.query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) }
    if (registrations.isNotEmpty()) {
      val grouped = HashMap<EnvironmentId, MutableList<StoredOperation>>(registrations.size * 2)
      for (reg in registrations) grouped[reg.owner.env] = ArrayList()
      sql.query("SELECT $OPERATION_COLUMNS FROM outbox ORDER BY seq", row = ::operation).forEach { op ->
        grouped.getOrPut(op.env) { ArrayList() }.add(op)
      }
      startupOutbox.store(grouped)
    }
    return UserStartup(
      cacheStale = CACHE_STALE in meta,
      floors = GrantFloors(registrations.associate { it.owner.env to it.owner.gen }, meta[NEXT_GEN] ?: 1L),
      legacy = meta[LEGACY_IMPORT]?.let { LegacyMarker.of(it) },
      registrations = registrations,
      staged = staged,
    )
  }

  internal suspend fun takeStartupOperations(env: EnvironmentId): List<StoredOperation> {
    while (true) {
      val current = startupOutbox.load() ?: return operations(env)
      val cached = current[env] ?: return operations(env)
      val remaining = if (current.size == 1) null else current - env
      if (startupOutbox.compareAndSet(current, remaining)) return cached
    }
  }

  suspend fun registration(env: EnvironmentId): Registration? =
    cachedRegistrations.load()?.firstOrNull { it.owner.env == env } ?: onStore { registeredHosts().firstOrNull { it.owner.env == env } }

  internal suspend fun stageCredential(ref: CredentialRef) = onStore { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", ref.key) }

  internal suspend fun commitRegistration(env: EnvironmentId, label: String, origin: String, descriptor: String, credential: CredentialRef, nowMs: Long): Registration =
    changingRegistrations {
      transaction {
        val previous = registrationOf(env)
        val gen = allocateGen()
        exec(
          "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env) DO UPDATE SET gen = excluded.gen, label = excluded.label, origin = excluded.origin, descriptor = excluded.descriptor, credential = excluded.credential",
          env.value, gen, label, origin, descriptor, credential.key, nowMs,
        )
        exec("DELETE FROM orphan_credentials WHERE credential = ?", credential.key)
        if (previous != null && previous.credential != credential) exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", previous.credential.key)
        Registration(Owner(env, gen), label, origin, descriptor, credential, previous?.addedAtMs ?: nowMs)
      }
    }

  internal suspend fun stagedRefs(): List<CredentialRef> = onStore { query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) } }

  internal suspend fun unstage(ref: CredentialRef) = onStore { exec("DELETE FROM orphan_credentials WHERE credential = ?", ref.key) }

  /** Returns a generation newer than any grant [env] has had. */
  internal suspend fun forget(env: EnvironmentId): Long =
    changingRegistrations {
      transaction {
        val registration = registrationOf(env)
        exec("DELETE FROM registrations WHERE env = ?", env.value)
        exec("DELETE FROM drafts WHERE env = ?", env.value)
        exec("DELETE FROM outbox WHERE env = ?", env.value)
        registration?.credential?.also { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", it.key) }
        unallocatedGen()
      }
    }

  /** Raised by the cache writer when a deletion could not be committed or marked in the cache file itself. */
  internal val cacheStale: CacheStaleFlag =
    object : CacheStaleFlag {
      override suspend fun raise() = onStore { exec("INSERT INTO meta(key, value) VALUES (?, 1) ON CONFLICT(key) DO NOTHING", CACHE_STALE) }

      override suspend fun lower() = onStore { exec("DELETE FROM meta WHERE key = ?", CACHE_STALE) }
    }

  internal suspend fun cacheIsStale(): Boolean = onStore { queryOne("SELECT value FROM meta WHERE key = ?", CACHE_STALE) { true } ?: false }

  internal suspend fun grantFloors(): GrantFloors =
    onStore { GrantFloors(query("SELECT env, gen FROM registrations") { EnvironmentId(it.getText(0)) to it.getLong(1) }.toMap(), unallocatedGen()) }

  suspend fun draft(env: EnvironmentId, thread: ThreadId): Draft? =
    onStore {
      queryOne("SELECT revision, text, sent_revision, sent_op FROM drafts WHERE env = ? AND thread = ?", env.value, thread.value) { row ->
        Draft(row.getLong(0), row.text(1), row.long(2)?.let { SentRevision(it, OperationId(row.getText(3))) })
      }
    }

  /**
   * Saves [text] only when [revision] is newer than everything stored, so a delayed autosave never
   * resurrects sent or newer text, and only while [grant] is held and still the environment's, so an
   * editor whose engine closed, or whose grant was paired again or forgotten, never writes over the
   * next one's draft.
   */
  suspend fun saveDraft(grant: GrantLease, thread: ThreadId, revision: Long, text: String): Boolean {
    if (!grant.isCurrent) return false
    return onStore {
      transaction {
        holds(grant) &&
          update(
            "INSERT INTO drafts(env, thread, revision, text) VALUES (?, ?, ?, ?) ON CONFLICT(env, thread) DO UPDATE SET revision = excluded.revision, text = excluded.text WHERE excluded.revision > drafts.revision",
            grant.owner.env.value, thread.value, revision, text,
          ) > 0
      }
    }
  }

  /**
   * Stores the submission and updates the draft in one transaction, with its first attempt when
   * [NewSubmission.firstAttemptAtMs] is set. With a [NewSubmission.remainder] the draft becomes
   * exactly that remainder, and nothing is written unless its revision is above the stored one.
   * Without one the submitted revision is cleared and text typed after the tap, at a newer revision,
   * stays. A second submission of the same revision returns the first. The grant is checked in the
   * same transaction, so a send through a grant that was paired again meanwhile stores nothing.
   */
  suspend fun submit(submission: NewSubmission): SubmitResult {
    if (!submission.grant.isCurrent) return SubmitResult.NotRegistered
    startupOutbox.store(null)
    return onStore {
      transaction {
        val env = submission.grant.owner.env.value
        val thread = submission.thread.value
        val revision = submission.draftRevision
        val sent = queryOne("SELECT sent_revision, sent_op FROM drafts WHERE env = ? AND thread = ? AND sent_revision IS NOT NULL", env, thread) { SentRevision(it.getLong(0), OperationId(it.getText(1))) }
        when {
          sent != null && revision == sent.revision -> return@transaction SubmitResult.Duplicate(sent.operation)
          sent != null && revision < sent.revision -> return@transaction SubmitResult.Stale
        }
        val remainder = submission.remainder
        if (remainder != null) {
          val stored = queryOne("SELECT revision FROM drafts WHERE env = ? AND thread = ?", env, thread) { it.getLong(0) }
          if (stored != null && remainder.revision <= stored) return@transaction SubmitResult.Stale
        }
        if (!holds(submission.grant)) return@transaction SubmitResult.NotRegistered
        exec(
          "INSERT INTO outbox(op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '$PENDING', ?, ?, ?)",
          submission.id.value, env, thread, submission.grant.owner.gen, submission.messageId, submission.text, revision, submission.commandId, submission.payload, if (submission.firstAttemptAtMs == null) 0 else 1, submission.firstAttemptAtMs, submission.createdAtMs,
        )
        if (remainder == null) {
          exec(
            "INSERT INTO drafts(env, thread, revision, text, sent_revision, sent_op) VALUES (?, ?, ?, NULL, ?, ?) ON CONFLICT(env, thread) DO UPDATE SET sent_revision = excluded.sent_revision, sent_op = excluded.sent_op, text = CASE WHEN drafts.revision <= excluded.revision THEN NULL ELSE drafts.text END, revision = MAX(drafts.revision, excluded.revision)",
            env, thread, revision, revision, submission.id.value,
          )
        } else {
          exec(
            "INSERT INTO drafts(env, thread, revision, text, sent_revision, sent_op) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(env, thread) DO UPDATE SET revision = excluded.revision, text = excluded.text, sent_revision = excluded.sent_revision, sent_op = excluded.sent_op",
            env, thread, remainder.revision, remainder.text.ifBlank { null }, revision, submission.id.value,
          )
        }
        SubmitResult.Submitted(checkNotNull(operationOf(submission.id)))
      }
    }
  }

  /**
   * Stores a stop or decision with its first attempt, when [NewControl.firstAttemptAtMs] is set, in
   * one transaction, and in that transaction deletes [replacing], the control it takes over from.
   */
  internal suspend fun storeControl(grant: GrantLease, control: NewControl, replacing: OperationId?) =
    through(grant) {
      if (replacing != null) exec("DELETE FROM outbox WHERE op = ?", replacing.value)
      exec(
        "INSERT INTO outbox(op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at, control, shown) VALUES (?, ?, ?, ?, NULL, NULL, NULL, ?, ?, '$PENDING', ?, ?, ?, 1, ?)",
        control.id.value, grant.owner.env.value, control.thread.value, grant.owner.gen, control.commandId, control.payload,
        if (control.firstAttemptAtMs == null) 0 else 1, control.firstAttemptAtMs, control.createdAtMs, control.shown,
      )
    }

  suspend fun operations(env: EnvironmentId): List<StoredOperation> =
    onStore { query("SELECT $OPERATION_COLUMNS FROM outbox WHERE env = ? ORDER BY seq", env.value, row = ::operation) }

  internal suspend fun startAttempts(grant: GrantLease, attempts: List<Pair<OperationId, Int>>, firstSentAtMs: Long) =
    through(grant) {
      for ((id, count) in attempts) exec("UPDATE outbox SET attempts = ?, first_sent_at = COALESCE(first_sent_at, ?) WHERE op = ?", count, firstSentAtMs, id.value)
    }

  /**
   * Gives back attempts proven never to have left this device. The first-send mark goes only when no
   * send of the command id may have left at all, and an operation that was told it may have landed
   * becomes withheld in the same commit.
   */
  internal suspend fun refundAttempts(grant: GrantLease, refunds: List<AttemptRefund>) =
    recording(grant) {
      for (refund in refunds) {
        exec("UPDATE outbox SET attempts = ?, first_sent_at = CASE WHEN ? THEN NULL ELSE first_sent_at END WHERE op = ?", refund.attempts, refund.neverLeft, refund.id.value)
        refund.withheld?.let { withheld(refund.id, it) }
      }
    }

  internal suspend fun markFailed(grant: GrantLease, id: OperationId) = recording(grant) { exec("UPDATE outbox SET status = '$FAILED', reason = NULL WHERE op = ?", id.value) }

  internal suspend fun markRejected(grant: GrantLease, id: OperationId, reason: String) = recording(grant) { exec("UPDATE outbox SET status = '$REJECTED', reason = ? WHERE op = ?", reason, id.value) }

  internal suspend fun markWithheld(grant: GrantLease, id: OperationId, reason: OverReason) = recording(grant) { withheld(id, reason) }

  internal suspend fun markUnconfirmed(grant: GrantLease, id: OperationId, reason: OverReason) = recording(grant) { exec("UPDATE outbox SET status = '$UNCONFIRMED', reason = ? WHERE op = ?", reason.name, id.value) }

  internal suspend fun reopen(grant: GrantLease, id: OperationId) = through(grant) { exec("UPDATE outbox SET status = '$PENDING', reason = NULL, attempts = 0 WHERE op = ?", id.value) }

  internal suspend fun requeue(grant: GrantLease, id: OperationId, commandId: String, payload: String): Long =
    through(grant) {
      val order = nextOrder()
      exec("UPDATE outbox SET seq = ?, command_id = ?, payload = ?, status = '$PENDING', reason = NULL, attempts = 0, first_sent_at = NULL WHERE op = ?", order, commandId, payload, id.value)
      order
    }

  internal suspend fun confirmMessage(grant: GrantLease, id: OperationId): Long? =
    through(grant) {
      val order = nextOrder()
      if (update("UPDATE outbox SET gen = ?, seq = ? WHERE op = ? AND message_id IS NOT NULL", grant.owner.gen, order, id.value) == 0) null else order
    }

  internal suspend fun confirmControl(grant: GrantLease, id: OperationId): Boolean = through(grant) { update("UPDATE outbox SET gen = ? WHERE op = ? AND control = 1", grant.owner.gen, id.value) > 0 }

  internal suspend fun discard(grant: GrantLease, id: OperationId) = through(grant) { exec("DELETE FROM outbox WHERE op = ?", id.value) }

  internal suspend fun settle(grant: GrantLease, id: OperationId) = recording(grant) { exec("DELETE FROM outbox WHERE op = ?", id.value) }

  internal suspend fun legacyMarker(): LegacyMarker? = onStore { importMarker() }

  /** Failed tries of the import that did not end it. */
  internal suspend fun legacyTries(): Int = onStore { queryOne("SELECT value FROM meta WHERE key = ?", LEGACY_TRIES) { it.getLong(0).toInt() } ?: 0 }

  internal suspend fun countLegacyTry() = onStore { exec("INSERT INTO meta(key, value) VALUES (?, 1) ON CONFLICT(key) DO UPDATE SET value = value + 1", LEGACY_TRIES) }

  internal suspend fun markLegacy(marker: LegacyMarker) =
    onStore {
      transaction {
        setMarker(marker)
        exec("DELETE FROM meta WHERE key = ?", LEGACY_TRIES)
      }
    }

  internal suspend fun acknowledgeLegacyUnreadable() =
    onStore { exec("UPDATE meta SET value = ? WHERE key = ? AND value = ?", LegacyMarker.UnreadableSeen.code, LEGACY_IMPORT, LegacyMarker.Unreadable.code) }

  /**
   * Makes the import visible in one step: each host with the secret ref staged for it (a host the
   * user paired again meanwhile keeps its newer registration), the commands held at [IMPORTED_GEN],
   * the done marker, and the stage rows of the refs it used cleared. False when an import already ended.
   */
  internal suspend fun commitLegacyImport(hosts: List<Pair<LegacyHost, CredentialRef>>, commands: List<LegacyCommand>): Boolean =
    changingRegistrations {
      transaction {
        if (importMarker() != null) return@transaction false
        for ((host, ref) in hosts) {
          if (registrationOf(host.env) != null) continue
          exec(
            "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            host.env.value, allocateGen(), host.label, host.origin, host.descriptor, ref.key, host.addedAtMs,
          )
          exec("DELETE FROM orphan_credentials WHERE credential = ?", ref.key)
        }
        for (command in commands) {
          val message = command.kind as? OperationKind.Message
          exec(
            "INSERT OR IGNORE INTO outbox(op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, reason, attempts, first_sent_at, created_at) VALUES (?, ?, ?, $IMPORTED_GEN, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)",
            command.commandId, command.env.value, command.thread.value, message?.messageId, message?.text, command.commandId, command.payload,
            statusColumn(command.status), (command.status as? ReceiptStatus.Rejected)?.reason, command.attempts, command.firstSentAtMs, command.createdAtMs,
          )
        }
        setMarker(LegacyMarker.Done)
        exec("DELETE FROM meta WHERE key = ?", LEGACY_TRIES)
        true
      }
    }

  suspend fun close() = withContext(dispatcher + NonCancellable) { sql.close() }

  private fun Sql.withheld(id: OperationId, reason: OverReason) = exec("UPDATE outbox SET status = '$WITHHELD', reason = ? WHERE op = ?", reason.name, id.value)

  private fun Sql.holds(grant: GrantLease): Boolean = grant.isCurrent && registered(grant.owner)

  private fun Sql.registered(owner: Owner): Boolean = queryOne("SELECT 1 FROM registrations WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { true } ?: false

  private fun Sql.allRegistrations(): List<Registration> =
    query("SELECT env, gen, label, origin, descriptor, credential, added_at FROM registrations ORDER BY added_at, env", row = ::registration)

  private fun Sql.importMarker(): LegacyMarker? = queryOne("SELECT value FROM meta WHERE key = ?", LEGACY_IMPORT) { LegacyMarker.of(it.getLong(0)) }

  private fun Sql.setMarker(marker: LegacyMarker) =
    exec("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", LEGACY_IMPORT, marker.code)

  private fun Sql.nextOrder(): Long = queryOne("SELECT COALESCE(MAX(seq), 0) + 1 FROM outbox") { it.getLong(0) } ?: 1L

  private fun Sql.unallocatedGen(): Long = queryOne("SELECT value FROM meta WHERE key = ?", NEXT_GEN) { it.getLong(0) } ?: 1L

  private fun Sql.allocateGen(): Long {
    val gen = unallocatedGen()
    exec("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", NEXT_GEN, gen + 1)
    return gen
  }

  private fun Sql.registrationOf(env: EnvironmentId): Registration? =
    queryOne("SELECT env, gen, label, origin, descriptor, credential, added_at FROM registrations WHERE env = ?", env.value, row = ::registration)

  private fun Sql.operationOf(id: OperationId): StoredOperation? = queryOne("SELECT $OPERATION_COLUMNS FROM outbox WHERE op = ?", id.value, row = ::operation)

  private fun registration(row: SQLiteStatement) =
    Registration(Owner(EnvironmentId(row.getText(0)), row.getLong(1)), row.getText(2), row.getText(3), row.getText(4), CredentialRef(row.getText(5)), row.getLong(6))

  private fun operation(row: SQLiteStatement): StoredOperation {
    val id = OperationId(row.getText(0))
    val attempts = row.getLong(11).toInt()
    val state = row.getText(9)
    val reason = row.text(10)
    val isOver = state == WITHHELD || state == UNCONFIRMED
    val over = if (isOver) OverReason.entries.firstOrNull { it.name == reason } else null
    val unreadable = (isOver && over == null) || (state == REJECTED && reason == null)
    val status =
      when (state) {
        FAILED -> ReceiptStatus.Failed
        REJECTED -> reason?.let(ReceiptStatus::Rejected) ?: ReceiptStatus.Failed
        WITHHELD -> over?.let(ReceiptStatus::Withheld) ?: ReceiptStatus.Failed
        UNCONFIRMED -> over?.let(ReceiptStatus::Unconfirmed) ?: ReceiptStatus.Failed
        else -> if (attempts > 0 || row.long(12) != null) ReceiptStatus.Uncertain else ReceiptStatus.Saved
      }
    return StoredOperation(
      id = id,
      env = EnvironmentId(row.getText(1)),
      thread = ThreadId(row.getText(2)),
      gen = row.getLong(3),
      kind = row.text(4)?.let { id -> CommandWire.readMessage(row.getText(8), row.getLong(13))?.let { OperationKind.Message(id, row.getText(5), row.long(6), it) } } ?: OperationKind.ImportedControl,
      commandId = row.getText(7),
      payload = row.getText(8),
      status = status,
      attempts = attempts,
      firstSentAtMs = row.long(12),
      createdAtMs = row.getLong(13),
      order = row.getLong(14),
      unreadable = if (unreadable) Unreadable(reason) else null,
      isControl = row.getLong(15) != 0L,
      shown = row.blob(16),
    )
  }
}

private const val PENDING = "Pending"
private const val FAILED = "Failed"
private const val REJECTED = "Rejected"
private const val WITHHELD = "Withheld"
private const val UNCONFIRMED = "Unconfirmed"

private fun statusColumn(status: ReceiptStatus.Progress): String =
  when (status) {
    ReceiptStatus.Failed -> FAILED
    is ReceiptStatus.Rejected -> REJECTED
    else -> PENDING
  }

/** How the one import of the old app's data ended. Unreadable shows a notice on every start until it is seen. */
internal enum class LegacyMarker(val code: Long) {
  Done(1),
  Unreadable(2),
  UnreadableSeen(3);

  companion object {
    fun of(code: Long): LegacyMarker = entries.firstOrNull { it.code == code } ?: Done
  }
}
