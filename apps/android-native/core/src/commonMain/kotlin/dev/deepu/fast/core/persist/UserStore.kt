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
  val routes: List<String> = listOf(origin),
  val preferred: String = origin,
  val nickname: String? = null,
)

/** [text] is null once a send at [revision] cleared it. [sent] is the newest revision that became a submission. */
data class Draft(val revision: Long, val text: String?, val sent: SentRevision?)

data class SentRevision(val revision: Long, val operation: OperationId)

internal class UserStartup(
  val cacheStale: Boolean,
  val floors: GrantFloors,
  val registrations: List<Registration>,
  val staged: List<CredentialRef>,
  val operations: Map<EnvironmentId, List<StoredOperation>>,
  val facts: Map<EnvironmentId, String>,
  val configCaches: Map<EnvironmentId, String>,
  val launchDraft: StoredLaunchDraft?,
)

/**
 * The one new-thread draft of this device. A choice is null where the user picked nothing, so the
 * host's defaults apply. [sent] is the launch exactly as it may have left this device; while it is
 * set, a retry sends that text again with the same ids. A save lands only above the stored [revision].
 */
data class StoredLaunchDraft(
  val revision: Long,
  val environment: String?,
  val project: String?,
  val scratch: Boolean,
  val instanceId: String?,
  val model: String?,
  val lastInstanceId: String?,
  val lastModel: String?,
  val runtime: String?,
  val plan: Boolean?,
  val workspace: String?,
  val text: String,
  val threadId: String,
  val commandId: String,
  val messageId: String,
  val sent: String?,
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
 * [OperationKind.UnreadableControl] and, for a decision, [shown] as the outbox stored it.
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
        Migration(4, listOf("ALTER TABLE registrations ADD COLUMN facts TEXT")),
        Migration(
          5,
          listOf(
            "ALTER TABLE registrations ADD COLUMN routes TEXT",
            "ALTER TABLE registrations ADD COLUMN preferred TEXT",
          ),
        ),
        Migration(
          6,
          listOf(
            "CREATE TABLE launch_draft(slot INTEGER PRIMARY KEY CHECK (slot = 1), revision INTEGER NOT NULL, env TEXT, project TEXT, scratch INTEGER NOT NULL, instance TEXT, model TEXT, runtime TEXT, plan INTEGER, workspace TEXT, text TEXT NOT NULL, thread TEXT NOT NULL, command TEXT NOT NULL, message TEXT NOT NULL, sent TEXT)"
          ),
        ),
        Migration(7, listOf("ALTER TABLE registrations ADD COLUMN nickname TEXT")),
        Migration(8, listOf("ALTER TABLE launch_draft ADD COLUMN last_instance TEXT", "ALTER TABLE launch_draft ADD COLUMN last_model TEXT")),
        Migration(9, listOf("ALTER TABLE registrations ADD COLUMN config_cache TEXT")),
      )

    private const val NEXT_GEN = "next_gen"
    private const val LAUNCH_DRAFT_COLUMNS = "revision, env, project, scratch, instance, model, runtime, plan, workspace, text, thread, command, message, sent, last_instance, last_model"
    private const val CACHE_STALE = "cache_stale"
    private const val OPERATION_COLUMNS =
      "op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, reason, attempts, first_sent_at, created_at, seq, control, shown"

    internal suspend fun open(driver: SQLiteDriver, path: String, dispatcher: CoroutineDispatcher): Pair<UserStore, UserStartup> {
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
        sql.queryOne("PRAGMA journal_size_limit=${CacheStore.WAL_KEPT_BYTES}") {}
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

  private val registered = AtomicReference<List<Registration>?>(null)

  private suspend fun <T> onStore(block: Sql.() -> T): T = withContext(dispatcher) { sql.block() }

  private suspend fun <T> changingRegistrations(block: Sql.() -> T): T {
    registered.store(null)
    return onStore {
      try {
        block()
      } finally {
        registered.store(null)
      }
    }
  }

  private fun Sql.registeredHosts(): List<Registration> = registered.load() ?: allRegistrations().also { registered.store(it) }

  private suspend fun <T> through(grant: GrantLease, write: Sql.() -> T): T =
    onStore {
      transaction {
        if (!holds(grant)) throw GrantRevoked(grant.owner)
        write()
      }
    }

  private suspend fun <T> recording(grant: GrantLease, write: Sql.() -> T): T =
    withContext(NonCancellable) {
      onStore {
        transaction {
          if (!registered(grant.owner)) throw GrantRevoked(grant.owner)
          write()
        }
      }
    }

  suspend fun registrations(): List<Registration> = registered.load() ?: onStore { registeredHosts() }

  private fun readStartup(): UserStartup {
    val meta = sql.query("SELECT key, value FROM meta") { it.getText(0) to it.getLong(1) }.toMap()
    val (registrations, facts, configCaches) = sql.startupRegistrations()
    val staged = sql.query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) }
    val operations = HashMap<EnvironmentId, List<StoredOperation>>(registrations.size * 2)
    if (registrations.isNotEmpty()) {
      for (reg in registrations) operations[reg.owner.env] = emptyList()
      sql.query("SELECT $OPERATION_COLUMNS FROM outbox ORDER BY seq", row = ::operation).forEach { op ->
        val held = operations[op.env]
        val list = if (held is ArrayList<StoredOperation>) held else ArrayList<StoredOperation>(4).also { operations[op.env] = it }
        list.add(op)
      }
    }
    return UserStartup(
      cacheStale = CACHE_STALE in meta,
      floors = GrantFloors(registrations.associate { it.owner.env to it.owner.gen }, meta[NEXT_GEN] ?: 1L),
      registrations = registrations,
      staged = staged,
      operations = operations,
      facts = facts,
      configCaches = configCaches,
      launchDraft = sql.queryOne("SELECT $LAUNCH_DRAFT_COLUMNS FROM launch_draft", row = ::launchDraft),
    )
  }

  private fun Sql.startupRegistrations(): Triple<List<Registration>, Map<EnvironmentId, String>, Map<EnvironmentId, String>> {
    val regs = ArrayList<Registration>()
    var facts: HashMap<EnvironmentId, String>? = null
    var caches: HashMap<EnvironmentId, String>? = null
    query("SELECT env, gen, label, origin, descriptor, credential, added_at, routes, preferred, nickname, facts, config_cache FROM registrations ORDER BY added_at, env") { row ->
      val reg = registration(row)
      regs.add(reg)
      if (!row.isNull(10)) {
        val map = facts ?: HashMap<EnvironmentId, String>().also { facts = it }
        map[reg.owner.env] = row.getText(10)
      }
      if (!row.isNull(11)) {
        val map = caches ?: HashMap<EnvironmentId, String>().also { caches = it }
        map[reg.owner.env] = row.getText(11)
      }
    }
    registered.store(regs)
    return Triple(regs, facts ?: emptyMap(), caches ?: emptyMap())
  }

  internal suspend fun launchDraft(): StoredLaunchDraft? = onStore { queryOne("SELECT $LAUNCH_DRAFT_COLUMNS FROM launch_draft", row = ::launchDraft) }

  /** True once [draft] is what is stored. A late save of an older revision changes nothing and is false; one revision is only ever one draft. */
  internal suspend fun saveLaunchDraft(draft: StoredLaunchDraft): Boolean = onStore { storeLaunchDraft(draft) }

  /** The host facts last stored for [env], as their wire text. They outlive pairing again and go with the registration. */
  suspend fun facts(env: EnvironmentId): String? = onStore { queryOne("SELECT facts FROM registrations WHERE env = ?", env.value) { it.text(0) } }

  /** Stores [facts] for [owner] only while it is still the environment's registration. */
  suspend fun saveFacts(owner: Owner, facts: String): Boolean = onStore { update("UPDATE registrations SET facts = ? WHERE env = ? AND gen = ?", facts, owner.env.value, owner.gen) > 0 }

  internal suspend fun saveConfigCache(owner: Owner, configCache: String): Boolean =
    onStore { update("UPDATE registrations SET config_cache = ? WHERE env = ? AND gen = ?", configCache, owner.env.value, owner.gen) > 0 }

  internal suspend fun saveFactsAndConfigCache(owner: Owner, facts: String, configCache: String?): Boolean =
    onStore { update("UPDATE registrations SET facts = ?, config_cache = ? WHERE env = ? AND gen = ?", facts, configCache, owner.env.value, owner.gen) > 0 }

  suspend fun registration(env: EnvironmentId): Registration? =
    registered.load()?.firstOrNull { it.owner.env == env } ?: onStore { registeredHosts().firstOrNull { it.owner.env == env } }

  internal suspend fun saveRoutes(owner: Owner, routes: List<String>, preferred: String) {
    require(preferred in routes && routes.none { '\n' in it })
    changingRegistrations {
      if (update("UPDATE registrations SET routes = ?, preferred = ? WHERE env = ? AND gen = ?", routes.joinToString("\n"), preferred, owner.env.value, owner.gen) != 1) {
        throw GrantRevoked(owner)
      }
    }
  }

  internal suspend fun saveNickname(env: EnvironmentId, nickname: String?) {
    changingRegistrations { exec("UPDATE registrations SET nickname = ? WHERE env = ?", nickname, env.value) }
  }

  internal suspend fun stageCredential(ref: CredentialRef) = onStore { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", ref.key) }

  internal suspend fun commitRegistration(env: EnvironmentId, label: String, origin: String, descriptor: String, credential: CredentialRef, nowMs: Long): Registration =
    changingRegistrations {
      transaction {
        val previous = registrationOf(env)
        val gen = allocateGen()
        exec(
          "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env) DO UPDATE SET gen = excluded.gen, label = excluded.label, origin = excluded.origin, descriptor = excluded.descriptor, credential = excluded.credential, routes = NULL, preferred = NULL, config_cache = NULL",
          env.value, gen, label, origin, descriptor, credential.key, nowMs,
        )
        exec("DELETE FROM orphan_credentials WHERE credential = ?", credential.key)
        if (previous != null && previous.credential != credential) exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", previous.credential.key)
        Registration(Owner(env, gen), label, origin, descriptor, credential, previous?.addedAtMs ?: nowMs, nickname = previous?.nickname)
      }
    }

  internal suspend fun stagedRefs(): List<CredentialRef> = onStore { query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) } }

  internal suspend fun unstage(ref: CredentialRef) = onStore { exec("DELETE FROM orphan_credentials WHERE credential = ?", ref.key) }

  /** Forgets [env]'s registration, drafts and outbox at once, storing [launch] in place of a launch draft that was on it. */
  internal suspend fun forget(env: EnvironmentId, launch: StoredLaunchDraft? = null): Long =
    changingRegistrations {
      transaction {
        val registration = registrationOf(env)
        if (launch != null) storeLaunchDraft(launch)
        exec("DELETE FROM registrations WHERE env = ?", env.value)
        exec("DELETE FROM drafts WHERE env = ?", env.value)
        exec("DELETE FROM outbox WHERE env = ?", env.value)
        registration?.credential?.also { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", it.key) }
        unallocatedGen()
      }
    }

  internal val cacheStale: CacheStaleFlag =
    object : CacheStaleFlag {
      override suspend fun raise() = onStore { exec("INSERT INTO meta(key, value) VALUES (?, 1) ON CONFLICT(key) DO NOTHING", CACHE_STALE) }

      override suspend fun lower() = onStore { exec("DELETE FROM meta WHERE key = ?", CACHE_STALE) }
    }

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

  suspend fun close() =
    withContext(dispatcher + NonCancellable) {
      registered.store(null)
      sql.close()
    }

  private fun Sql.withheld(id: OperationId, reason: OverReason) = exec("UPDATE outbox SET status = '$WITHHELD', reason = ? WHERE op = ?", reason.name, id.value)

  private fun Sql.holds(grant: GrantLease): Boolean = grant.isCurrent && registered(grant.owner)

  private fun Sql.registered(owner: Owner): Boolean = queryOne("SELECT 1 FROM registrations WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { true } ?: false

  private fun Sql.allRegistrations(): List<Registration> =
    query("SELECT env, gen, label, origin, descriptor, credential, added_at, routes, preferred, nickname FROM registrations ORDER BY added_at, env", row = ::registration)

  private fun Sql.nextOrder(): Long = queryOne("SELECT COALESCE(MAX(seq), 0) + 1 FROM outbox") { it.getLong(0) } ?: 1L

  private fun Sql.unallocatedGen(): Long = queryOne("SELECT value FROM meta WHERE key = ?", NEXT_GEN) { it.getLong(0) } ?: 1L

  private fun Sql.allocateGen(): Long {
    val gen = unallocatedGen()
    exec("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", NEXT_GEN, gen + 1)
    return gen
  }

  private fun Sql.registrationOf(env: EnvironmentId): Registration? =
    queryOne("SELECT env, gen, label, origin, descriptor, credential, added_at, routes, preferred, nickname FROM registrations WHERE env = ?", env.value, row = ::registration)

  private fun Sql.operationOf(id: OperationId): StoredOperation? = queryOne("SELECT $OPERATION_COLUMNS FROM outbox WHERE op = ?", id.value, row = ::operation)

  private fun Sql.storeLaunchDraft(draft: StoredLaunchDraft): Boolean =
    update(
      "INSERT INTO launch_draft(slot, $LAUNCH_DRAFT_COLUMNS) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(slot) DO UPDATE SET revision = excluded.revision, env = excluded.env, project = excluded.project, scratch = excluded.scratch, instance = excluded.instance, model = excluded.model, runtime = excluded.runtime, plan = excluded.plan, workspace = excluded.workspace, text = excluded.text, thread = excluded.thread, command = excluded.command, message = excluded.message, sent = excluded.sent, last_instance = excluded.last_instance, last_model = excluded.last_model WHERE excluded.revision >= launch_draft.revision",
      draft.revision, draft.environment, draft.project, draft.scratch, draft.instanceId, draft.model, draft.runtime, draft.plan, draft.workspace,
      draft.text, draft.threadId, draft.commandId, draft.messageId, draft.sent, draft.lastInstanceId, draft.lastModel,
    ) > 0

  private fun launchDraft(row: SQLiteStatement) =
    StoredLaunchDraft(
      revision = row.getLong(0),
      environment = row.text(1),
      project = row.text(2),
      scratch = row.getLong(3) != 0L,
      instanceId = row.text(4),
      model = row.text(5),
      runtime = row.text(6),
      plan = row.long(7)?.let { it != 0L },
      workspace = row.text(8),
      text = row.getText(9),
      threadId = row.getText(10),
      commandId = row.getText(11),
      messageId = row.getText(12),
      sent = row.text(13),
      lastInstanceId = row.text(14),
      lastModel = row.text(15),
    )

  private fun registration(row: SQLiteStatement) =
    Registration(
      Owner(EnvironmentId(row.getText(0)), row.getLong(1)), row.getText(2), row.getText(3), row.getText(4), CredentialRef(row.getText(5)), row.getLong(6),
      if (row.isNull(7)) listOf(row.getText(3)) else row.getText(7).split('\n'),
      if (row.isNull(8)) row.getText(3) else row.getText(8),
      if (row.isNull(9)) null else row.getText(9),
    )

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
      kind = row.text(4)?.let { id -> CommandWire.readMessage(row.getText(8), row.getLong(13))?.let { OperationKind.Message(id, row.getText(5), it) } } ?: OperationKind.UnreadableControl,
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
