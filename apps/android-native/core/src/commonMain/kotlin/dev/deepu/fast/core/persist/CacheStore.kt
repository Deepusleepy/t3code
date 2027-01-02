package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.change
import dev.deepu.fast.core.engine.blob.deflateBlobWithHeader
import dev.deepu.fast.core.engine.blob.inflateBlob
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

internal enum class SnapshotKind { OpenPulls, Usage }

sealed interface CacheResource {
  data class Thread(val id: ThreadId) : CacheResource

  data object Shell : CacheResource
}

data class CacheKey(val owner: Owner, val resource: CacheResource)

/**
 * One serialized change for one resource. Revisions come from one counter for the whole store
 * ([CacheRevisions]); the writer drops a change at or below the newest revision it accepted for
 * that resource.
 */
sealed interface CacheChange {
  val owner: Owner
  val revision: Long

  /** A row that goes: hidden from readers at once, retried with every write until it commits, and the cache is marked stale while it cannot. */
  sealed interface Deletion : CacheChange
  val key: CacheKey

  /** A complete resume base: its cursor, basis and blobs commit together. [paint] is the part shown first, or null when it would be most of [resume], which is then shown whole. */
  class ThreadBase(override val owner: Owner, val thread: ThreadId, override val revision: Long, val basis: Blob, val seq: Long, val paint: Blob?, val resume: Blob, val eventLogId: String? = null) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** The base can no longer be resumed from: its cursor goes and what it shows first stays. [shown] comes from a newer base that had not reached disk yet; without it the stored one stays. */
  class ThreadUnresumable(override val owner: Owner, val thread: ThreadId, override val revision: Long, internal val shown: Blob? = null) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** Authoritative deletion: the rows go, older pending writes for them are fenced, and only a new base brings the thread back. */
  class ThreadDeleted(override val owner: Owner, val thread: ThreadId, override val revision: Long) : Deletion {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** The list as one row: with a [basis] it is a resume base, without one it is shown and never resumed from. The cursor is inside [state]. */
  class Shell(override val owner: Owner, override val revision: Long, val basis: Blob?, val state: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Shell)
  }

  /** Access to the list was refused: its row goes. */
  class ShellGone(override val owner: Owner, override val revision: Long) : Deletion {
    override val key = CacheKey(owner, CacheResource.Shell)
  }
}

/** The one source of revisions for every change submitted to a cache. A later change always carries a higher one, whatever resource it is for. */
@OptIn(ExperimentalAtomicApi::class)
class CacheRevisions {
  private val last = AtomicLong(0)

  fun next(): Long = last.incrementAndFetch()
}

sealed interface CacheEvent {
  /** [revision] is exactly the newest revision of [key] now on disk. */
  data class Durable(val key: CacheKey, val revision: Long) : CacheEvent

  /** The budget pushed the resource out. A resume that relied on it is gone with it. */
  data class Evicted(val key: CacheKey) : CacheEvent

  /**
   * Nothing in [keys] reached disk. The newest change of each may be submitted again at the same
   * revision. A failed deletion reads as a miss and is retried with every later write until it
   * commits or a newer base replaces it; if the process ends first, the next open starts with an
   * empty cache. Grants being retired in [retiring] already read as gone; their rows are removed
   * with the next write or at the next open.
   */
  class WriteFailed(val keys: Set<CacheKey>, val retiring: Set<EnvironmentId>, val failure: Throwable) : CacheEvent

  /** A stored blob from another format version or damaged. It reads as a miss; the next write replaces it. */
  data class Unreadable(val key: CacheKey, val failure: BlobFormatException) : CacheEvent

  /**
   * The deletions of [keys] did not commit, and neither the cache file nor the note kept outside it
   * could be marked. The threads read as gone for as long as this process lives; if it ends before
   * a later write commits them, the next open may show them again.
   */
  class DeletionUnrecorded(val keys: Set<CacheKey>, val failure: Throwable) : CacheEvent

  /** The reader fell more than [CacheBudget.maxUnreadEvents] behind and the events after the ones it kept were dropped. The manifests hold the current state. */
  data object Lagged : CacheEvent
}

/**
 * What happened to cache writes, in order. It never holds up a write and keeps at most
 * [CacheBudget.maxUnreadEvents] unread events; a reader that falls further behind receives
 * [CacheEvent.Lagged] after the ones that were kept.
 */
@OptIn(ExperimentalAtomicApi::class)
class CacheEventStream internal constructor(capacity: Int) {
  private val channel = Channel<CacheEvent>(capacity)
  private val lagged = AtomicBoolean(false)

  internal fun emit(event: CacheEvent) {
    if (channel.trySend(event).isFailure) lagged.store(true)
  }

  fun tryReceive(): CacheEvent? = channel.tryReceive().getOrNull() ?: if (lagged.exchange(false)) CacheEvent.Lagged else null

  suspend fun receive(): CacheEvent = tryReceive() ?: channel.receive()
}

/** A durable note, kept outside the cache file, that the file holds something it must not. The next open throws the file away. */
interface CacheStaleFlag {
  suspend fun raise()

  suspend fun lower()
}

data class CacheBudget(
  val maxBytes: Long = 32L * 1024 * 1024,
  val maxThreads: Int = 256,
  val maxUnreadEvents: Int = 1024,
  val coalesceMs: Long = 0L,
)

class ResumeBase(val basis: Blob, val seq: Long, val resume: Blob)

/** What a stored thread shows first: only its newest part, or its whole [base]. */
internal class StoredPaint(val state: Blob, val base: ResumeBase?)

class StoredShell(val basis: Blob?, val state: Blob)

class ThreadManifest(val seq: Long?, val bytes: Long, val lastOpenMs: Long?, val eventLogId: String? = null)

