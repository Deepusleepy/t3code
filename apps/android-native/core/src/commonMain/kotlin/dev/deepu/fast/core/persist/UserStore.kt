package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.SharedImage
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.routesPairedAt
import dev.deepu.fast.core.domain.QueuedEdit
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

internal val Registration.connectOnly get() = credential.key.startsWith("connect.")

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
  val hasFacts: Set<EnvironmentId>,
  val configCaches: Map<EnvironmentId, String>,
  val launchDrafts: List<StoredLaunchDraft>,
  val launchLast: StoredLaunchLast?,
  val threadActions: List<Blob>,
  val queuedEdits: Map<ThreadRef, QueuedEdit>,
  val queuesFollowUps: Boolean,
  val hasConnectSelections: Boolean = false,
)

/**
 * One new thread this device has not handed to a host yet. A choice is null where the user picked nothing, so the host's
 * defaults apply. [sent] is the launch exactly as it may have left this device; while it is set, a retry sends that text again
 * with the same ids. [images] is how many images wait in it; it is read, never saved.
 */
data class StoredLaunchDraft(
  val id: String,
  val environment: String?,
  val project: String?,
  val scratch: Boolean,
  val instanceId: String?,
  val model: String?,
  val runtime: String?,
  val plan: Boolean?,
  val workspace: String?,
  /** The branch the user picked for a new worktree to start from. */
  val base: String?,
  val text: String,
  val threadId: String,
  val commandId: String,
  val messageId: String,
  val sent: String?,
  /** The draft lost its host, so it goes nowhere until the user picks one. */
  val needsHost: Boolean,
  /** The host refused a launch with these ids, so what it made of them is unknown. */
  val tried: Boolean,
  /** The user threw it away and may still take that back. */
  val thrown: Boolean,
  val touchedAtMs: Long,
  val images: Int = 0,
  val options: String? = null,
)

/** Where the last new thread was made or placed, and the model last picked. The next one starts there. */
data class StoredLaunchLast(val environment: String?, val project: String?, val scratch: Boolean, val instanceId: String?, val model: String?, val options: String? = null)

/** What this device stored of one share from another app: its text in [draft], and the images at the places [images] of it. */
data class StoredShare(val draft: String, val images: Set<Int>)

/** Files a forgotten host left: the one at [name], or with [fetched] every download whose name starts with it. */
internal data class ForgottenFiles(val name: String, val fetched: Boolean)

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
  /** A message the host refused one of its images for. It waits for a tap and never uploads on its own. */
  val uploadRefused: Boolean = false,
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
  /** Composer images the message takes, which move to it in the same commit. */
  val images: List<String> = emptyList(),
  val shown: Blob? = null,
)

/** A launch the host made from [draft]: the draft images that went up as [uploadIds] now belong to its first message [messageId] on [env], in that order. */
class LaunchClaim(val draft: String, val env: EnvironmentId, val messageId: String, val uploadIds: List<String>)

/** A host's id for an image this device uploaded, and when. */
internal class StoredUpload(val env: EnvironmentId, val id: String, val atMs: Long)

internal class StoredImage(val image: LocalImage, val upload: StoredUpload?)

