package dev.deepu.fast.core.persist

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface CacheResource {
  data class Thread(val id: ThreadId) : CacheResource

  data object Shell : CacheResource
}

data class CacheKey(val owner: Owner, val resource: CacheResource)

/**
 * One serialized change for one resource. Revisions are per resource and increase; the writer
 * drops a change at or below the newest revision it accepted for that resource.
 */
sealed interface CacheChange {
  val key: CacheKey
  val revision: Long

  /** A complete resume base: its cursor, basis and both blobs commit together. */
  class ThreadBase(owner: Owner, thread: ThreadId, override val revision: Long, val basis: Blob, val seq: Long, val paint: Blob, val resume: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** New paint over the last complete base, which keeps its own cursor. */
  class ThreadPaint(owner: Owner, thread: ThreadId, override val revision: Long, val paint: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  /** Authoritative deletion: the row goes and older pending writes for it are fenced. */
  class ThreadDeleted(owner: Owner, thread: ThreadId, override val revision: Long) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Thread(thread))
  }

  class ShellPaint(owner: Owner, override val revision: Long, val paint: Blob) : CacheChange {
    override val key = CacheKey(owner, CacheResource.Shell)
  }
}

sealed interface CacheEvent {
  /** [revision] is exactly the newest revision of [key] now on disk. */
  data class Durable(val key: CacheKey, val revision: Long) : CacheEvent

  /** The budget pushed the row out. A resume that relied on it is gone with it. */
  data class Evicted(val key: CacheKey) : CacheEvent

  data class WriteFailed(val keys: Set<CacheKey>, val failure: Throwable) : CacheEvent

  /** A stored blob from another format version or damaged. It reads as a miss; the next write replaces it. */
  data class Unreadable(val key: CacheKey, val failure: BlobFormatException) : CacheEvent
}

data class CacheBudget(val maxBytes: Long = 32L * 1024 * 1024, val maxThreads: Int = 256)

class ResumeBase(val basis: Blob, val seq: Long, val resume: Blob)

class ThreadManifest(val seq: Long?, val bytes: Long, val lastOpenMs: Long?)

/**
 * cache.db: disposable, rebuilt from the server whenever it is missing, stale or broken. One reader
 * connection opens at start; the writer opens on the first write. Writes are queued as immutable
 * change sets and committed in batches, one transaction per batch, off the caller's thread.
 */