/**
 * cache.db: disposable, rebuilt from the server whenever it is missing, stale or broken. One reader
 * connection opens at start; the writer opens on the first write. Writes are queued as immutable
 * change sets and committed in batches, one transaction per batch, off the caller's thread. What
 * happened to them arrives on the event stream; the writer never runs caller code, and its failure
 * never cancels the caller's scope. A deleted thread reads as gone from the moment its deletion is
 * submitted, whatever else is queued for it and whether or not the write succeeds.
 */
@OptIn(ExperimentalAtomicApi::class)
class CacheStore
private constructor(
  private val driver: SQLiteDriver,
  private val path: String,
  private val reader: Sql,
  private val readerDispatcher: CoroutineDispatcher,
  writerDispatcher: CoroutineDispatcher,
  scope: CoroutineScope,
  private val budget: CacheBudget,
  private val events: CacheEventStream,
  private val staleFlag: CacheStaleFlag,
) {
  companion object {
    const val SCHEMA = 6
    private const val SNAPSHOTS = "CREATE TABLE host_snapshot(env TEXT NOT NULL, gen INTEGER NOT NULL, kind TEXT NOT NULL, data BLOB NOT NULL, PRIMARY KEY(env, gen, kind))"

    internal const val MANIFESTS =
      "SELECT thread, seq, COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0), last_open, event_log_id FROM thread_meta WHERE env = ? AND gen = ? AND (paint_bytes IS NOT NULL OR resume_bytes IS NOT NULL)"

    private const val CACHED = "(paint_bytes IS NOT NULL OR resume_bytes IS NOT NULL)"

    private val create =
      listOf(
        SNAPSHOTS,
        "CREATE TABLE thread_meta(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, last_open INTEGER, seq INTEGER, event_log_id TEXT, paint_bytes INTEGER, resume_bytes INTEGER, PRIMARY KEY(env, gen, thread), CHECK ((seq IS NULL) = (resume_bytes IS NULL))) WITHOUT ROWID",
        "CREATE TABLE thread_paint(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, paint BLOB NOT NULL, PRIMARY KEY(env, gen, thread))",
        "CREATE TABLE thread_resume(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, basis BLOB NOT NULL, resume BLOB NOT NULL, PRIMARY KEY(env, gen, thread))",
        "CREATE TABLE shell_cache(env TEXT NOT NULL, gen INTEGER NOT NULL, bytes INTEGER NOT NULL, basis BLOB, state BLOB NOT NULL, PRIMARY KEY(env, gen))",
        "CREATE TRIGGER thread_rows_follow_meta AFTER DELETE ON thread_meta BEGIN DELETE FROM thread_paint WHERE env = old.env AND gen = old.gen AND thread = old.thread; DELETE FROM thread_resume WHERE env = old.env AND gen = old.gen AND thread = old.thread; END",
      )

    private const val REPLACE_PAINT =
      "INSERT INTO thread_paint(env, gen, thread, paint) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint = excluded.paint"
    private const val STALE = 0
    internal const val WAL_KEPT_BYTES = 4L shl 20
    private const val SNAPSHOT_COMPRESS_MAGIC = 0xB8
    private const val SNAPSHOT_COMPRESS_FORMAT = 1
    private const val SNAPSHOT_COMPRESS_MIN_BYTES = 1_024
    private const val SNAPSHOT_COMPRESS_HEADER_BYTES = 6
    private const val MAX_SNAPSHOT_DECOMPRESSED_BYTES = 64 * 1024 * 1024
    private const val SCHEMA_OBJECTS = "SELECT COUNT(*) FROM sqlite_master WHERE name IN ('host_snapshot', 'thread_meta', 'thread_paint', 'thread_resume', 'shell_cache', 'thread_rows_follow_meta')"
    private const val MAX_FENCES = 1024
    private const val MAX_TOMBSTONES = 4096
    private const val COALESCE_MAX_BATCH = 16
    private const val INCREMENTAL_VACUUM_THRESHOLD = 128L
    private const val INCREMENTAL_VACUUM_PAGES = 64

    internal class OpenedReader(val reader: Sql, val serialReader: CoroutineDispatcher, val oldest: List<Pair<EnvironmentId, Long>>) {
      suspend fun close() = withContext(serialReader + NonCancellable) { reader.close() }
    }

    /** Opens only the reader. A file from another schema, or one SQLite cannot read, is deleted with its journal files and created afresh. */
    internal suspend fun openRaw(driver: SQLiteDriver, path: String, deleteFiles: (String) -> Unit, readerDispatcher: CoroutineDispatcher): OpenedReader {
      val serialReader = readerDispatcher.limitedParallelism(1)
      return withContext(serialReader) {
        openReader(driver, path, serialReader) ?: run {
          deleteFiles(path)
          create(driver, path)
          openReader(driver, path, serialReader) ?: error("cache.db unreadable after recreation")
        }
      }
    }

    /** Rows of grants below [grants] are hidden at once and deleted by the writer. */
    internal fun attach(
      driver: SQLiteDriver,
      path: String,
      opened: OpenedReader,
      writerDispatcher: CoroutineDispatcher,
      scope: CoroutineScope,
      events: CacheEventStream,
      grants: GrantFloors,
      staleFlag: CacheStaleFlag,
      budget: CacheBudget,
    ): CacheStore =
      CacheStore(driver, path, opened.reader, opened.serialReader, writerDispatcher.limitedParallelism(1), scope, budget, events, staleFlag).apply {
        for ((env, gen) in opened.oldest) if (gen < grants.floor(env)) retire(env, grants.floor(env))
      }

    private fun openReader(driver: SQLiteDriver, path: String, serialReader: CoroutineDispatcher): OpenedReader? {
      val sql = runCatching { Sql(driver.open(path)) }.getOrNull() ?: return null
      val oldest =
        runCatching {
            sql.queryOne("PRAGMA busy_timeout=5000") {}
            val version = sql.queryOne("PRAGMA user_version") { it.getLong(0) }
            if (version == 5L) sql.transaction {
              script(SNAPSHOTS)
              script("PRAGMA user_version=$SCHEMA")
            } else check(version == SCHEMA.toLong())
            check(sql.queryOne(SCHEMA_OBJECTS) { it.getLong(0) } == create.size.toLong())
            sql.script("PRAGMA cache_size=-1024")
            if (sql.queryOne("PRAGMA journal_mode") { it.getText(0) }?.equals("wal", ignoreCase = true) != true) {
              sql.queryOne("PRAGMA journal_mode=WAL") {}
            }
            sql.script("PRAGMA query_only=1")
            sql.query("SELECT env, MIN(gen) FROM (SELECT env, gen FROM thread_meta UNION ALL SELECT env, gen FROM shell_cache UNION ALL SELECT env, gen FROM host_snapshot) GROUP BY env") { EnvironmentId(it.getText(0)) to it.getLong(1) }
          }
          .getOrNull()
      if (oldest != null) return OpenedReader(sql, serialReader, oldest)
      runCatching { sql.close() }
      return null
    }

    private fun create(driver: SQLiteDriver, path: String) {
      val sql = Sql(driver.open(path))
      try {
        sql.script("PRAGMA auto_vacuum=INCREMENTAL")
        sql.transaction {
          for (statement in create) script(statement)
          script("PRAGMA user_version=$SCHEMA")
        }
      } finally {
        sql.close()
      }
    }
  }

  private sealed interface Command {
    val isUrgent: Boolean get() = false

    class Snapshot(val owner: Owner, val kind: SnapshotKind, val data: Blob?) : Command

    class Change(val change: CacheChange) : Command {
      override val isUrgent: Boolean get() = change is CacheChange.Deletion
    }

    class Opened(val owner: Owner, val thread: ThreadId, val atMs: Long) : Command

    class Retire(val env: EnvironmentId, val belowGen: Long, val done: CompletableDeferred<Unit>) : Command {
      override val isUrgent: Boolean get() = true
    }

    class Flush(val done: CompletableDeferred<Unit>) : Command {
      override val isUrgent: Boolean get() = true
    }

    data object Poke : Command {
      override val isUrgent: Boolean get() = true
    }
  }

  private class Hidden(val retiredBelow: Map<EnvironmentId, Long>, val deletedUncommitted: Set<CacheKey>, val deletingUnseen: Map<CacheKey, Int>) {
    fun owner(owner: Owner): Boolean = owner.gen < (retiredBelow[owner.env] ?: Long.MIN_VALUE)

    fun key(key: CacheKey): Boolean = owner(key.owner) || key in deletedUncommitted || key in deletingUnseen

    fun submitted(key: CacheKey): Hidden = Hidden(retiredBelow, deletedUncommitted, deletingUnseen + (key to (deletingUnseen[key] ?: 0) + 1))

    fun staged(key: CacheKey, unfinished: Boolean): Hidden {
      val left = (deletingUnseen[key] ?: 1) - 1
      return Hidden(retiredBelow, if (unfinished) deletedUncommitted + key else deletedUncommitted, if (left > 0) deletingUnseen + (key to left) else deletingUnseen - key)
    }
  }

  private val inbox = Channel<Command>(Channel.UNLIMITED)
  private val writerSupervisor = SupervisorJob(scope.coroutineContext[Job])
  private val writerJob = scope.launch(writerDispatcher + writerSupervisor, CoroutineStart.LAZY) { runWriter() }.apply { invokeOnCompletion(::stopTakingWrites) }
  private var writer: Sql? = null
  private val hidden = AtomicReference(Hidden(emptyMap(), emptySet(), emptyMap()))
  private val accepted = HashMap<CacheKey, Long>()
  private var acceptedFloor = 0L
  private val retryable = HashMap<CacheKey, Long>()
  private val tombstones = LinkedHashSet<CacheKey>()
  private val unfinishedDeletions = LinkedHashMap<CacheKey, CacheChange.Deletion>()
  private val unfinishedRetirements = LinkedHashMap<EnvironmentId, Long>()
  private var markedStale = false
  private var flagRaised = false
  private var budgetKnown = false
  private var upperBytes = 0L
  private var upperThreads = 0L
  private val snapshotHashes = HashMap<Pair<Owner, SnapshotKind>, Pair<Int, Long>>()
  private val shellHashes = HashMap<Owner, Triple<Int, Long, Long>>()

  fun submit(change: CacheChange) {
    if (change is CacheChange.Deletion) hidden.change { it.submitted(change.key) }
    enqueue(Command.Change(change))
  }

  internal fun save(owner: Owner, kind: SnapshotKind, data: Blob?) {
    if (!hidden.load().owner(owner)) enqueue(Command.Snapshot(owner, kind, data?.takeIf { it.size <= budget.maxBytes }))
  }

  internal suspend fun snapshot(owner: Owner, kind: SnapshotKind): Blob? = try {
    read {
      if (hidden.load().owner(owner)) null else queryWhole(
        "data", "data", "host_snapshot WHERE env = ? AND gen = ? AND kind = ?", owner.env.value, owner.gen, kind.name,
      ) { unpackSnapshot(Blob.adopt(it.getBlob(0))) }.singleOrNull()
    }?.takeUnless { hidden.load().owner(owner) }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    null
  }

  /** A cached open: one tiny row, no blob. */
  fun opened(owner: Owner, thread: ThreadId, atMs: Long) = enqueue(Command.Opened(owner, thread, atMs))

  /**
   * Hides every row of [env] below [belowGen] at once, deletes them, and refuses later writes for
   * them. Completes when the rows are gone; fails with the write failure, after which they still
   * read as gone and are deleted with the next write or at the next open.
   */
  fun retire(env: EnvironmentId, belowGen: Long): Deferred<Unit> {
    hidden.change { Hidden(it.retiredBelow + (env to maxOf(belowGen, it.retiredBelow[env] ?: Long.MIN_VALUE)), it.deletedUncommitted, it.deletingUnseen) }
    val done = CompletableDeferred<Unit>()
    enqueue(Command.Retire(env, belowGen, done))
    return done
  }

  /** Suspends until everything submitted before this call is committed or reported failed. Throws if the writer can no longer run. */
  suspend fun flush() {
    val done = CompletableDeferred<Unit>()
    enqueue(Command.Flush(done))
    done.await()
  }

  internal fun flushSoon() {
    if (inbox.trySend(Command.Poke).isSuccess) writerJob.start()
  }

  /** Every cached thread of [owner] in one read of the manifest table. */
  suspend fun manifests(owner: Owner): Map<ThreadId, ThreadManifest> {
    val hidden = hidden.load()
    if (hidden.owner(owner)) return emptyMap()
    val rows = read { query(MANIFESTS, owner.env.value, owner.gen) { ThreadId(it.getText(0)) to ThreadManifest(it.long(1), it.getLong(2), it.long(3), it.text(4)) } }
    return rows.filterNot { hidden.key(CacheKey(owner, CacheResource.Thread(it.first))) }.toMap()
  }

  internal fun <T> readPaintAsync(owner: Owner, thread: ThreadId, scope: CoroutineScope, onError: (Exception) -> Unit, decode: (StoredPaint) -> T, onResult: (T?) -> Unit) {
    scope.launch(readerDispatcher) {
      val key = CacheKey(owner, CacheResource.Thread(thread))
      val read =
        try {
          if (hidden.load().key(key)) null else reader.paint(owner, thread)?.let(decode)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (unreadable: BlobFormatException) {
          events.emit(CacheEvent.Unreadable(key, unreadable))
          null
        } catch (failure: Exception) {
          onError(failure)
          null
        }
      onResult(read)
    }
  }

  suspend fun resumeBase(owner: Owner, thread: ThreadId): ResumeBase? =
    if (hidden.load().key(CacheKey(owner, CacheResource.Thread(thread)))) null else read { base(owner, thread) }

  private fun Sql.paint(owner: Owner, thread: ThreadId): StoredPaint? =
    queryWhole("paint", "paint", "thread_paint WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value) { StoredPaint(Blob.adopt(it.getBlob(0)), null) }.firstOrNull()
      ?: base(owner, thread)?.let { StoredPaint(it.resume, it) }

  private fun Sql.base(owner: Owner, thread: ThreadId): ResumeBase? =
    queryWhole(
      "r.basis, m.seq, r.resume", "r.resume",
      "thread_resume r JOIN thread_meta m ON m.env = r.env AND m.gen = r.gen AND m.thread = r.thread WHERE r.env = ? AND r.gen = ? AND r.thread = ?",
      owner.env.value, owner.gen, thread.value,
    ) { ResumeBase(Blob.adopt(it.getBlob(0)), it.getLong(1), Blob.adopt(it.getBlob(2))) }.firstOrNull()

  internal fun readShellAsync(owner: Owner, scope: CoroutineScope, onResult: (Result<StoredShell?>) -> Unit) {
    scope.launch(readerDispatcher) {
      onResult(
        runCatching {
          if (hidden.load().key(CacheKey(owner, CacheResource.Shell))) null
          else reader.queryWhole("basis, state", "state", "shell_cache WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { StoredShell(it.blob(0), Blob.adopt(it.getBlob(1))) }.firstOrNull()
        }
      )
    }
  }

  /** Stops taking writes, commits what is queued, and closes both connections. */
  suspend fun close() {
    inbox.close()
    writerJob.start()
    writerJob.join()
    withContext(readerDispatcher + NonCancellable) { reader.close() }
  }

  private fun enqueue(command: Command) {
    inbox.trySend(command).exceptionOrNull()?.let { throw it }
    writerJob.start()
  }

  private suspend fun <T> read(block: Sql.() -> T): T = withContext(readerDispatcher) { reader.block() }

  private suspend fun runWriter() {
    try {
      while (nextBatch()) Unit
      if (unfinishedDeletions.isNotEmpty() || unfinishedRetirements.isNotEmpty()) write(emptyMap(), emptyMap())
    } finally {
      withContext(NonCancellable) { writer?.close() }
      writer = null
    }
  }

  private suspend fun nextBatch(): Boolean {
    val first = inbox.receiveCatching().getOrNull() ?: return false
    val batch = arrayListOf(first)
    var urgent = first.isUrgent
    while (batch.size < COALESCE_MAX_BATCH) {
      val next = inbox.tryReceive().getOrNull() ?: break
      batch += next
      if (next.isUrgent) urgent = true
    }
    if (!urgent && budget.coalesceMs > 0L && batch.size < COALESCE_MAX_BATCH) {
      val started = TimeSource.Monotonic.markNow()
      while (!urgent && batch.size < COALESCE_MAX_BATCH) {
        val left = budget.coalesceMs - started.elapsedNow().inWholeMilliseconds
        if (left <= 0L) break
        @OptIn(ExperimentalCoroutinesApi::class)
        val received = select<ChannelResult<Command>?> {
          inbox.onReceiveCatching { it }
          onTimeout(left) { null }
        } ?: break
        val next = received.getOrNull() ?: break
        batch += next
        if (next.isUrgent) urgent = true
        while (batch.size < COALESCE_MAX_BATCH) {
          val more = inbox.tryReceive().getOrNull() ?: break
          batch += more
          if (more.isUrgent) urgent = true
        }
      }
    }
    commit(batch)
    return true
  }

  private fun stopTakingWrites(cause: Throwable?) {
    val reason = if (cause == null || cause is CancellationException) IllegalStateException("cache store closed", cause) else cause
    inbox.close(reason)
    while (true) {
      when (val left = inbox.tryReceive().getOrNull() ?: break) {
        is Command.Flush -> left.done.completeExceptionally(reason)
        is Command.Retire -> left.done.completeExceptionally(reason)
        is Command.Change, is Command.Opened, is Command.Snapshot, Command.Poke -> Unit
      }
    }
    writerSupervisor.complete()
  }

  private suspend fun commit(batch: List<Command>) {
    val pending = LinkedHashMap<CacheKey, CacheChange>()
    val snapshots = mutableMapOf<Pair<Owner, SnapshotKind>, Command.Snapshot>()
    val opens = LinkedHashMap<Pair<Owner, ThreadId>, Long>()
    val waiting = ArrayList<CompletableDeferred<Unit>>()
    val retired = ArrayList<CompletableDeferred<Unit>>()
    try {
      for (command in batch) {
        when (command) {
          is Command.Snapshot -> snapshots[command.owner to command.kind] = command
          is Command.Change -> stage(command.change, pending)
          is Command.Opened -> {
            val at = command.owner to command.thread
            if (!hidden.load().owner(command.owner)) opens[at] = maxOf(command.atMs, opens[at] ?: Long.MIN_VALUE)
          }
          is Command.Retire -> {
            unfinishedRetirements[command.env] = maxOf(command.belowGen, unfinishedRetirements[command.env] ?: Long.MIN_VALUE)
            retired += command.done
            val gone = hidden.load()
            pending.keys.removeAll { gone.owner(it.owner) }
            opens.keys.removeAll { gone.owner(it.first) }
            accepted.keys.removeAll { gone.owner(it.owner) }
            retryable.keys.removeAll { gone.owner(it.owner) }
            tombstones.removeAll { gone.owner(it.owner) }
            unfinishedDeletions.keys.removeAll { gone.owner(it.owner) }
            publishDeletions()
          }
          is Command.Flush -> waiting += command.done
          Command.Poke -> Unit
        }
      }
      val failed = if (snapshots.isNotEmpty() || pending.isNotEmpty() || opens.isNotEmpty() || unfinishedRetirements.isNotEmpty() || unfinishedDeletions.isNotEmpty()) write(pending, opens, snapshots.values) else null
      for (done in retired) if (failed == null) done.complete(Unit) else done.completeExceptionally(failed)
    } catch (failure: Throwable) {
      for (done in waiting + retired) done.completeExceptionally(failure)
      throw failure
    }
    boundFences()
    for (done in waiting) done.complete(Unit)
  }

  private fun stage(change: CacheChange, pending: MutableMap<CacheKey, CacheChange>) {
    val taken = accept(change, pending)
    if (change !is CacheChange.Deletion) return
    if (taken) unfinishedDeletions[change.key] = change
    hidden.change { it.staged(change.key, taken) }
  }

  private fun accept(change: CacheChange, pending: MutableMap<CacheKey, CacheChange>): Boolean {
    val key = change.key
    if (hidden.load().owner(key.owner)) return false
    val queued = pending[key]
    if (change is CacheChange.ThreadUnresumable && key in tombstones && queued !is CacheChange.ThreadBase) return false
    val newest = accepted[key]
    if (newest == null && change.revision <= acceptedFloor) return false
    if (newest != null && change.revision <= newest && retryable[key] != change.revision) return false
    accepted[key] = maxOf(change.revision, newest ?: Long.MIN_VALUE)
    retryable.remove(key)
    if (change is CacheChange.ThreadDeleted) {
      tombstones += key
      if (tombstones.size > MAX_TOMBSTONES) tombstones.remove(tombstones.first())
    }
    pending[key] = if (change is CacheChange.ThreadUnresumable) change.keepingShown(queued) else change
    return true
  }

  private fun CacheChange.ThreadUnresumable.keepingShown(queued: CacheChange?): CacheChange.ThreadUnresumable =
    when (queued) {
      is CacheChange.ThreadBase -> CacheChange.ThreadUnresumable(owner, thread, revision, queued.paint ?: queued.resume)
      is CacheChange.ThreadUnresumable -> CacheChange.ThreadUnresumable(owner, thread, revision, queued.shown)
      else -> this
    }

  private fun boundFences() {
    if (accepted.size <= MAX_FENCES) return
    for ((key, revision) in accepted.entries.sortedBy { it.value }.take(accepted.size - MAX_FENCES / 2)) {
      if (key in retryable || key in unfinishedDeletions) continue
      accepted.remove(key)
      acceptedFloor = maxOf(acceptedFloor, revision)
    }
  }

  private suspend fun write(pending: Map<CacheKey, CacheChange>, opens: Map<Pair<Owner, ThreadId>, Long>, snapshots: Collection<Command.Snapshot> = emptyList()): Exception? {
    val retiring = LinkedHashMap(unfinishedRetirements)
    val deleting = LinkedHashMap(unfinishedDeletions)
    val written = ArrayList<CacheEvent>()
    val nextSnapshotHashes = ArrayList<Pair<Pair<Owner, SnapshotKind>, Pair<Int, Long>?>>()
    val nextShellHashes = ArrayList<Pair<Owner, Triple<Int, Long, Long>?>>()
    var snapshotsEvicted = false
    var evictedShells = false
    var freedPages = retiring.isNotEmpty() || deleting.isNotEmpty()
    val sql: Sql
    try {
      sql = writer ?: openWriter().also { writer = it }
      sql.transaction {
        for ((env, belowGen) in retiring) {
          exec("DELETE FROM thread_meta WHERE env = ? AND gen < ?", env.value, belowGen)
          exec("DELETE FROM shell_cache WHERE env = ? AND gen < ?", env.value, belowGen)
          exec("DELETE FROM host_snapshot WHERE env = ? AND gen < ?", env.value, belowGen)
        }
        var wroteSnapshot = false
        for (snapshot in snapshots) {
          val owner = snapshot.owner
          if (hidden.load().owner(owner)) continue
          val key = owner to snapshot.kind
          val data = snapshot.data
          if (data == null) {
            exec("DELETE FROM host_snapshot WHERE env = ? AND gen = ? AND kind = ?", owner.env.value, owner.gen, snapshot.kind.name)
            nextSnapshotHashes += key to null
            freedPages = true
          } else {
            val sig = data.size to blobHash(data)
            if (snapshotHashes[key] == sig) continue
            if (key !in snapshotHashes) {
              val existing =
                queryWhole("data", "data", "host_snapshot WHERE env = ? AND gen = ? AND kind = ?", owner.env.value, owner.gen, snapshot.kind.name) {
                  Blob.adopt(it.getBlob(0))
                }.singleOrNull()
              if (existing != null) {
                val existingRaw = runCatching { unpackSnapshot(existing) }.getOrNull()
                if (existingRaw != null) {
                  val existingSig = existingRaw.size to blobHash(existingRaw)
                  nextSnapshotHashes += key to existingSig
                  if (existingSig == sig) continue
                }
              }
            }
            val stored = packSnapshot(data)
            exec("INSERT OR REPLACE INTO host_snapshot VALUES (?, ?, ?, ?)", owner.env.value, owner.gen, snapshot.kind.name, stored)
            nextSnapshotHashes += key to sig
            upperBytes += stored.size
            wroteSnapshot = true
          }
        }
        for ((key, deletion) in deleting) {
          apply(deletion, nextShellHashes)
          if (key !in pending) written += CacheEvent.Durable(key, deletion.revision)
        }
        var wrotePending = false
        for ((key, change) in pending) {
          if (change !is CacheChange.Deletion && apply(change, nextShellHashes)) wrotePending = true
          written += CacheEvent.Durable(key, change.revision)
        }
        for ((at, atMs) in opens) {
          exec(
            "INSERT INTO thread_meta(env, gen, thread, last_open) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET last_open = MAX(COALESCE(last_open, excluded.last_open), excluded.last_open)",
            at.first.env.value, at.first.gen, at.second.value, atMs,
          )
        }
        if (wroteSnapshot || wrotePending) {
          val evicted = enforceBudget(pending.keys) { snapshotsEvicted = true }
          if (evicted.isNotEmpty()) {
            freedPages = true
            evictedShells = evicted.any { it is CacheEvent.Evicted && it.key.resource == CacheResource.Shell }
            written += evicted
          }
        }
        if (markedStale) script("PRAGMA user_version=$SCHEMA")
      }
    } catch (failure: Exception) {
      budgetKnown = false
      snapshotHashes.clear()
      shellHashes.clear()
      for ((key, change) in pending) retryable[key] = change.revision
      if (unfinishedDeletions.isNotEmpty()) markStale(failure)
      events.emit(CacheEvent.WriteFailed(pending.keys + deleting.keys, retiring.keys.toSet(), failure))
      return failure
    }
    if (snapshotsEvicted) {
      snapshotHashes.clear()
    } else {
      for ((env, belowGen) in retiring) snapshotHashes.keys.removeAll { it.first.env == env && it.first.gen < belowGen }
      for ((_, change) in pending) if (change is CacheChange.ShellGone) snapshotHashes.keys.removeAll { it.first == change.owner }
      for ((_, deletion) in deleting) if (deletion is CacheChange.ShellGone) snapshotHashes.keys.removeAll { it.first == deletion.owner }
      for ((key, sig) in nextSnapshotHashes) if (sig == null) snapshotHashes.remove(key) else snapshotHashes[key] = sig
    }
    if (evictedShells) {
      shellHashes.clear()
    } else {
      for ((env, belowGen) in retiring) shellHashes.keys.removeAll { it.env == env && it.gen < belowGen }
      for ((owner, sig) in nextShellHashes) if (sig == null) shellHashes.remove(owner) else shellHashes[owner] = sig
    }
    markedStale = false
    lowerStaleFlag()
    for ((env, belowGen) in retiring) if (unfinishedRetirements[env] == belowGen) unfinishedRetirements.remove(env)
    unfinishedDeletions.clear()
    for ((key, change) in pending) if (change is CacheChange.ThreadBase || change is CacheChange.ThreadUnresumable && change.shown != null) tombstones -= key
    publishDeletions()
    for (event in written) events.emit(event)
    if (retiring.isNotEmpty()) {
      runCatching {
        sql.exec("PRAGMA incremental_vacuum")
        sql.queryOne("PRAGMA wal_checkpoint(TRUNCATE)") {}
      }
    } else if (freedPages) {
      runCatching {
        val free = sql.queryOne("PRAGMA freelist_count") { it.getLong(0) } ?: 0L
        if (free > INCREMENTAL_VACUUM_THRESHOLD) sql.exec("PRAGMA incremental_vacuum($INCREMENTAL_VACUUM_PAGES)")
      }
    }
    return null
  }

  private fun publishDeletions() {
    val deleted = unfinishedDeletions.keys.toSet()
    if (hidden.load().deletedUncommitted != deleted) hidden.change { Hidden(it.retiredBelow, deleted, it.deletingUnseen) }
  }

  private suspend fun markStale(failure: Exception) {
    if (markedStale || flagRaised) return
    val sql = writer
    if (sql != null) {
      try {
        sql.script("PRAGMA user_version=$STALE")
        markedStale = true
        return
      } catch (unmarked: Exception) {
        failure.addSuppressed(unmarked)
      }
    }
    try {
      staleFlag.raise()
      flagRaised = true
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (unmarked: Exception) {
      failure.addSuppressed(unmarked)
      events.emit(CacheEvent.DeletionUnrecorded(unfinishedDeletions.keys.toSet(), failure))
    }
  }

  private suspend fun lowerStaleFlag() {
    if (!flagRaised) return
    try {
      staleFlag.lower()
      flagRaised = false
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (stillRaised: Exception) {
      flagRaised = true
    }
  }

  private fun Sql.apply(change: CacheChange, nextShellHashes: MutableList<Pair<Owner, Triple<Int, Long, Long>?>>): Boolean {
    val env = change.owner.env.value
    val gen = change.owner.gen
    when (change) {
      is CacheChange.ThreadBase -> {
        val thread = change.thread.value
        if (change.paint == null) exec("DELETE FROM thread_paint WHERE env = ? AND gen = ? AND thread = ?", env, gen, thread)
        else exec(REPLACE_PAINT, env, gen, thread, change.paint)
        exec("INSERT INTO thread_resume(env, gen, thread, basis, resume) VALUES (?, ?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET basis = excluded.basis, resume = excluded.resume", env, gen, thread, change.basis, change.resume)
        exec(
          "INSERT INTO thread_meta(env, gen, thread, seq, paint_bytes, resume_bytes, event_log_id) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET seq = excluded.seq, event_log_id = excluded.event_log_id, paint_bytes = excluded.paint_bytes, resume_bytes = excluded.resume_bytes",
          env, gen, thread, change.seq, change.paint?.size, change.basis.size + change.resume.size, change.eventLogId,
        )
        upperBytes += (change.paint?.size ?: 0) + change.basis.size + change.resume.size
        upperThreads += 1
        return true
      }
      is CacheChange.ThreadUnresumable -> {
        val thread = change.thread.value
        if (change.shown == null) exec("INSERT OR IGNORE INTO thread_paint(env, gen, thread, paint) SELECT env, gen, thread, resume FROM thread_resume WHERE env = ? AND gen = ? AND thread = ?", env, gen, thread)
        else {
          exec(REPLACE_PAINT, env, gen, thread, change.shown)
          exec("INSERT OR IGNORE INTO thread_meta(env, gen, thread) VALUES (?, ?, ?)", env, gen, thread)
          upperBytes += change.shown.size
          upperThreads += 1
        }
        exec("DELETE FROM thread_resume WHERE env = ? AND gen = ? AND thread = ?", env, gen, thread)
        exec(
          "UPDATE thread_meta SET seq = NULL, event_log_id = NULL, paint_bytes = (SELECT length(paint) FROM thread_paint p WHERE p.env = thread_meta.env AND p.gen = thread_meta.gen AND p.thread = thread_meta.thread), resume_bytes = NULL WHERE env = ? AND gen = ? AND thread = ?",
          env, gen, thread,
        )
        return true
      }
      is CacheChange.ThreadDeleted -> {
        deleteThread(change.owner, change.thread)
        return false
      }
      is CacheChange.Shell -> {
        val bytes = change.state.size + (change.basis?.size ?: 0)
        val sig = shellSig(change.basis, change.state)
        val cached = shellHashes[change.owner]
        if (cached == sig) {
          if (queryOne("SELECT 1 FROM shell_cache WHERE env = ? AND gen = ?", env, gen) { 1 } != null) return false
        } else if (cached == null) {
          val existing =
            queryWhole("basis, state", "state", "shell_cache WHERE env = ? AND gen = ?", env, gen) {
              it.blob(0) to Blob.adopt(it.getBlob(1))
            }.singleOrNull()
          if (existing != null) {
            val existingSig = shellSig(existing.first, existing.second)
            nextShellHashes += change.owner to existingSig
            if (existingSig == sig) return false
          }
        }
        exec(
          "INSERT INTO shell_cache(env, gen, bytes, basis, state) VALUES (?, ?, ?, ?, ?) ON CONFLICT(env, gen) DO UPDATE SET bytes = excluded.bytes, basis = excluded.basis, state = excluded.state",
          env, gen, bytes, change.basis, change.state,
        )
        nextShellHashes += change.owner to sig
        upperBytes += bytes
        return true
      }
      is CacheChange.ShellGone -> {
        exec("DELETE FROM shell_cache WHERE env = ? AND gen = ?", env, gen)
        exec("DELETE FROM host_snapshot WHERE env = ? AND gen = ?", env, gen)
        nextShellHashes += change.owner to null
        return false
      }
    }
  }

  private fun Sql.deleteThread(owner: Owner, thread: ThreadId) = exec("DELETE FROM thread_meta WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value)

  private class Victim(val key: CacheKey, val bytes: Long, val wasOpened: Boolean)

  private fun Sql.enforceBudget(fresh: Set<CacheKey>, onSnapshotsEvicted: () -> Unit): List<CacheEvent> {
    if (budgetKnown && upperBytes <= budget.maxBytes && upperThreads <= budget.maxThreads) return emptyList()
    val (threadBytes, count) = checkNotNull(queryOne("SELECT COALESCE(SUM(COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0)), 0), COUNT(*) FROM thread_meta WHERE $CACHED") { it.getLong(0) to it.getLong(1) })
    val shellBytes = checkNotNull(queryOne("SELECT COALESCE(SUM(bytes), 0) FROM shell_cache") { it.getLong(0) })
    val snapshotBytes = queryOne("SELECT COALESCE(SUM(length(data)), 0) FROM host_snapshot") { it.getLong(0) } ?: 0L
    var totalBytes = threadBytes + shellBytes + snapshotBytes
    var totalThreads = count
    var overBytes = totalBytes - budget.maxBytes
    if (overBytes > 0 && snapshotBytes > 0) {
      onSnapshotsEvicted()
      for ((id, bytes) in query("SELECT rowid, length(data) FROM host_snapshot ORDER BY rowid") { it.getLong(0) to it.getLong(1) }) {
        exec("DELETE FROM host_snapshot WHERE rowid = ?", id)
        overBytes -= bytes
        totalBytes -= bytes
        if (overBytes <= 0) break
      }
    }
    var overCount = totalThreads - budget.maxThreads
    if (overBytes <= 0 && overCount <= 0) {
      upperBytes = totalBytes
      upperThreads = totalThreads
      budgetKnown = true
      return emptyList()
    }
    val threads =
      query("SELECT env, gen, thread, COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0), last_open IS NOT NULL FROM thread_meta WHERE $CACHED ORDER BY COALESCE(last_open, 0)") {
        Victim(CacheKey(Owner(EnvironmentId(it.getText(0)), it.getLong(1)), CacheResource.Thread(ThreadId(it.getText(2)))), it.getLong(3), it.getLong(4) != 0L)
      }
    val shells = query("SELECT env, gen, bytes FROM shell_cache ORDER BY bytes DESC") { Victim(CacheKey(Owner(EnvironmentId(it.getText(0)), it.getLong(1)), CacheResource.Shell), it.getLong(2), wasOpened = false) }
    val (older, newer) = (threads + shells).partition { it.wasOpened || it.key !in fresh }
    val evicted = ArrayList<CacheEvent>()
    for (victim in older + newer) {
      if (overBytes <= 0 && overCount <= 0) break
      if (overBytes <= 0 && victim.key.resource == CacheResource.Shell) continue
      when (val resource = victim.key.resource) {
        is CacheResource.Thread -> {
          deleteThread(victim.key.owner, resource.id)
          overCount--
          totalThreads--
        }
        CacheResource.Shell -> exec("DELETE FROM shell_cache WHERE env = ? AND gen = ?", victim.key.owner.env.value, victim.key.owner.gen)
      }
      overBytes -= victim.bytes
      totalBytes -= victim.bytes
      evicted += CacheEvent.Evicted(victim.key)
    }
    upperBytes = totalBytes.coerceAtLeast(0L)
    upperThreads = totalThreads.coerceAtLeast(0L)
    budgetKnown = true
    return evicted
  }

  private fun shellSig(basis: Blob?, state: Blob): Triple<Int, Long, Long> =
    Triple(state.size + (basis?.size ?: 0), blobHash(state), basis?.let(::blobHash) ?: 0L)

  private fun packSnapshot(blob: Blob): Blob {
    val bytes = blob.shared()
    if (bytes.size !in SNAPSHOT_COMPRESS_MIN_BYTES..MAX_SNAPSHOT_DECOMPRESSED_BYTES) return blob
    return deflateBlobWithHeader(bytes, SNAPSHOT_COMPRESS_MAGIC, SNAPSHOT_COMPRESS_FORMAT)?.let(Blob::adopt) ?: blob
  }

  private fun unpackSnapshot(blob: Blob): Blob {
    val bytes = blob.shared()
    if (bytes.size < SNAPSHOT_COMPRESS_HEADER_BYTES || (bytes[0].toInt() and 0xFF) != SNAPSHOT_COMPRESS_MAGIC || (bytes[1].toInt() and 0xFF) != SNAPSHOT_COMPRESS_FORMAT) return blob
    val expectedSize =
      ((bytes[2].toInt() and 0xFF) shl 24) or
        ((bytes[3].toInt() and 0xFF) shl 16) or
        ((bytes[4].toInt() and 0xFF) shl 8) or
        (bytes[5].toInt() and 0xFF)
    if (expectedSize <= 0 || expectedSize > MAX_SNAPSHOT_DECOMPRESSED_BYTES) return blob
    val bodyLength = bytes.size - SNAPSHOT_COMPRESS_HEADER_BYTES
    if (bodyLength <= 0) return blob
    return Blob.adopt(inflateBlob(bytes, SNAPSHOT_COMPRESS_HEADER_BYTES, bodyLength, expectedSize))
  }

  private fun blobHash(blob: Blob): Long {
    val bytes = blob.shared()
    var hash = -3750763034362895579L
    for (byte in bytes) hash = (hash xor (byte.toLong() and 0xFF)) * 1099511628211L
    return hash
  }

  private fun openWriter(): Sql {
    val sql = Sql(driver.open(path))
    try {
      sql.queryOne("PRAGMA busy_timeout=5000") {}
      sql.script("PRAGMA cache_size=-512")
      if (sql.queryOne("PRAGMA journal_mode") { it.getText(0) }?.equals("wal", ignoreCase = true) != true) {
        sql.queryOne("PRAGMA journal_mode=WAL") {}
      }
      if (sql.queryOne("PRAGMA auto_vacuum") { it.getLong(0) } == 1L) {
        sql.script("PRAGMA auto_vacuum=INCREMENTAL")
      }
      sql.script("PRAGMA synchronous=NORMAL")
      sql.queryOne("PRAGMA wal_autocheckpoint=1000") {}
      sql.queryOne("PRAGMA journal_size_limit=$WAL_KEPT_BYTES") {}
      budgetKnown = false
      return sql
    } catch (failure: Throwable) {
      runCatching { sql.close() }
      throw failure
    }
  }
}