internal class SelectionWithdrawn : kotlin.coroutines.cancellation.CancellationException()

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
        Migration(
          9,
          listOf(
            "CREATE TABLE images(id TEXT PRIMARY KEY, kind INTEGER NOT NULL CHECK (kind IN (0, 1, 2)), env TEXT, key TEXT NOT NULL, ord INTEGER NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL, path TEXT NOT NULL, thumb TEXT NOT NULL, upload_env TEXT, upload_id TEXT, uploaded_at INTEGER, created_at INTEGER NOT NULL, CHECK ((kind = 1) = (env IS NULL)), CHECK ((upload_id IS NULL) = (upload_env IS NULL) AND (upload_id IS NULL) = (uploaded_at IS NULL))) WITHOUT ROWID",
            "CREATE INDEX images_slot ON images(kind, env, key, ord)",
            "ALTER TABLE outbox ADD COLUMN upload_refused INTEGER NOT NULL DEFAULT 0",
          ),
        ),
        Migration(10, listOf("ALTER TABLE registrations ADD COLUMN config_cache TEXT")),
        Migration(
          11,
          listOf(
            "ALTER TABLE launch_draft ADD COLUMN needs_host INTEGER NOT NULL DEFAULT 0",
            "CREATE TABLE forgotten_files(name TEXT NOT NULL, fetched INTEGER NOT NULL, PRIMARY KEY(name, fetched)) WITHOUT ROWID",
          ),
        ),
        Migration(12, listOf("CREATE TABLE kept_actions(seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, env TEXT NOT NULL, action BLOB NOT NULL)")),
        Migration(13, manyLaunchDrafts()),
        Migration(14, listOf("ALTER TABLE launch_drafts ADD COLUMN base TEXT")),
        Migration(15, listOf("CREATE TABLE queued_edits(env TEXT NOT NULL, thread TEXT NOT NULL, run TEXT NOT NULL, text TEXT NOT NULL, dropped TEXT NOT NULL, PRIMARY KEY(env, thread)) WITHOUT ROWID")),
        Migration(16, listOf("ALTER TABLE launch_drafts ADD COLUMN options TEXT", "ALTER TABLE launch_last ADD COLUMN options TEXT")),
        Migration(
          17,
          listOf(
            "CREATE INDEX IF NOT EXISTS outbox_env_msg ON outbox(env, message_id) WHERE message_id IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS images_sent_age ON images(created_at DESC, ord DESC) WHERE kind = 2",
            "CREATE INDEX IF NOT EXISTS images_env ON images(env) WHERE env IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS images_upload_env ON images(upload_env) WHERE upload_env IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS kept_actions_env ON kept_actions(env)",
            "CREATE INDEX IF NOT EXISTS launch_drafts_touched ON launch_drafts(touched_at, id)",
            "CREATE INDEX IF NOT EXISTS launch_drafts_env ON launch_drafts(env) WHERE env IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS launch_shares_at ON launch_shares(at)",
          ),
        ),
      )

    private fun resumePrefix(env: EnvironmentId) = "resume:${env.value.length}:${env.value}:"
    internal fun resumeKey(env: EnvironmentId, marker: String) = resumePrefix(env) + marker

    private fun <T> selections(driver: SQLiteDriver, path: String, block: Sql.() -> T): T =
      Sql(driver.open(path)).use { db ->
        db.queryOne("PRAGMA busy_timeout=2000") {}
        db.queryOne("PRAGMA journal_mode=WAL") {}
        db.block()
      }

    fun clearConnectSelections(driver: SQLiteDriver, path: String) = selections(driver, path) { clearSelections() }

    fun removeConnectSelections(driver: SQLiteDriver, path: String, stale: Map<String, Long>) {
      if (stale.isNotEmpty()) selections(driver, path) { removeSelections(stale) }
    }

    fun connectSelections(driver: SQLiteDriver, path: String): Map<String, Long> = selections(driver, path) { readSelections() }

    private fun Sql.clearSelections() = exec("DELETE FROM meta WHERE key GLOB 'resume:*'")

    private fun Sql.removeSelections(stale: Map<String, Long>) {
      if (stale.isEmpty()) return
      transaction {
        for ((key, value) in stale) exec("DELETE FROM meta WHERE key GLOB 'resume:*' AND key = ? AND value = ?", key, value)
      }
    }

    private fun Sql.readSelections() = query("SELECT key, value FROM meta WHERE key GLOB 'resume:*'") {
      it.getText(0) to it.getLong(1)
    }.toMap()

    internal fun selected(selections: Map<String, Long>, env: EnvironmentId, marker: String, linkedAt: Long) =
      selections[resumeKey(env, marker)]?.let { it == 0L || it == linkedAt } == true

    private const val NEXT_GEN = "next_gen"

    private const val LAUNCH_DRAFT_COLUMNS = "id, env, project, scratch, instance, model, runtime, plan, workspace, text, thread, command, message, sent, needs_host, tried, thrown, touched_at"

    /**
     * The one launch draft becomes a draft of its own among many. What arrived while its launch was out waited beside it under
     * the key 'kept'; that becomes a second draft in the same place, or joins the first when no launch is out.
     */
    private fun manyLaunchDrafts(): List<String> {
      val newId = "lower(hex(randomblob(16)))"
      val now = "CAST(strftime('%s', 'now') AS INTEGER) * 1000"
      val kept = "EXISTS (SELECT 1 FROM images WHERE kind = 1 AND key = 'kept')"
      val blank = "trim(text, ' ' || char(9, 10, 13)) = ''"
      return listOf(
        "CREATE TABLE launch_drafts(id TEXT PRIMARY KEY, env TEXT, project TEXT, scratch INTEGER NOT NULL, instance TEXT, model TEXT, runtime TEXT, plan INTEGER, workspace TEXT, text TEXT NOT NULL, thread TEXT NOT NULL, command TEXT NOT NULL, message TEXT NOT NULL, sent TEXT, needs_host INTEGER NOT NULL, tried INTEGER NOT NULL, thrown INTEGER NOT NULL, touched_at INTEGER NOT NULL) WITHOUT ROWID",
        "CREATE TABLE launch_shares(share TEXT NOT NULL, part INTEGER NOT NULL, draft TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(share, part)) WITHOUT ROWID",
        "CREATE TABLE launch_last(slot INTEGER PRIMARY KEY CHECK (slot = 1), env TEXT, project TEXT, scratch INTEGER NOT NULL, instance TEXT, model TEXT)",
        "INSERT OR IGNORE INTO launch_draft(slot, revision, scratch, text, thread, command, message, needs_host) SELECT 1, 0, 0, '', $newId, $newId, $newId, 0 WHERE EXISTS (SELECT 1 FROM images WHERE kind = 1)",
        "INSERT INTO launch_last(slot, env, project, scratch, instance, model) SELECT 1, env, project, scratch, last_instance, last_model FROM launch_draft",
        "INSERT INTO launch_drafts($LAUNCH_DRAFT_COLUMNS) SELECT $newId, env, project, scratch, NULL, NULL, NULL, NULL, NULL, text, $newId, $newId, $newId, NULL, 0, 0, 0, $now FROM launch_draft WHERE sent IS NOT NULL AND (NOT $blank OR $kept)",
        "UPDATE images SET key = (SELECT id FROM launch_drafts) WHERE kind = 1 AND key = 'kept' AND EXISTS (SELECT 1 FROM launch_drafts)",
        "UPDATE images SET key = '', ord = ord + (SELECT COALESCE(MAX(ord), -1) + 1 FROM images WHERE kind = 1 AND key = '') WHERE kind = 1 AND key = 'kept'",
        "INSERT INTO launch_drafts($LAUNCH_DRAFT_COLUMNS) SELECT thread, env, project, scratch, instance, model, runtime, plan, workspace, CASE WHEN sent IS NULL THEN text ELSE '' END, thread, command, message, sent, needs_host, 0, 0, $now FROM launch_draft WHERE sent IS NOT NULL OR NOT $blank OR EXISTS (SELECT 1 FROM images WHERE kind = 1 AND key = '')",
        "UPDATE images SET key = (SELECT thread FROM launch_draft) WHERE kind = 1 AND key = ''",
        "DROP TABLE launch_draft",
      )
    }

    private const val CACHE_STALE = "cache_stale"
    private const val REGISTRATION_COLUMNS = "env, gen, label, origin, descriptor, credential, added_at, routes, preferred, nickname"
    private const val LONG_IN_REGISTRATION = "label, descriptor, nickname"
    private const val QUEUES_FOLLOW_UPS = "queues_follow_ups"
    private val CONNECT_TABLES = listOf("drafts", "outbox", "images", "queued_edits")
    private const val DROPPED_SEPARATOR = "\n"
    private const val OPERATION_COLUMNS =
      "op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, reason, attempts, first_sent_at, created_at, seq, control, shown, upload_refused"
    private const val LONG_IN_OPERATION = "text, payload, reason, shown"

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
        sql.script("PRAGMA cache_size=-512")
        sql.script("PRAGMA synchronous=FULL")
        sql.queryOne("PRAGMA wal_autocheckpoint=64") {}
        sql.queryOne("PRAGMA journal_size_limit=524288") {}
        val version = sql.queryOne("PRAGMA user_version") { it.getLong(0).toInt() } ?: 0
        if (sql.queryOne("PRAGMA journal_mode") { it.getText(0) }?.equals("wal", ignoreCase = true) != true) {
          sql.queryOne("PRAGMA journal_mode=WAL") {}
        }
        sql.migrate(migrations, version)
        return sql
      } catch (failure: Throwable) {
        runCatching { sql.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
      }
    }
  }

  private val firstGenerationAfterForget = mutableMapOf<EnvironmentId, Long>()
  private val registered = AtomicReference<List<Registration>?>(null)

  private suspend fun <T> onStore(block: Sql.() -> T): T = withContext(dispatcher) { sql.block() }

  suspend fun connectSelections() = onStore { readSelections() }

  suspend fun removeConnectSelections(stale: Map<String, Long>) = onStore { removeSelections(stale) }

  suspend fun clearConnectSelections() = onStore { clearSelections() }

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
    val hosts = sql.queryWhole("$REGISTRATION_COLUMNS, facts IS NOT NULL, config_cache", "$LONG_IN_REGISTRATION, config_cache", "registrations ORDER BY added_at, env") { Triple(registration(it), it.getLong(10) != 0L, it.text(11)) }
    val registrations = hosts.map { it.first }
    val missingResumes = registrations.mapNotNull { host ->
      if (!host.connectOnly) null else resumeKey(host.owner.env, host.credential.key).takeIf { it !in meta }
    }
    if (missingResumes.isNotEmpty()) {
      sql.transaction {
        for (key in missingResumes) exec("INSERT OR IGNORE INTO meta(key, value) VALUES (?, 0)", key)
      }
    }
    registered.store(registrations)
    val operations = sql.queryWhole(OPERATION_COLUMNS, LONG_IN_OPERATION, "outbox WHERE typeof(env) = 'text' ORDER BY seq", row = ::operation).groupBy { it.env }
    return UserStartup(
      cacheStale = CACHE_STALE in meta,
      floors = GrantFloors(registrations.associate { it.owner.env to it.owner.gen }, meta[NEXT_GEN] ?: 1L),
      registrations = registrations,
      staged = sql.stagedRefs(),
      operations = registrations.associate { it.owner.env to operations[it.owner.env].orEmpty() },
      hasFacts = hosts.mapNotNullTo(HashSet()) { (host, present) -> host.owner.env.takeIf { present } },
      configCaches = hosts.mapNotNull { (host, _, cache) -> cache?.let { host.owner.env to it } }.toMap(),
      launchDrafts = sql.launchDrafts(),
      launchLast = sql.queryOne("SELECT env, project, scratch, instance, model, options FROM launch_last") { StoredLaunchLast(it.text(0), it.text(1), it.getLong(2) != 0L, it.text(3), it.text(4), it.text(5)) },
      threadActions = sql.queryWhole("action", "action", "kept_actions ORDER BY seq") { Blob.adopt(it.getBlob(0)) },
      queuedEdits = sql.queuedEdits("typeof(env) = 'text'"),
      queuesFollowUps = QUEUES_FOLLOW_UPS in meta,
      hasConnectSelections = missingResumes.isNotEmpty() || meta.keys.any { it.startsWith("resume:") },
    )
  }

  internal suspend fun keepThreadAction(id: String, owner: Owner, action: Blob): Boolean =
    onStore {
      if (owner.gen < (firstGenerationAfterForget[owner.env] ?: 0L)) return@onStore false
      update("INSERT OR REPLACE INTO kept_actions(id, env, action) SELECT ?, env, ? FROM registrations WHERE env = ?", id, action, owner.env.value) > 0
    }

  private fun Sql.queuedEdits(where: String, vararg args: String) =
    queryWhole("env, thread, run, text, dropped", "text, dropped", "queued_edits WHERE $where", *args) {
      val dropped = it.getText(4).split(DROPPED_SEPARATOR).filterTo(LinkedHashSet(), String::isNotEmpty)
      ThreadRef(EnvironmentId(it.getText(0)), ThreadId(it.getText(1))) to QueuedEdit(RunId(it.getText(2)), it.getText(3), dropped)
    }.toMap()

  internal suspend fun queuedEdits(env: EnvironmentId) = onStore { queuedEdits("env = ?", env.value) }

  internal suspend fun keepQueuedEdit(ref: ThreadRef, edit: QueuedEdit?) =
    onStore {
      if (edit == null) {
        exec("DELETE FROM queued_edits WHERE env = ? AND thread = ?", ref.environmentId.value, ref.threadId.value)
      } else {
        exec(
          "INSERT OR REPLACE INTO queued_edits(env, thread, run, text, dropped) SELECT env, ?, ?, ?, ? FROM registrations WHERE env = ?",
          ref.threadId.value, edit.run.value, edit.text, edit.dropped.joinToString(DROPPED_SEPARATOR), ref.environmentId.value,
        )
      }
    }

  internal suspend fun queuesFollowUps(queues: Boolean) =
    onStore {
      if (queues) exec("INSERT INTO meta(key, value) VALUES (?, 1) ON CONFLICT(key) DO NOTHING", QUEUES_FOLLOW_UPS) else exec("DELETE FROM meta WHERE key = ?", QUEUES_FOLLOW_UPS)
    }

  internal suspend fun dropThreadActions(ids: List<String>) = onStore {
    if (ids.isNotEmpty()) transaction { for (id in ids) exec("DELETE FROM kept_actions WHERE id = ?", id) }
  }


  /** Stores [draft], and in the same commit that the text of each of [shares] is in it. */
  internal suspend fun saveLaunchDraft(draft: StoredLaunchDraft, shares: Set<String> = emptySet()) =
    onStore {
      if (shares.isEmpty()) storeLaunchDraft(draft)
      else transaction {
        storeLaunchDraft(draft)
        for (share in shares) storeShare(share, SHARED_TEXT, draft.id, draft.touchedAtMs)
      }
    }

  /** What is stored of the share [id]. It is known for a while after its draft is gone, since the system may hand the share over again. */
  internal suspend fun shared(id: String): StoredShare? =
    onStore {
      val parts = query("SELECT part, draft FROM launch_shares WHERE share = ?", id) { it.getLong(0).toInt() to it.getText(1) }
      val home = parts.firstOrNull { it.first == SHARED_TEXT } ?: return@onStore null
      StoredShare(home.second, parts.mapNotNullTo(HashSet()) { (part) -> part.takeIf { it != SHARED_TEXT } })
    }

  private fun Sql.storeShare(share: String, part: Int, draft: String, atMs: Long) {
    exec("DELETE FROM launch_shares WHERE at < ?", atMs - SHARES_KNOWN_MS)
    exec("INSERT OR IGNORE INTO launch_shares(share, part, draft, at) VALUES (?, ?, ?, ?)", share, part, draft, atMs)
  }

  internal suspend fun saveLaunchLast(last: StoredLaunchLast) =
    onStore { exec("INSERT OR REPLACE INTO launch_last(slot, env, project, scratch, instance, model, options) VALUES (1, ?, ?, ?, ?, ?, ?)", last.environment, last.project, last.scratch, last.instanceId, last.model, last.options) }

  /** Records only that the user threw [draft] away or took that back, and touches nothing else of it. */
  internal suspend fun markThrown(draft: String, thrown: Boolean) = onStore { exec("UPDATE launch_drafts SET thrown = ? WHERE id = ?", thrown, draft) }

  internal suspend fun dropLaunchDraft(draft: String) =
    onStore {
      transaction {
        exec("DELETE FROM images WHERE kind = $LAUNCH AND key = ?", draft)
        exec("DELETE FROM launch_drafts WHERE id = ?", draft)
      }
    }

  /**
   * The host made the thread of [draft], so it is no draft any more, and the images [claim] names move to its first message in
   * the same commit. Images the launch did not take move to [rest], which is stored when there are any. Gives how many there were.
   */
  internal suspend fun launched(draft: String, claim: LaunchClaim?, rest: StoredLaunchDraft): Int =
    onStore {
      transaction {
        if (claim != null) claimLaunch(claim)
        val left = update("UPDATE images SET key = ? WHERE kind = $LAUNCH AND key = ?", rest.id, draft)
        if (left > 0) storeLaunchDraft(rest)
        exec("DELETE FROM launch_drafts WHERE id = ?", draft)
        left
      }
    }

  /** The host facts last stored for [env], as their wire text. They outlive pairing again and go with the registration. */
  suspend fun facts(env: EnvironmentId): String? = onStore { queryWhole("facts", "facts", "registrations WHERE env = ?", env.value) { it.text(0) }.firstOrNull() }

  internal suspend fun saveConfigCache(owner: Owner, configCache: String?): Boolean =
    onStore { update("UPDATE registrations SET config_cache = ? WHERE env = ? AND gen = ?", configCache, owner.env.value, owner.gen) > 0 }

  /** Stores [facts] and the digest that describes them for [owner], only while it is still the environment's registration. */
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

  internal suspend fun selectConnect(owner: Owner, marker: String?, linkedAt: Long?, resumeOnly: Boolean = false) = onStore {
    transaction {
      if (!registered(owner)) throw GrantRevoked(owner)
      if (resumeOnly) {
        val key = resumeKey(owner.env, checkNotNull(marker))
        val selected = queryOne("SELECT value FROM meta WHERE key = ?", key) { it.getLong(0) }
        if (selected == null || selected != 0L && selected != linkedAt) throw SelectionWithdrawn()
      }
      removeSelection(owner.env)
      if (marker != null) exec("INSERT INTO meta(key, value) VALUES (?, ?)", resumeKey(owner.env, marker), checkNotNull(linkedAt))
    }
  }

  private fun Sql.removeSelection(env: EnvironmentId) {
    val prefix = resumePrefix(env)
    exec("DELETE FROM meta WHERE key >= ? AND key < ?", prefix, prefix.dropLast(1) + ';')
  }

  internal suspend fun suspendConnect(owner: Owner, launches: List<StoredLaunchDraft>) = changingRegistrations {
    transaction {
      val registration = checkNotNull(registrationOf(owner.env))
      check(registration.owner == owner && registration.connectOnly)
      removeSelection(owner.env)
      parkConnect(registration, launches)
      unallocatedGen()
    }.also { firstGenerationAfterForget[owner.env] = it }
  }

  private fun Sql.parkConnect(registration: Registration, launches: List<StoredLaunchDraft>) {
    val env = registration.owner.env.value
    launches.forEach { storeLaunchDraft(it) }
    for (table in CONNECT_TABLES) {
      exec("UPDATE $table SET env = CAST(? AS BLOB) WHERE env = ?", registration.credential.key, env)
    }
    exec("UPDATE images SET upload_env = NULL, upload_id = NULL, uploaded_at = NULL WHERE upload_env = ?", env)
    exec("UPDATE launch_drafts SET env = NULL, needs_host = 1 WHERE env = ?", env)
    for (table in listOf("launch_last", "kept_actions", "registrations")) {
      exec("DELETE FROM $table WHERE env = ?", env)
    }
  }

  internal suspend fun stageCredential(ref: CredentialRef) = onStore { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", ref.key) }

  internal suspend fun commitRegistration(env: EnvironmentId, label: String, origin: String, descriptor: String, credential: CredentialRef, nowMs: Long): Registration =
    changingRegistrations {
      transaction {
        val previous = registrationOf(env)
        if (previous?.connectOnly == true && previous.credential == credential) return@transaction previous
        val gen = allocateGen()
        if (credential.key.startsWith("connect.")) {
          check(previous == null)
          for (table in CONNECT_TABLES) {
            exec("UPDATE $table SET env = ? WHERE env = CAST(? AS BLOB)", env.value, credential.key)
          }
        }
        val routes = Origin.parse(origin)?.let { routesPairedAt(it, previous?.routes.orEmpty()) } ?: listOf(origin)
        exec(
          "INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at, routes, preferred) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env) DO UPDATE SET gen = excluded.gen, label = excluded.label, origin = excluded.origin, descriptor = excluded.descriptor, credential = excluded.credential, routes = excluded.routes, preferred = excluded.preferred, config_cache = NULL",
          env.value, gen, label, origin, descriptor, credential.key, nowMs, routes.joinToString("\n"), origin,
        )
        exec("DELETE FROM orphan_credentials WHERE credential = ?", credential.key)
        if (previous != null && previous.credential != credential) exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", previous.credential.key)
        Registration(Owner(env, gen), label, origin, descriptor, credential, previous?.addedAtMs ?: nowMs, routes, origin, previous?.nickname)
      }
    }

  internal suspend fun stagedRefs(): List<CredentialRef> = onStore { stagedRefs() }

  private fun Sql.stagedRefs() = query("SELECT credential FROM orphan_credentials") { CredentialRef(it.getText(0)) }

  internal suspend fun unstage(ref: CredentialRef) = onStore { exec("DELETE FROM orphan_credentials WHERE credential = ?", ref.key) }

  /**
   * Forgets [env]'s registration, drafts, outbox and images at once, storing [launches] in place of the launch drafts that were
   * on it. The same commit lists the files that now belong to nothing, [fetched] telling how its downloads' names start.
   */
  internal suspend fun forget(env: EnvironmentId, launches: List<StoredLaunchDraft> = emptyList(), fetched: ((Registration) -> String)? = null): Long =
    changingRegistrations {
      transaction {
        val registration = registrationOf(env)
        removeSelection(env)
        launches.forEach { storeLaunchDraft(it) }
        exec("DELETE FROM launch_last WHERE env = ?", env.value)
        exec("DELETE FROM registrations WHERE env = ?", env.value)
        exec("DELETE FROM drafts WHERE env = ?", env.value)
        exec("DELETE FROM outbox WHERE env = ?", env.value)
        exec("DELETE FROM kept_actions WHERE env = ?", env.value)
        exec("DELETE FROM queued_edits WHERE env = ?", env.value)
        exec("INSERT OR IGNORE INTO forgotten_files(name, fetched) SELECT path, 0 FROM images WHERE env = ? UNION SELECT thumb, 0 FROM images WHERE env = ?", env.value, env.value)
        if (registration != null && fetched != null) exec("INSERT OR IGNORE INTO forgotten_files(name, fetched) VALUES (?, 1)", fetched(registration))
        exec("DELETE FROM images WHERE env = ?", env.value)
        exec("UPDATE images SET upload_env = NULL, upload_id = NULL, uploaded_at = NULL WHERE upload_env = ?", env.value)
        registration?.credential?.also { exec("INSERT OR IGNORE INTO orphan_credentials(credential) VALUES (?)", it.key) }
        unallocatedGen()
      }.also { firstGenerationAfterForget[env] = it }
    }

  internal val cacheStale: CacheStaleFlag =
    object : CacheStaleFlag {
      override suspend fun raise() = onStore { exec("INSERT INTO meta(key, value) VALUES (?, 1) ON CONFLICT(key) DO NOTHING", CACHE_STALE) }

      override suspend fun lower() = onStore { exec("DELETE FROM meta WHERE key = ?", CACHE_STALE) }
    }

  suspend fun draft(env: EnvironmentId, thread: ThreadId): Draft? =
    onStore {
      queryWhole("revision, text, sent_revision, sent_op", "text", "drafts WHERE env = ? AND thread = ?", env.value, thread.value) { row ->
        Draft(row.getLong(0), row.text(1), row.long(2)?.let { SentRevision(it, OperationId(row.getText(3))) })
      }.firstOrNull()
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
        if (submission.images.isNotEmpty()) {
          val held = submission.images.count { id -> queryOne("SELECT 1 FROM images WHERE id = ? AND kind = $COMPOSER AND env = ? AND key = ?", id, env, thread) { true } != null }
          if (held != submission.images.size) return@transaction SubmitResult.Stale
        }
        exec(
          "INSERT INTO outbox(op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, attempts, first_sent_at, created_at, shown) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '$PENDING', ?, ?, ?, ?)",
          submission.id.value, env, thread, submission.grant.owner.gen, submission.messageId, submission.text, revision, submission.commandId, submission.payload, if (submission.firstAttemptAtMs == null) 0 else 1, submission.firstAttemptAtMs, submission.createdAtMs, submission.shown,
        )
        submission.images.forEachIndexed { index, id ->
          exec("UPDATE images SET kind = $SENT, key = ?, ord = ? WHERE id = ? AND kind = $COMPOSER AND env = ? AND key = ?", submission.messageId, index, id, env, thread)
        }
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
    onStore { queryWhole(OPERATION_COLUMNS, LONG_IN_OPERATION, "outbox WHERE env = ? ORDER BY seq", env.value, row = ::operation) }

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

  internal suspend fun reopen(grant: GrantLease, id: OperationId) = through(grant) { exec("UPDATE outbox SET status = '$PENDING', reason = NULL, attempts = 0, upload_refused = 0 WHERE op = ?", id.value) }

  /** The host refused an image of a message that never left. It stays this way across restarts until [reopen]. */
  internal suspend fun refuseUpload(grant: GrantLease, id: OperationId): Boolean =
    through(grant) { update("UPDATE outbox SET upload_refused = 1 WHERE op = ? AND status = '$PENDING' AND attempts = 0 AND first_sent_at IS NULL", id.value) > 0 }

  internal suspend fun requeue(grant: GrantLease, id: OperationId, commandId: String, payload: String): Long =
    through(grant) {
      val order = nextOrder()
      exec("UPDATE outbox SET seq = ?, command_id = ?, payload = ?, status = '$PENDING', reason = NULL, attempts = 0, first_sent_at = NULL, upload_refused = 0 WHERE op = ?", order, commandId, payload, id.value)
      order
    }

  internal suspend fun confirmMessage(grant: GrantLease, id: OperationId): Long? =
    through(grant) {
      val order = nextOrder()
      if (update("UPDATE outbox SET gen = ?, seq = ? WHERE op = ? AND message_id IS NOT NULL", grant.owner.gen, order, id.value) == 0) null else order
    }

  internal suspend fun confirmControl(grant: GrantLease, id: OperationId): Boolean = through(grant) { update("UPDATE outbox SET gen = ? WHERE op = ? AND control = 1", grant.owner.gen, id.value) > 0 }

  internal suspend fun discard(grant: GrantLease, id: OperationId) =
    through(grant) {
      exec("DELETE FROM images WHERE kind = $SENT AND env = ? AND key = (SELECT message_id FROM outbox WHERE op = ?)", grant.owner.env.value, id.value)
      exec("DELETE FROM outbox WHERE op = ?", id.value)
    }

  internal suspend fun forgottenFiles(): List<ForgottenFiles> = onStore { query("SELECT name, fetched FROM forgotten_files") { ForgottenFiles(it.getText(0), it.getLong(1) != 0L) } }

  internal suspend fun filesGone(files: ForgottenFiles) = onStore { exec("DELETE FROM forgotten_files WHERE name = ? AND fetched = ?", files.name, files.fetched) }

  /** Writes the payload a message's uploads made, only while no attempt of it ever started. */
  internal suspend fun uploaded(grant: GrantLease, id: OperationId, payload: String): Boolean =
    through(grant) { update("UPDATE outbox SET payload = ? WHERE op = ? AND attempts = 0 AND first_sent_at IS NULL", payload, id.value) > 0 }

  suspend fun images(slot: ImageSlot): List<LocalImage> =
    onStore { val (kind, env, key) = slot.columns(); query("SELECT $IMAGE_COLUMNS FROM images WHERE kind = ? AND env IS ? AND key = ? ORDER BY ord", kind, env, key, row = ::image) }

  /** Adds [image], which is [shared] when another app shared it, at the end of [slot]. False when the slot is full, its host is not paired, or its new-thread draft is gone. */
  internal suspend fun addImage(slot: ImageSlot, image: LocalImage, nowMs: Long, shared: SharedImage? = null): Boolean =
    onStore {
      transaction {
        val (kind, env, key) = slot.columns()
        if (env != null && queryOne("SELECT 1 FROM registrations WHERE env = ?", env) { true } == null) return@transaction false
        if (kind == LAUNCH && queryOne("SELECT 1 FROM launch_drafts WHERE id = ?", key) { true } == null) return@transaction false
        val count = queryOne("SELECT COUNT(*) FROM images WHERE kind = ? AND env IS ? AND key = ?", kind, env, key) { it.getLong(0) } ?: 0
        if (count >= ImageRules.MAX_PER_MESSAGE) return@transaction false
        val ord = queryOne("SELECT COALESCE(MAX(ord), -1) + 1 FROM images WHERE kind = ? AND env IS ? AND key = ?", kind, env, key) { it.getLong(0) } ?: 0
        exec(
          "INSERT INTO images(id, kind, env, key, ord, name, mime, size, width, height, path, thumb, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          image.id, kind, env, key, ord, image.name, image.mimeType, image.sizeBytes, image.width, image.height, image.path, image.thumbPath, nowMs,
        )
        if (shared != null) storeShare(shared.share, shared.index, key, nowMs)
        true
      }
    }

  internal suspend fun removeImage(slot: ImageSlot, id: String): Boolean =
    onStore { val (kind, env, key) = slot.columns(); update("DELETE FROM images WHERE id = ? AND kind = ? AND env IS ? AND key = ?", id, kind, env, key) > 0 }

  internal suspend fun storedImages(ids: List<String>): Map<String, StoredImage> =
    onStore {
      ids.mapNotNull { id ->
        queryOne("SELECT $IMAGE_COLUMNS, upload_env, upload_id, uploaded_at FROM images WHERE id = ?", id) { row ->
          StoredImage(image(row), row.text(8)?.let { StoredUpload(EnvironmentId(it), row.getText(9), row.getLong(10)) })
        }
      }.associateBy { it.image.id }
    }

  internal suspend fun recordUpload(id: String, env: EnvironmentId, uploadId: String, atMs: Long) =
    onStore { exec("UPDATE images SET upload_env = ?, upload_id = ?, uploaded_at = ? WHERE id = ?", env.value, uploadId, atMs, id) }

  /** Forgets every host id [slot]'s images were uploaded as, so the next send uploads them again. */
  internal suspend fun clearUploads(slot: ImageSlot) =
    onStore { val (kind, env, key) = slot.columns(); exec("UPDATE images SET upload_env = NULL, upload_id = NULL, uploaded_at = NULL WHERE kind = ? AND env IS ? AND key = ?", kind, env, key) }

  private fun Sql.claimLaunch(claim: LaunchClaim) {
    claim.uploadIds.forEachIndexed { index, uploadId ->
      exec("UPDATE images SET kind = $SENT, env = ?, key = ?, ord = ? WHERE kind = $LAUNCH AND key = ? AND upload_env = ? AND upload_id = ?", claim.env.value, claim.messageId, index, claim.draft, claim.env.value, uploadId)
    }
  }

  /**
   * This device's own copy of [ref], or null when nothing proves which of its images that is. The proof is the host's id, or
   * the place the image had in the message while the message is as it was sent; that place then records the host's id.
   */
  internal suspend fun sentImage(env: EnvironmentId, ref: ImageRef): LocalImage? = onStore { sent(env, ref) }

  /** Drops what [sentImage] gives and returns it, unless its message still waits in the outbox and may need its bytes. */
  internal suspend fun dropSentImage(env: EnvironmentId, ref: ImageRef): LocalImage? =
    onStore { transaction { sent(env, ref)?.takeIf { update("DELETE FROM images WHERE id = ? AND $NOT_WAITING", it.id) > 0 } } }

  internal suspend fun image(id: String): LocalImage? = onStore { queryOne("SELECT $IMAGE_COLUMNS FROM images WHERE id = ?", id, row = ::image) }

  /**
   * Drops the oldest sent images past [keepBytes] whose message no longer waits in the outbox, and returns the files every
   * remaining image still uses.
   */
  internal suspend fun pruneImages(keepBytes: Long): Set<String> =
    onStore {
      transaction {
        val settled =
          query("SELECT id, size FROM images WHERE kind = $SENT AND $NOT_WAITING ORDER BY created_at DESC, ord DESC") { it.getText(0) to it.getLong(1) }
        var kept = 0L
        for ((id, size) in settled) {
          kept += size
          if (kept > keepBytes) exec("DELETE FROM images WHERE id = ?", id)
        }
        query("SELECT path, thumb FROM images") { listOf(it.getText(0), it.getText(1)) }.flatten().toSet()
      }
    }

  internal suspend fun settle(grant: GrantLease, id: OperationId) = recording(grant) { exec("DELETE FROM outbox WHERE op = ?", id.value) }

  suspend fun close() =
    withContext(dispatcher + NonCancellable) {
      registered.store(null)
      sql.close()
    }

  private fun Sql.sent(env: EnvironmentId, ref: ImageRef): LocalImage? {
    queryOne("SELECT $IMAGE_COLUMNS FROM images WHERE kind = $SENT AND env = ? AND key = ? AND upload_id = ?", env.value, ref.messageId, ref.attachmentId, row = ::image)?.let { return it }
    val place = ref.sentAs ?: return null
    val (image, uploadId) =
      queryOne("SELECT $IMAGE_COLUMNS, upload_id FROM images WHERE kind = $SENT AND env = ? AND key = ? AND ord = ? AND mime = ? AND size = ?", env.value, ref.messageId, place, ref.mimeType, ref.sizeBytes) { image(it) to it.text(8) } ?: return null
    if (uploadId != null && !ImageRules.isProvisional(uploadId)) return null
    if (uploadId != null && !ImageRules.isProvisional(ref.attachmentId)) exec("UPDATE images SET upload_id = ? WHERE id = ? AND $NOT_WAITING", ref.attachmentId, image.id)
    return image
  }

  private fun Sql.withheld(id: OperationId, reason: OverReason) = exec("UPDATE outbox SET status = '$WITHHELD', reason = ? WHERE op = ?", reason.name, id.value)

  private fun Sql.holds(grant: GrantLease): Boolean = grant.isCurrent && registered(grant.owner)

  private fun Sql.registered(owner: Owner): Boolean = queryOne("SELECT 1 FROM registrations WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { true } ?: false

  private fun Sql.allRegistrations(): List<Registration> =
    queryWhole(REGISTRATION_COLUMNS, LONG_IN_REGISTRATION, "registrations ORDER BY added_at, env", row = ::registration)

  private fun Sql.nextOrder(): Long = queryOne("SELECT COALESCE(MAX(seq), 0) + 1 FROM outbox") { it.getLong(0) } ?: 1L

  private fun Sql.unallocatedGen(): Long = queryOne("SELECT value FROM meta WHERE key = ?", NEXT_GEN) { it.getLong(0) } ?: 1L

  private fun Sql.allocateGen(): Long {
    val gen = unallocatedGen()
    exec("INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", NEXT_GEN, gen + 1)
    return gen
  }

  private fun Sql.registrationOf(env: EnvironmentId): Registration? =
    queryWhole(REGISTRATION_COLUMNS, LONG_IN_REGISTRATION, "registrations WHERE env = ?", env.value, row = ::registration).firstOrNull()

  private fun Sql.operationOf(id: OperationId): StoredOperation? = queryWhole(OPERATION_COLUMNS, LONG_IN_OPERATION, "outbox WHERE op = ?", id.value, row = ::operation).firstOrNull()

  private fun Sql.storeLaunchDraft(draft: StoredLaunchDraft) =
    exec(
      "INSERT OR REPLACE INTO launch_drafts($LAUNCH_DRAFT_COLUMNS, base, options) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      draft.id, draft.environment, draft.project, draft.scratch, draft.instanceId, draft.model, draft.runtime, draft.plan, draft.workspace, draft.text,
      draft.threadId, draft.commandId, draft.messageId, draft.sent, draft.needsHost, draft.tried, draft.thrown, draft.touchedAtMs, draft.base, draft.options,
    )

  private fun Sql.launchDrafts(): List<StoredLaunchDraft> =
    queryWhole(
      "$LAUNCH_DRAFT_COLUMNS, base, (SELECT COUNT(*) FROM images WHERE kind = $LAUNCH AND env IS NULL AND key = launch_drafts.id), options", "text, sent, options",
      "launch_drafts ORDER BY touched_at, id",
    ) { row ->
      StoredLaunchDraft(
        id = row.getText(0),
        environment = row.text(1),
        project = row.text(2),
        scratch = row.getLong(3) != 0L,
        instanceId = row.text(4),
        model = row.text(5),
        runtime = row.text(6),
        plan = row.long(7)?.let { it != 0L },
        workspace = row.text(8),
        base = row.text(18),
        text = row.getText(9),
        threadId = row.getText(10),
        commandId = row.getText(11),
        messageId = row.getText(12),
        sent = row.text(13),
        needsHost = row.getLong(14) != 0L,
        tried = row.getLong(15) != 0L,
        thrown = row.getLong(16) != 0L,
        touchedAtMs = row.getLong(17),
        images = row.getLong(19).toInt(),
        options = row.text(20),
      )
    }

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
        REJECTED -> reason?.let(ReceiptStatus.Rejected::read) ?: ReceiptStatus.Failed
        WITHHELD -> over?.let(ReceiptStatus::Withheld) ?: ReceiptStatus.Failed
        UNCONFIRMED -> over?.let(ReceiptStatus::Unconfirmed) ?: ReceiptStatus.Failed
        else -> if (attempts > 0 || row.long(12) != null) ReceiptStatus.Uncertain else if (row.getLong(17) != 0L) ReceiptStatus.NotSent else ReceiptStatus.Saved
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
      uploadRefused = row.getLong(17) != 0L,
    )
  }
}

private const val COMPOSER = 0
private const val LAUNCH = 1
private const val SENT = 2
private const val IMAGE_COLUMNS = "id, name, mime, size, width, height, path, thumb"

private const val NOT_WAITING = "NOT EXISTS (SELECT 1 FROM outbox WHERE outbox.env = images.env AND outbox.message_id = images.key)"

private fun ImageSlot.columns(): Triple<Int, String?, String> =
  when (this) {
    is ImageSlot.Composer -> Triple(COMPOSER, env.value, thread.value)
    is ImageSlot.Launch -> Triple(LAUNCH, null, draft)
    is ImageSlot.Sent -> Triple(SENT, env.value, messageId)
  }

private fun image(row: SQLiteStatement) =
  LocalImage(row.getText(0), row.getText(1), row.getText(2), row.getLong(3), row.getLong(4).toInt(), row.getLong(5).toInt(), row.getText(6), row.getText(7))

private const val SHARED_TEXT = -1
private const val SHARES_KNOWN_MS = 30L * 24 * 3_600_000

private const val PENDING = "Pending"
private const val FAILED = "Failed"
private const val REJECTED = "Rejected"
private const val WITHHELD = "Withheld"
private const val UNCONFIRMED = "Unconfirmed"