class CacheStore private constructor(
  private val driver: SQLiteDriver,
  private val path: String,
  private val reader: Sql,
  private val readerDispatcher: CoroutineDispatcher,
  private val writerDispatcher: CoroutineDispatcher,
  scope: CoroutineScope,
  private val budget: CacheBudget,
  private val onEvent: (CacheEvent) -> Unit,
) {
  companion object {
    const val SCHEMA = 1

    private val create =
      listOf(
        "CREATE TABLE thread_cache(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, seq INTEGER, bytes INTEGER NOT NULL, basis BLOB, paint BLOB NOT NULL, resume BLOB, PRIMARY KEY(env, gen, thread))",
        "CREATE INDEX thread_cache_manifest ON thread_cache(env, gen, thread, seq, bytes)",
        "CREATE TABLE thread_access(env TEXT NOT NULL, gen INTEGER NOT NULL, thread TEXT NOT NULL, last_open INTEGER NOT NULL, PRIMARY KEY(env, gen, thread)) WITHOUT ROWID",
        "CREATE TABLE shell_cache(env TEXT NOT NULL, gen INTEGER NOT NULL, bytes INTEGER NOT NULL, paint BLOB NOT NULL, PRIMARY KEY(env, gen))",
      )

    /**
     * Opens only the reader. A file from another schema, or one SQLite cannot read, is deleted
     * with its journal files and created afresh.
     */
    suspend fun open(
      driver: SQLiteDriver,
      path: String,
      deleteFiles: (String) -> Unit,
      readerDispatcher: CoroutineDispatcher,
      writerDispatcher: CoroutineDispatcher,
      scope: CoroutineScope,
      budget: CacheBudget = CacheBudget(),
      onEvent: (CacheEvent) -> Unit,
    ): CacheStore =
      withContext(readerDispatcher) {
        val reader = openReader(driver, path) ?: run {
          deleteFiles(path)
          create(driver, path)
          openReader(driver, path) ?: error("cache.db unreadable after recreation")
        }
        CacheStore(driver, path, reader, readerDispatcher, writerDispatcher, scope, budget, onEvent)
      }

    private fun openReader(driver: SQLiteDriver, path: String): Sql? {
      val sql = runCatching { Sql(driver.open(path)) }.getOrNull() ?: return null
      val current =
        runCatching {
            sql.queryOne("PRAGMA busy_timeout=5000") {}
            sql.queryOne("PRAGMA user_version") { it.getLong(0) } == SCHEMA.toLong()
          }
          .getOrDefault(false)
      if (current) {
        sql.exec("PRAGMA query_only=1")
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
          for (statement in create) exec(statement)
          exec("PRAGMA user_version=$SCHEMA")
        }
      } finally {
        sql.close()
      }
    }
  }

  private sealed interface Command {
    class Change(val change: CacheChange) : Command

    class Opened(val owner: Owner, val thread: ThreadId, val atMs: Long) : Command

    class Retire(val env: EnvironmentId, val belowGen: Long) : Command

    class Flush(val done: CompletableDeferred<Unit>) : Command
  }

  private val inbox = Channel<Command>(Channel.UNLIMITED)
  private val writerJob = scope.launch(writerDispatcher, CoroutineStart.LAZY) { runWriter() }
  private var writer: Sql? = null
  private val accepted = HashMap<CacheKey, Long>()
  private val retiredBelow = HashMap<EnvironmentId, Long>()

  fun submit(change: CacheChange) = enqueue(Command.Change(change))

  /** A cached open: one tiny row, no blob. */
  fun opened(owner: Owner, thread: ThreadId, atMs: Long) = enqueue(Command.Opened(owner, thread, atMs))

  /** Drops every row and pending write of [env] below [belowGen], and refuses later ones. */
  fun retire(env: EnvironmentId, belowGen: Long) = enqueue(Command.Retire(env, belowGen))

  /** Suspends until everything submitted before this call is committed or dropped. */
  suspend fun flush() {
    val done = CompletableDeferred<Unit>()
    if (enqueue(Command.Flush(done))) done.await()
  }

  suspend fun manifest(owner: Owner, thread: ThreadId): ThreadManifest? =
    read {
      queryOne(
        "SELECT c.seq, c.bytes, a.last_open FROM thread_cache c LEFT JOIN thread_access a ON a.env = c.env AND a.gen = c.gen AND a.thread = c.thread WHERE c.env = ? AND c.gen = ? AND c.thread = ?",
        owner.env.value, owner.gen, thread.value,
      ) { ThreadManifest(it.long(0), it.getLong(1), it.long(2)) }
    }

  suspend fun paint(owner: Owner, thread: ThreadId): Blob? =
    read { queryOne("SELECT paint FROM thread_cache WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value) { it.blob(0) } }

  /** Decodes on the reader. A blob [codec] cannot read is a miss, reported as [CacheEvent.Unreadable]. */
  suspend fun <T> paint(owner: Owner, thread: ThreadId, codec: BlobCodec<T>): T? {
    val blob = paint(owner, thread) ?: return null
    return withContext(readerDispatcher) {
      try {
        codec.decode(blob)
      } catch (unreadable: BlobFormatException) {
        onEvent(CacheEvent.Unreadable(CacheKey(owner, CacheResource.Thread(thread)), unreadable))
        null
      }
    }
  }

  suspend fun resumeBase(owner: Owner, thread: ThreadId): ResumeBase? =
    read {
      queryOne("SELECT basis, seq, resume FROM thread_cache WHERE env = ? AND gen = ? AND thread = ? AND resume IS NOT NULL", owner.env.value, owner.gen, thread.value) {
        ResumeBase(it.blob(0)!!, it.getLong(1), it.blob(2)!!)
      }
    }

  suspend fun shellPaint(owner: Owner): Blob? = read { queryOne("SELECT paint FROM shell_cache WHERE env = ? AND gen = ?", owner.env.value, owner.gen) { it.blob(0) } }

  /** Stops taking writes, commits what is queued, and closes both connections. */
  suspend fun close() {
    inbox.close()
    writerJob.start()
    writerJob.join()
    withContext(readerDispatcher + NonCancellable) { reader.close() }
  }

  private fun enqueue(command: Command): Boolean {
    if (inbox.trySend(command).isFailure) return false
    writerJob.start()
    return true
  }

  private suspend fun <T> read(block: Sql.() -> T): T = withContext(readerDispatcher) { reader.block() }

  private suspend fun runWriter() {
    try {
      for (first in inbox) {
        val batch = arrayListOf(first)
        while (true) batch += inbox.tryReceive().getOrNull() ?: break
        commit(batch)
      }
    } finally {
      withContext(NonCancellable) { writer?.close() }
      writer = null
    }
  }

  private fun commit(batch: List<Command>) {
    val pending = LinkedHashMap<CacheKey, ArrayList<CacheChange>>()
    val opens = LinkedHashMap<Pair<Owner, ThreadId>, Long>()
    val retirements = ArrayList<Command.Retire>()
    val flushes = ArrayList<CompletableDeferred<Unit>>()
    for (command in batch) {
      when (command) {
        is Command.Change -> stage(command.change, pending)
        is Command.Opened -> if (!isRetired(command.owner)) opens[command.owner to command.thread] = maxOf(command.atMs, opens[command.owner to command.thread] ?: Long.MIN_VALUE)
        is Command.Retire -> {
          retiredBelow[command.env] = maxOf(command.belowGen, retiredBelow[command.env] ?: Long.MIN_VALUE)
          pending.keys.removeAll { isRetired(it.owner) }
          opens.keys.removeAll { isRetired(it.first) }
          accepted.keys.removeAll { isRetired(it.owner) }
          retirements += command
        }
        is Command.Flush -> flushes += command.done
      }
    }
    if (pending.isNotEmpty() || opens.isNotEmpty() || retirements.isNotEmpty()) write(pending, opens, retirements)
    for (done in flushes) done.complete(Unit)
  }

  private fun stage(change: CacheChange, pending: LinkedHashMap<CacheKey, ArrayList<CacheChange>>) {
    if (isRetired(change.key.owner)) return
    val newest = accepted[change.key]
    if (newest != null && change.revision <= newest) return
    accepted[change.key] = change.revision
    val queue = pending.getOrPut(change.key) { ArrayList(1) }
    when (change) {
      is CacheChange.ThreadPaint, is CacheChange.ShellPaint -> {
        if (queue.lastOrNull()?.let { it is CacheChange.ThreadPaint || it is CacheChange.ShellPaint } == true) queue.removeAt(queue.lastIndex)
        queue += change
      }
      is CacheChange.ThreadBase, is CacheChange.ThreadDeleted -> {
        queue.clear()
        queue += change
      }
    }
  }

  private fun isRetired(owner: Owner): Boolean = owner.gen < (retiredBelow[owner.env] ?: Long.MIN_VALUE)

  private fun write(pending: Map<CacheKey, List<CacheChange>>, opens: Map<Pair<Owner, ThreadId>, Long>, retirements: List<Command.Retire>) {
    val events = ArrayList<CacheEvent>()
    try {
      val sql = writer ?: openWriter().also { writer = it }
      sql.transaction {
        for (retire in retirements) {
          for (table in listOf("thread_cache", "thread_access", "shell_cache")) update("DELETE FROM $table WHERE env = ? AND gen < ?", retire.env.value, retire.belowGen)
        }
        for ((key, changes) in pending) {
          for (change in changes) apply(change)
          events += CacheEvent.Durable(key, changes.last().revision)
        }
        for ((at, atMs) in opens) {
          update(
            "INSERT INTO thread_access(env, gen, thread, last_open) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET last_open = MAX(last_open, excluded.last_open)",
            at.first.env.value, at.first.gen, at.second.value, atMs,
          )
        }
        events += enforceBudget()
      }
    } catch (failure: Exception) {
      onEvent(CacheEvent.WriteFailed(pending.keys, failure))
      return
    }
    events.forEach(onEvent)
  }

  private fun Sql.apply(change: CacheChange) {
    val owner = change.key.owner
    when (change) {
      is CacheChange.ThreadBase ->
        update(
          "INSERT INTO thread_cache(env, gen, thread, seq, bytes, basis, paint, resume) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(env, gen, thread) DO UPDATE SET seq = excluded.seq, bytes = excluded.bytes, basis = excluded.basis, paint = excluded.paint, resume = excluded.resume",
          owner.env.value, owner.gen, threadOf(change), change.seq, (change.basis.size + change.paint.size + change.resume.size).toLong(), change.basis, change.paint, change.resume,
        )
      is CacheChange.ThreadPaint ->
        update(
          "INSERT INTO thread_cache(env, gen, thread, seq, bytes, basis, paint, resume) VALUES (?, ?, ?, NULL, ?, NULL, ?, NULL) ON CONFLICT(env, gen, thread) DO UPDATE SET paint = excluded.paint, bytes = COALESCE(length(basis), 0) + length(excluded.paint) + COALESCE(length(resume), 0)",
          owner.env.value, owner.gen, threadOf(change), change.paint.size.toLong(), change.paint,
        )
      is CacheChange.ThreadDeleted -> {
        update("DELETE FROM thread_cache WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, threadOf(change))
        update("DELETE FROM thread_access WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, threadOf(change))
      }
      is CacheChange.ShellPaint ->
        update(
          "INSERT INTO shell_cache(env, gen, bytes, paint) VALUES (?, ?, ?, ?) ON CONFLICT(env, gen) DO UPDATE SET bytes = excluded.bytes, paint = excluded.paint",
          owner.env.value, owner.gen, change.paint.size.toLong(), change.paint,
        )
    }
  }

  private fun threadOf(change: CacheChange): String = (change.key.resource as CacheResource.Thread).id.value

  private fun Sql.enforceBudget(): List<CacheEvent> {
    val (bytes, count) =
      queryOne("SELECT (SELECT COALESCE(SUM(bytes), 0) FROM thread_cache) + (SELECT COALESCE(SUM(bytes), 0) FROM shell_cache), (SELECT COUNT(*) FROM thread_cache)") { it.getLong(0) to it.getLong(1) }!!
    if (bytes <= budget.maxBytes && count <= budget.maxThreads) return emptyList()
    var overBytes = bytes - budget.maxBytes
    var overCount = count - budget.maxThreads
    val victims =
      query(
        "SELECT c.env, c.gen, c.thread, c.bytes FROM thread_cache c LEFT JOIN thread_access a ON a.env = c.env AND a.gen = c.gen AND a.thread = c.thread ORDER BY COALESCE(a.last_open, 0), c.rowid"
      ) { Triple(Owner(EnvironmentId(it.getText(0)), it.getLong(1)), ThreadId(it.getText(2)), it.getLong(3)) }
    val evicted = ArrayList<CacheEvent>()
    for ((owner, thread, size) in victims) {
      if (overBytes <= 0 && overCount <= 0) break
      update("DELETE FROM thread_cache WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value)
      update("DELETE FROM thread_access WHERE env = ? AND gen = ? AND thread = ?", owner.env.value, owner.gen, thread.value)
      overBytes -= size
      overCount--
      evicted += CacheEvent.Evicted(CacheKey(owner, CacheResource.Thread(thread)))
    }
    return evicted
  }

  private fun openWriter(): Sql {
    val sql = Sql(driver.open(path))
    try {
      sql.queryOne("PRAGMA busy_timeout=5000") {}
      sql.exec("PRAGMA synchronous=NORMAL")
      return sql
    } catch (failure: Throwable) {
      runCatching { sql.close() }
      throw failure
    }
  }
}
