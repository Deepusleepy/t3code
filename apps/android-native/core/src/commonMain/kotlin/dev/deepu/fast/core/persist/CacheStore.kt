package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

  /** A complete resume base: its cursor, basis and both blobs commit together. */
  class ThreadBase(override val owner: Owner, val thread: ThreadId, override val revision: Long, val basis: Blob, val seq: Long, val paint: Blob, val resume: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** New paint over the last complete base, which keeps its own cursor and is never rewritten. */
  class ThreadPaint(override val owner: Owner, val thread: ThreadId, override val revision: Long, val paint: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** The base can no longer be resumed from: its cursor and resume blob go and its paint stays, replaced by [paint] when one is given. */
  class ThreadUnresumable(override val owner: Owner, val thread: ThreadId, override val revision: Long, val paint: Blob? = null) : CacheChange {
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
  data class WriteFailed(val keys: Set<CacheKey>, val retiring: Set<EnvironmentId>, val failure: Throwable) : CacheEvent

  /** A stored blob from another format version or damaged. It reads as a miss; the next write replaces it. */
  data class Unreadable(val key: CacheKey, val failure: BlobFormatException) : CacheEvent

  /**
   * The deletions of [keys] did not commit, and neither the cache file nor the note kept outside it
   * could be marked. The threads read as gone for as long as this process lives; if it ends before
   * a later write commits them, the next open may show them again.
   */
  data class DeletionUnrecorded(val keys: Set<CacheKey>, val failure: Throwable) : CacheEvent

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

data class CacheBudget(val maxBytes: Long = 32L * 1024 * 1024, val maxThreads: Int = 256, val maxUnreadEvents: Int = 1024)

class ResumeBase(val basis: Blob, val seq: Long, val resume: Blob)

class StoredShell(val basis: Blob?, val state: Blob)

class ThreadManifest(val seq: Long?, val bytes: Long, val lastOpenMs: Long?)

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
    const val SCHEMA = 4

    internal const val MANIFEST =
      "SELECT seq, COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0), last_open FROM thread_meta WHERE env = ? AND gen = ? AND thread = ? AND (paint_bytes IS NOT NULL OR resume_bytes IS NOT NULL)"

    internal const val MANIFESTS =
      "SELECT thread, seq, COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0), last_open FROM thread_meta WHERE env = ? AND gen = ? AND (paint_bytes IS NOT NULL OR resume_bytes IS NOT NULL)"

    private const val CACHED = "(paint_bytes IS NOT NULL OR resume_bytes IS NOT NULL)"

    private val create =
      listOf(
        "CREATE TABLE thread_meta(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, last_open INTEGER, seq INTEGER, paint_bytes INTEGER, resume_bytes INTEGER, PRIMARY KEY(env, gen, thread), CHECK ((seq IS NULL) = (resume_bytes IS NULL))) WITHOUT ROWID",
        "CREATE TABLE thread_paint(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, paint BLOB NOT NULL, PRIMARY KEY(env, gen, thread))",
        "CREATE TABLE thread_resume(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, basis BLOB NOT NULL, resume BLOB NOT NULL, PRIMARY KEY(env, gen, thread))",
        "CREATE TABLE shell_cache(env TEXT NOT NULL, gen INTEGER NOT NULL, bytes INTEGER NOT NULL, basis BLOB, state BLOB NOT NULL, PRIMARY KEY(env, gen))",
        "CREATE TRIGGER thread_rows_follow_meta AFTER DELETE ON thread_meta BEGIN DELETE FROM thread_paint WHERE env = old.env AND gen = old.gen AND thread = old.thread; DELETE FROM thread_resume WHERE env = old.env AND gen = old.gen AND thread = old.thread; END",
      )

    private const val STALE = 0
    private const val MAX_FENCES = 1024
    private const val MAX_TOMBSTONES = 4096

    internal class OpenedReader(val reader: Sql, val serialReader: CoroutineDispatcher, val oldest: List<Pair<EnvironmentId, Long>>) {
      suspend fun close() = withContext(serialReader + NonCancellable) { reader.close() }
    }

    internal suspend fun openRaw(
      driver: SQLiteDriver,
      path: String,
      deleteFiles: (String) -> Unit,
      readerDispatcher: CoroutineDispatcher,
    ): OpenedReader {
      val serialReader = readerDispatcher.limitedParallelism(1)
      return withContext(serialReader) {
        val reader = openReader(driver, path) ?: run {
          deleteFiles(path)
          create(driver, path)
          openReader(driver, path) ?: error("cache.db unreadable after recreation")
        }
        val oldest =
          try {
            reader.query("SELECT env, MIN(gen) FROM (SELECT env, gen FROM thread_meta UNION ALL SELECT env, gen FROM shell_cache) GROUP BY env") { EnvironmentId(it.getText(0)) to it.getLong(1) }
          } catch (failure: Throwable) {
            runCatching { reader.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
          }
        OpenedReader(reader, serialReader, oldest)
      }
    }

    internal fun attach(
      driver: SQLiteDriver,
      path: String,
      opened: OpenedReader,
      writerDispatcher: CoroutineDispatcher,
      scope: CoroutineScope,
      events: CacheEventStream,
      grants: GrantFloors,
      staleFlag: CacheStaleFlag,
      budget: CacheBudget = CacheBudget(),
    ): CacheStore =
      CacheStore(driver, path, opened.reader, opened.serialReader, writerDispatcher.limitedParallelism(1), scope, budget, events, staleFlag).apply {
        for ((env, gen) in opened.oldest) if (gen < grants.floor(env)) retire(env, grants.floor(env))
      }

    /**
     * Opens only the reader. A file from another schema, one SQLite cannot read, or one a failed
     * deletion marked stale is deleted with its journal files and created afresh. Rows of grants
     * below [grants] are hidden at once and deleted by the writer.
     */
    suspend fun open(
      driver: SQLiteDriver,
      path: String,
      deleteFiles: (String) -> Unit,
      readerDispatcher: CoroutineDispatcher,
      writerDispatcher: CoroutineDispatcher,
      scope: CoroutineScope,
      events: CacheEventStream,
      grants: GrantFloors,
      staleFlag: CacheStaleFlag,
      budget: CacheBudget = CacheBudget(),
    ): CacheStore = attach(driver, path, openRaw(driver, path, deleteFiles, readerDispatcher), writerDispatcher, scope, events, grants, staleFlag, budget)

    private fun openReader(driver: SQLiteDriver, path: String): Sql? {
      val sql = runCatching { Sql(driver.open(path)) }.getOrNull() ?: return null
      val current =
        runCatching {
            sql.queryOne("PRAGMA busy_timeout=5000") {}
            sql.queryOne("PRAGMA user_version") { it.getLong(0) } == SCHEMA.toLong()
          }
          .getOrDefault(false)
      if (current) {
        sql.script("PRAGMA query_only=1")
        return sql
      }
      runCatching { sql.close() }
      return null
    }

    private fun create(driver: SQLiteDriver, path: String) {
      val sql = Sql(driver.open(path))
      try {
        sql.queryOne("PRAGMA journal_mode=WAL") {}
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
    class Change(val change: CacheChange) : Command

    class Opened(val owner: Owner, val thread: ThreadId, val atMs: Long) : Command

    class Retire(val env: EnvironmentId, val belowGen: Long, val done: CompletableDeferred<Unit>) : Command

    class Flush(val done: CompletableDeferred<Unit>) : Command
  }

  /** [deleting] counts deletions submitted and not yet seen by the writer; [deleted] holds those it saw and has not committed. */
  private class Hidden(val retiredBelow: Map<EnvironmentId, Long>, val deleted: Set<CacheKey>, val deleting: Map<CacheKey, Int>) {
    fun owner(owner: Owner): Boolean = owner.gen < (retiredBelow[owner.env] ?: Long.MIN_VALUE)

    fun key(key: CacheKey): Boolean = owner(key.owner) || key in deleted || key in deleting

    fun submitted(key: CacheKey): Hidden = Hidden(retiredBelow, deleted, deleting + (key to (deleting[key] ?: 0) + 1))

    fun staged(key: CacheKey, unfinished: Boolean): Hidden {
      val left = (deleting[key] ?: 1) - 1
      return Hidden(retiredBelow, if (unfinished) deleted + key else deleted, if (left > 0) deleting + (key to left) else deleting - key)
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

  fun submit(change: CacheChange) {
    if (change is CacheChange.Deletion) updateHidden { it.submitted(change.key) }
    enqueue(Command.Change(change))
  }

  /** A cached open: one tiny row, no blob. */
  fun opened(owner: Owner, thread: ThreadId, atMs: Long) = enqueue(Command.Opened(owner, thread, atMs))

  /**
   * Hides every row of [env] below [belowGen] at once, deletes them, and refuses later writes for
   * them. Completes when the rows are gone; fails with the write failure, after which they still
   * read as gone and are deleted with the next write or at the next open.
   */
  fun retire(env: EnvironmentId, belowGen: Long): Deferred<Unit> {
    updateHidden { Hidden(it.retiredBelow + (env to maxOf(belowGen, it.retiredBelow[env] ?: Long.MIN_VALUE)), it.deleted, it.deleting) }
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

  suspend fun manifest(owner: Owner, thread: ThreadId): ThreadManifest? {
    if (hidden.load().key(CacheKey(owner, CacheResource.Thread(thread)))) return null
    return read { queryOne(MANIFEST, owner.env.value, owner.gen, thread.value) { ThreadManifest(it.long(0), it.getLong(1), it.long(2)) } }
  }

  /** Every cached thread of [owner] in one read of the manifest table. */
  suspend fun manifests(owner: Owner): Map<ThreadId, ThreadManifest> {
    val hidden = hidden.load()
    if (hidden.owner(owner)) return emptyMap()
    val rows = read { query(MANIFESTS, owner.env.value, owner.gen) { ThreadId(it.getText(0)) to ThreadManifest(it.long(1), it.getLong(2), it.long(3)) } }
    return rows.filterNot { hidden.key(CacheKey(owner, CacheResource.Thread(it.first))) }.toMap()
  }

  suspend fun paint(owner: Owner, thread: ThreadId): Blob? {
    if (hidden.load().key(CacheKey(owner, CacheResource.Thread(thread)))) return null
    return read { queryOne("SELECT paint FROM thread_paint WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value) { it.blob(0) } }
  }

  /** Decodes in the caller's context, off the reader. A blob [codec] cannot read is a miss, reported as [CacheEvent.Unreadable]. */
  suspend fun <T> paint(owner: Owner, thread: ThreadId, codec: BlobCodec<T>): T? {
    val blob = paint(owner, thread) ?: return null
    return try {
      codec.decode(blob)
    } catch (unreadable: BlobFormatException) {
      events.emit(CacheEvent.Unreadable(CacheKey(owner, CacheResource.Thread(thread)), unreadable))
      null
    }
  }

  internal fun <T> readPaintAsync(
    owner: Owner,
    thread: ThreadId,
    codec: BlobCodec<T>,
    scope: CoroutineScope,
    onError: (Exception) -> Unit,
    onResult: (T?) -> Unit,
  ) {
    scope.launch(readerDispatcher) {
      val key = CacheKey(owner, CacheResource.Thread(thread))
      if (hidden.load().key(key)) {
        onResult(null)
        return@launch
      }
      val blob =
        try {
          reader.queryOne("SELECT paint FROM thread_paint WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value) { it.blob(0) }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onError(failure)
          onResult(null)
          return@launch
        }
      if (blob == null) {
        onResult(null)
        return@launch
      }
      val decoded =
        try {
          codec.decode(blob)
        } catch (unreadable: BlobFormatException) {
          events.emit(CacheEvent.Unreadable(key, unreadable))
          null
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onError(failure)
          null
        }
      onResult(decoded)
    }
  }

  suspend fun resumeBase(owner: Owner, thread: ThreadId): ResumeBase? {
    if (hidden.load().key(CacheKey(owner, CacheResource.Thread(thread)))) return null
    return read {
      queryOne(
        "SELECT r.basis, m.seq, r.resume FROM thread_resume r JOIN thread_meta m ON m.env = r.env AND m.gen = r.gen AND m.thread = r.thread WHERE r.env = ? AND r.gen = ? AND r.thread = ?",
        owner.env.value, owner.gen, thread.value,
      ) { ResumeBase(Blob.adopt(it.getBlob(0)), it.getLong(1), Blob.adopt(it.getBlob(2))) }
    }
  }

  suspend fun shell(owner: Owner): StoredShell? {
    if (hidden.load().key(CacheKey(owner, CacheResource.Shell))) return null
    return read { queryOne("SELECT basis, state FROM shell_cache WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { StoredShell(it.blob(0), checkNotNull(it.blob(1))) } }
  }

  internal fun readShellAsync(owner: Owner, scope: CoroutineScope, onResult: (StoredShell?, Exception?) -> Unit) {
    scope.launch(readerDispatcher) {
      if (hidden.load().key(CacheKey(owner, CacheResource.Shell))) {
        onResult(null, null)
        return@launch
      }
      val row =
        try {
          reader.queryOne("SELECT basis, state FROM shell_cache WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { StoredShell(it.blob(0), checkNotNull(it.blob(1))) }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onResult(null, failure)
          return@launch
        }
      onResult(row, null)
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

  private inline fun updateHidden(change: (Hidden) -> Hidden) {
    while (true) {
      val current = hidden.load()
      if (hidden.compareAndSet(current, change(current))) return
    }
  }

  private suspend fun runWriter() {
    try {
      for (first in inbox) {
        val batch = arrayListOf(first)
        while (true) batch += inbox.tryReceive().getOrNull() ?: break
        commit(batch)
      }
      if (unfinishedDeletions.isNotEmpty() || unfinishedRetirements.isNotEmpty()) write(emptyMap(), emptyMap())
    } finally {
      withContext(NonCancellable) { writer?.close() }
      writer = null
    }
  }

  private fun stopTakingWrites(cause: Throwable?) {
    val reason = if (cause == null || cause is CancellationException) IllegalStateException("cache store closed", cause) else cause
    inbox.close(reason)
    while (true) {
      when (val left = inbox.tryReceive().getOrNull() ?: break) {
        is Command.Flush -> left.done.completeExceptionally(reason)
        is Command.Retire -> left.done.completeExceptionally(reason)
        is Command.Change, is Command.Opened -> Unit
      }
    }
    writerSupervisor.complete()
  }

  private suspend fun commit(batch: List<Command>) {
    val pending = LinkedHashMap<CacheKey, CacheChange>()
    val opens = LinkedHashMap<Pair<Owner, ThreadId>, Long>()
    val waiting = ArrayList<CompletableDeferred<Unit>>()
    val retired = ArrayList<CompletableDeferred<Unit>>()
    try {
      for (command in batch) {
        when (command) {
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
        }
      }
      val failed = if (pending.isNotEmpty() || opens.isNotEmpty() || unfinishedRetirements.isNotEmpty() || unfinishedDeletions.isNotEmpty()) write(pending, opens) else null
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
    updateHidden { it.staged(change.key, taken) }
  }

  private fun accept(change: CacheChange, pending: MutableMap<CacheKey, CacheChange>): Boolean {
    val key = change.key
    if (hidden.load().owner(key.owner)) return false
    val queued = pending[key]
    if ((change is CacheChange.ThreadPaint || change is CacheChange.ThreadUnresumable) && key in tombstones && queued !is CacheChange.ThreadBase) return false
    val newest = accepted[key]
    if (newest == null && change.revision <= acceptedFloor) return false
    if (newest != null && change.revision <= newest && retryable[key] != change.revision) return false
    accepted[key] = maxOf(change.revision, newest ?: Long.MIN_VALUE)
    retryable.remove(key)
    if (change is CacheChange.ThreadDeleted) {
      tombstones += key
      if (tombstones.size > MAX_TOMBSTONES) tombstones.remove(tombstones.first())
    }
    pending[key] = merged(queued, change)
    return true
  }

  private fun merged(queued: CacheChange?, change: CacheChange): CacheChange =
    when {
      change is CacheChange.ThreadPaint && queued is CacheChange.ThreadBase -> CacheChange.ThreadBase(queued.owner, queued.thread, change.revision, queued.basis, queued.seq, change.paint, queued.resume)
      change is CacheChange.ThreadPaint && queued is CacheChange.ThreadUnresumable -> CacheChange.ThreadUnresumable(change.owner, change.thread, change.revision, change.paint)
      change is CacheChange.ThreadUnresumable && change.paint == null -> CacheChange.ThreadUnresumable(change.owner, change.thread, change.revision, paintOf(queued))
      else -> change
    }

  private fun paintOf(queued: CacheChange?): Blob? =
    when (queued) {
      is CacheChange.ThreadBase -> queued.paint
      is CacheChange.ThreadPaint -> queued.paint
      is CacheChange.ThreadUnresumable -> queued.paint
      else -> null
    }

  private fun boundFences() {
    if (accepted.size <= MAX_FENCES) return
    for ((key, revision) in accepted.entries.sortedBy { it.value }.take(accepted.size - MAX_FENCES / 2)) {
      if (key in retryable || key in unfinishedDeletions) continue
      accepted.remove(key)
      acceptedFloor = maxOf(acceptedFloor, revision)
    }
  }

  private suspend fun write(pending: Map<CacheKey, CacheChange>, opens: Map<Pair<Owner, ThreadId>, Long>): Exception? {
    val retiring = LinkedHashMap(unfinishedRetirements)
    val deleting = LinkedHashMap(unfinishedDeletions)
    val written = ArrayList<CacheEvent>()
    try {
      val sql = writer ?: openWriter().also { writer = it }
      sql.transaction {
        for ((env, belowGen) in retiring) {
          exec("DELETE FROM thread_meta WHERE env = ? AND gen < ?", env.value, belowGen)
          exec("DELETE FROM shell_cache WHERE env = ? AND gen < ?", env.value, belowGen)
        }
        for ((key, deletion) in deleting) {
          apply(deletion)
          if (key !in pending) written += CacheEvent.Durable(key, deletion.revision)
        }
        for ((key, change) in pending) {
          if (change !is CacheChange.Deletion) apply(change)
          written += CacheEvent.Durable(key, change.revision)
        }
        for ((at, atMs) in opens) {
          exec(
            "INSERT INTO thread_meta(env, gen, thread, last_open) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET last_open = MAX(COALESCE(last_open, excluded.last_open), excluded.last_open)",
            at.first.env.value, at.first.gen, at.second.value, atMs,
          )
        }
        if (pending.values.any { it !is CacheChange.Deletion }) written += enforceBudget(pending.keys)
        if (markedStale) script("PRAGMA user_version=$SCHEMA")
      }
    } catch (failure: Exception) {
      for ((key, change) in pending) retryable[key] = change.revision
      if (unfinishedDeletions.isNotEmpty()) markStale(failure)
      events.emit(CacheEvent.WriteFailed(pending.keys + deleting.keys, retiring.keys.toSet(), failure))
      return failure
    }
    markedStale = false
    lowerStaleFlag()
    for ((env, belowGen) in retiring) if (unfinishedRetirements[env] == belowGen) unfinishedRetirements.remove(env)
    unfinishedDeletions.clear()
    for ((key, change) in pending) if (change is CacheChange.ThreadBase) tombstones -= key
    publishDeletions()
    for (event in written) events.emit(event)
    return null
  }

  private fun publishDeletions() {
    val deleted = unfinishedDeletions.keys.toSet()
    if (hidden.load().deleted != deleted) updateHidden { Hidden(it.retiredBelow, deleted, it.deleting) }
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

  private fun Sql.apply(change: CacheChange) {
    val env = change.owner.env.value
    val gen = change.owner.gen
    when (change) {
      is CacheChange.ThreadBase -> {
        val thread = change.thread.value
        exec("INSERT INTO thread_paint(env, gen, thread, paint) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint = excluded.paint", env, gen, thread, change.paint)
        exec("INSERT INTO thread_resume(env, gen, thread, basis, resume) VALUES (?, ?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET basis = excluded.basis, resume = excluded.resume", env, gen, thread, change.basis, change.resume)
        exec(
          "INSERT INTO thread_meta(env, gen, thread, seq, paint_bytes, resume_bytes) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET seq = excluded.seq, paint_bytes = excluded.paint_bytes, resume_bytes = excluded.resume_bytes",
          env, gen, thread, change.seq, change.paint.size, change.basis.size + change.resume.size,
        )
      }
      is CacheChange.ThreadPaint -> {
        val thread = change.thread.value
        exec("INSERT INTO thread_paint(env, gen, thread, paint) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint = excluded.paint", env, gen, thread, change.paint)
        exec("INSERT INTO thread_meta(env, gen, thread, paint_bytes) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint_bytes = excluded.paint_bytes", env, gen, thread, change.paint.size)
      }
      is CacheChange.ThreadUnresumable -> {
        val thread = change.thread.value
        exec("DELETE FROM thread_resume WHERE env = ? AND gen = ? AND thread = ?", env, gen, thread)
        exec("UPDATE thread_meta SET seq = NULL, resume_bytes = NULL WHERE env = ? AND gen = ? AND thread = ?", env, gen, thread)
        change.paint?.let { paint ->
          exec("INSERT INTO thread_paint(env, gen, thread, paint) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint = excluded.paint", env, gen, thread, paint)
          exec("INSERT INTO thread_meta(env, gen, thread, paint_bytes) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET paint_bytes = excluded.paint_bytes", env, gen, thread, paint.size)
        }
      }
      is CacheChange.ThreadDeleted -> deleteThread(change.owner, change.thread)
      is CacheChange.Shell ->
        exec(
          "INSERT INTO shell_cache(env, gen, bytes, basis, state) VALUES (?, ?, ?, ?, ?) ON CONFLICT(env, gen) DO UPDATE SET bytes = excluded.bytes, basis = excluded.basis, state = excluded.state",
          env, gen, change.state.size + (change.basis?.size ?: 0), change.basis, change.state,
        )
      is CacheChange.ShellGone -> exec("DELETE FROM shell_cache WHERE env = ? AND gen = ?", env, gen)
    }
  }

  private fun Sql.deleteThread(owner: Owner, thread: ThreadId) = exec("DELETE FROM thread_meta WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value)

  private class Victim(val key: CacheKey, val bytes: Long)

  private fun Sql.enforceBudget(fresh: Set<CacheKey>): List<CacheEvent> {
    val (threadBytes, count) = checkNotNull(queryOne("SELECT COALESCE(SUM(COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0)), 0), COUNT(*) FROM thread_meta WHERE $CACHED") { it.getLong(0) to it.getLong(1) })
    val shellBytes = checkNotNull(queryOne("SELECT COALESCE(SUM(bytes), 0) FROM shell_cache") { it.getLong(0) })
    var overBytes = threadBytes + shellBytes - budget.maxBytes
    var overCount = count - budget.maxThreads
    if (overBytes <= 0 && overCount <= 0) return emptyList()
    val threads =
      query("SELECT env, gen, thread, COALESCE(paint_bytes, 0) + COALESCE(resume_bytes, 0) FROM thread_meta WHERE $CACHED ORDER BY COALESCE(last_open, 0)") {
        Victim(CacheKey(Owner(EnvironmentId(it.getText(0)), it.getLong(1)), CacheResource.Thread(ThreadId(it.getText(2)))), it.getLong(3))
      }
    val shells = query("SELECT env, gen, bytes FROM shell_cache ORDER BY bytes DESC") { Victim(CacheKey(Owner(EnvironmentId(it.getText(0)), it.getLong(1)), CacheResource.Shell), it.getLong(2)) }
    val (older, newer) = (threads + shells).partition { it.key !in fresh }
    val evicted = ArrayList<CacheEvent>()
    for (victim in older + newer) {
      if (overBytes <= 0 && overCount <= 0) break
      if (overBytes <= 0 && victim.key.resource == CacheResource.Shell) continue
      when (val resource = victim.key.resource) {
        is CacheResource.Thread -> {
          deleteThread(victim.key.owner, resource.id)
          overCount--
        }
        CacheResource.Shell -> exec("DELETE FROM shell_cache WHERE env = ? AND gen = ?", victim.key.owner.env.value, victim.key.owner.gen)
      }
      overBytes -= victim.bytes
      evicted += CacheEvent.Evicted(victim.key)
    }
    return evicted
  }

  private fun openWriter(): Sql {
    val sql = Sql(driver.open(path))
    try {
      sql.queryOne("PRAGMA busy_timeout=5000") {}
      sql.script("PRAGMA synchronous=NORMAL")
      return sql
    } catch (failure: Throwable) {
      runCatching { sql.close() }
      throw failure
    }
  }
}
