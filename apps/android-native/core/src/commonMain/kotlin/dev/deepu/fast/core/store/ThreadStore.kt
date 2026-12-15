package dev.deepu.fast.core.store

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.sync.Timestamps
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.sync.Collection
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.sync.VisibleRow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the thread screen shows before any sync work: written with the rows, read in one lookup. */
@Serializable
data class ScreenCache(val header: ThreadHeader, val pending: List<PendingCard>, val history: HistoryState, val modelLabel: String?)

data class CachedThread(val rows: List<FeedRow>, val screen: ScreenCache?, val oldestSortKey: Long?, val hasOlderRows: Boolean)

data class StoredProjection(val projection: ThreadProjection, val sequence: Long?)

data class StoredThreadCursor(val sequence: Long?, val resumeFlags: Int, val updatedAtMs: Long) {
  val canResume: Boolean
    get() = sequence != null && resumeFlags == 0
}

/** A sequence of -1 on disk means the projection is a display cache that cannot serve as a resume base. */
private const val NO_RESUME_BASE = -1L

class ThreadStore(private val db: Database) {
  private val rowSerializer = FeedRow.serializer()
  private val screenSerializer = ScreenCache.serializer()

  suspend fun readTail(ref: ThreadRef, limit: Int): CachedThread = db.readTransaction { readTailIn(this, ref, limit) }

  fun loadCursorIndex(scope: ReadScope): Map<ThreadRef, StoredThreadCursor> {
    val map = HashMap<ThreadRef, StoredThreadCursor>()
    scope.query("SELECT env, thread, sequence, resume_flags, updated_at_ms FROM thread_state") {
      val ref = ThreadRef(EnvironmentId(it.getText(0)), ThreadId(it.getText(1)))
      val seq = it.getLong(2).takeIf { s -> s != NO_RESUME_BASE }
      map[ref] = StoredThreadCursor(seq, it.getLong(3).toInt(), it.getLong(4))
    }
    return map
  }

  suspend fun readBefore(ref: ThreadRef, sortKey: Long, limit: Int): CachedThread =
    db.read {
      val raw =
        query(
          "SELECT sort_key, row FROM feed_rows WHERE env = ? AND thread = ? AND sort_key < ? ORDER BY sort_key DESC LIMIT ?",
          ref.environmentId.value, ref.threadId.value, sortKey, limit + 1,
        ) { it.getLong(0) to it.getText(1) }
      toCached(raw, limit, null)
    }

  fun readTailIn(scope: ReadScope, ref: ThreadRef, limit: Int): CachedThread {
    val raw =
      scope.query(
        "SELECT sort_key, row FROM feed_rows WHERE env = ? AND thread = ? ORDER BY sort_key DESC LIMIT ?",
        ref.environmentId.value, ref.threadId.value, limit + 1,
      ) { it.getLong(0) to it.getText(1) }
    val screen =
      scope.queryOne("SELECT screen FROM thread_state WHERE env = ? AND thread = ?", ref.environmentId.value, ref.threadId.value) {
        it.getText(0)
      }
    return toCached(raw, limit, screen?.let { WireJson.decodeFromString(screenSerializer, it) })
  }

  private fun toCached(raw: List<Pair<Long, String>>, limit: Int, screen: ScreenCache?): CachedThread {
    val page = if (raw.size > limit) raw.subList(0, limit) else raw
    val rows = ArrayList<FeedRow>(page.size)
    for (index in page.indices.reversed()) rows.add(WireJson.decodeFromString(rowSerializer, page[index].second))
    return CachedThread(rows, screen, page.lastOrNull()?.first, raw.size > limit)
  }

  fun loadProjection(scope: ReadScope, ref: ThreadRef): StoredProjection? {
    val state =
      scope.queryOne("SELECT sequence, meta, visible FROM thread_state WHERE env = ? AND thread = ?", ref.environmentId.value, ref.threadId.value) {
        Triple(it.getLong(0), it.getText(1), it.getText(2))
      } ?: return null
    val meta = WireJson.parseToJsonElement(state.second) as JsonObject
    val projection = ThreadProjection(meta.obj("thread") ?: return null, meta.requireString("updatedAt"))
    projection.historyCursor = meta.string("historyCursor")
    projection.hasMoreHistory = meta.bool("hasMoreHistory") ?: false
    projection.latestLocalTurnOrdinal = meta.long("latestLocalTurnOrdinal")
    projection.partialTimeline = meta.bool("partialTimeline") ?: false
    scope.query(
      "SELECT coll, id, ord, json FROM thread_records WHERE env = ? AND thread = ? ORDER BY coll, ord",
      ref.environmentId.value, ref.threadId.value,
    ) { statement ->
      projection[Collection.of(statement.getLong(0).toInt())].restore(
        statement.getText(1), statement.getLong(2), WireJson.parseToJsonElement(statement.getText(3)) as JsonObject,
      )
    }
    for (element in WireJson.parseToJsonElement(state.third) as JsonArray) {
      val row = element as JsonObject
      val sourceItemId = row.requireString("i")
      val item = row.obj("item") ?: projection.turnItems[sourceItemId] ?: return null
      projection.appendVisible(VisibleRow(row.requireString("v"), row.requireString("t"), sourceItemId, item))
    }
    projection.clearChanges()
    return StoredProjection(projection, state.first.takeIf { it != NO_RESUME_BASE })
  }

  /** Writes what changed since the last save, plus the cursor, in the caller's transaction. */
  fun saveProjection(
    scope: WriteScope,
    ref: ThreadRef,
    projection: ThreadProjection,
    sequence: Long?,
    replace: Boolean,
    screen: ScreenCache,
    accessedAtMs: Long = 0L,
  ) {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    if (replace) scope.execute("DELETE FROM thread_records WHERE env = ? AND thread = ?", env, thread)
    for ((collection, list) in projection.records) {
      if (!replace) {
        for (id in list.removed) scope.execute("DELETE FROM thread_records WHERE env = ? AND thread = ? AND coll = ? AND id = ?", env, thread, collection.code, id)
      }
      val ids = if (replace) list.values.map { it.requireString("id") } else list.dirty
      for (id in ids) {
        val record = list[id] ?: continue
        scope.execute(
          "INSERT OR REPLACE INTO thread_records(env, thread, coll, id, ord, json) VALUES (?, ?, ?, ?, ?, ?)",
          env, thread, collection.code, id, list.ordinalOf(id), record.toString(),
        )
      }
    }
    val resumeFlags =
      (if (projection.hasActiveSubagent()) 1 else 0) or
        (if (projection.hasPendingQuestionWithoutCard()) 2 else 0)
    val updatedAtMs = Timestamps.parseMs(projection.updatedAt) ?: 0L
    scope.execute(
      "INSERT INTO thread_state(env, thread, sequence, resume_flags, updated_at_ms, last_accessed_ms, meta, visible, screen) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(env, thread) DO UPDATE SET sequence = excluded.sequence, resume_flags = excluded.resume_flags, " +
        "updated_at_ms = excluded.updated_at_ms, last_accessed_ms = excluded.last_accessed_ms, screen = excluded.screen, " +
        "meta = CASE WHEN ? THEN excluded.meta ELSE meta END, visible = CASE WHEN ? THEN excluded.visible ELSE visible END",
      env, thread, sequence ?: NO_RESUME_BASE, resumeFlags, updatedAtMs, accessedAtMs,
      if (replace || projection.metaDirty) encodeMeta(projection) else "{}",
      if (replace || projection.visibleDirty) encodeVisible(projection) else "[]",
      WireJson.encodeToString(screenSerializer, screen),
      replace || projection.metaDirty, replace || projection.visibleDirty,
    )
  }

  fun evictOldThreads(scope: WriteScope, env: String, maxThreads: Int, keepIds: Set<String>) {
    val ordered =
      scope.query("SELECT thread FROM thread_state WHERE env = ? ORDER BY last_accessed_ms DESC", env) { it.getText(0) }
    if (ordered.size <= maxThreads) return
    val envId = EnvironmentId(env)
    for (index in maxThreads until ordered.size) {
      val id = ordered[index]
      if (id in keepIds) continue
      deleteThread(scope, ThreadRef(envId, ThreadId(id)))
    }
  }

  fun invalidateResumeBase(scope: WriteScope, ref: ThreadRef) {
    scope.execute("UPDATE thread_state SET sequence = ? WHERE env = ? AND thread = ?", NO_RESUME_BASE, ref.environmentId.value, ref.threadId.value)
  }

  private fun encodeMeta(projection: ThreadProjection): String =
    JsonObject(
        linkedMapOf(
          "thread" to projection.thread,
          "updatedAt" to JsonPrimitive(projection.updatedAt),
          "historyCursor" to (projection.historyCursor?.let(::JsonPrimitive) ?: JsonNull),
          "hasMoreHistory" to JsonPrimitive(projection.hasMoreHistory),
          "latestLocalTurnOrdinal" to (projection.latestLocalTurnOrdinal?.let(::JsonPrimitive) ?: JsonNull),
          "partialTimeline" to JsonPrimitive(projection.partialTimeline),
        )
      )
      .toString()

  private fun encodeVisible(projection: ThreadProjection): String {
    val threadId = projection.threadId
    val rows =
      projection.visible.map { row ->
        val fields = linkedMapOf<String, JsonElement>("v" to JsonPrimitive(row.visibility), "t" to JsonPrimitive(row.sourceThreadId), "i" to JsonPrimitive(row.sourceItemId))
        val sharesRecord = row.sourceThreadId == threadId && projection.turnItems[row.sourceItemId] === row.item
        if (!sharesRecord) fields["item"] = row.item
        JsonObject(fields)
      }
    return JsonArray(rows).toString()
  }

  fun deleteThread(scope: WriteScope, ref: ThreadRef) {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    scope.execute("DELETE FROM thread_records WHERE env = ? AND thread = ?", env, thread)
    scope.execute("DELETE FROM thread_state WHERE env = ? AND thread = ?", env, thread)
    scope.execute("DELETE FROM feed_rows WHERE env = ? AND thread = ?", env, thread)
  }
}

/**
 * Mirrors one thread's persisted feed rows so a save writes only rows whose revision or position
 * changed, without decoding or encoding unchanged rows. Sort keys are sparse so prepending history
 * or appending live rows rarely renumbers. In-memory state moves only through [commit], after the
 * transaction that wrote it has committed.
 */
class FeedRowLedger(private val ref: ThreadRef) {
  private class Entry(val sortKey: Long, val revision: Long)

  class Saved internal constructor(internal val entries: HashMap<String, Any>)

  private var entries = HashMap<String, Entry>()
  private val rowSerializer = FeedRow.serializer()

  fun load(scope: ReadScope) {
    val next = HashMap<String, Entry>()
    scope.query("SELECT key, sort_key, revision FROM feed_rows WHERE env = ? AND thread = ?", ref.environmentId.value, ref.threadId.value) {
      next[it.getText(0)] = Entry(it.getLong(1), it.getLong(2))
    }
    entries = next
  }

  /** Writes in the caller's transaction. Pass the result to [commit] once that transaction commits. */
  fun save(scope: WriteScope, rows: List<FeedRow>): Saved {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    val keys = assignSortKeys(rows)
    val next = HashMap<String, Any>(rows.size * 2)
    val seen = HashSet<String>(rows.size * 2)
    for (row in rows) seen.add(row.key)
    for ((key, entry) in entries) {
      if (key !in seen) scope.execute("DELETE FROM feed_rows WHERE env = ? AND thread = ? AND sort_key = ?", env, thread, entry.sortKey)
    }
    val writes = ArrayList<Int>()
    for ((index, row) in rows.withIndex()) {
      val entry = entries[row.key]
      if (entry != null && entry.sortKey == keys[index] && entry.revision == row.revision) {
        next[row.key] = entry
        continue
      }
      if (entry != null && entry.sortKey != keys[index]) scope.execute("DELETE FROM feed_rows WHERE env = ? AND thread = ? AND sort_key = ?", env, thread, entry.sortKey)
      writes.add(index)
    }
    for (index in writes) {
      val row = rows[index]
      scope.execute(
        "INSERT OR REPLACE INTO feed_rows(env, thread, sort_key, key, fold_key, revision, row) VALUES (?, ?, ?, ?, ?, ?, ?)",
        env, thread, keys[index], row.key, row.foldKey, row.revision, WireJson.encodeToString(rowSerializer, row),
      )
      next[row.key] = Entry(keys[index], row.revision)
    }
    return Saved(next)
  }

  @Suppress("UNCHECKED_CAST")
  fun commit(saved: Saved) {
    entries = saved.entries as HashMap<String, Entry>
  }

  private fun assignSortKeys(rows: List<FeedRow>): LongArray {
    val keys = LongArray(rows.size)
    val kept = BooleanArray(rows.size)
    var last = Long.MIN_VALUE
    for ((index, row) in rows.withIndex()) {
      val existing = entries[row.key]?.sortKey ?: continue
      if (existing > last) {
        keys[index] = existing
        kept[index] = true
        last = existing
      }
    }
    var index = 0
    while (index < rows.size) {
      if (kept[index]) {
        index++
        continue
      }
      val start = index
      while (index < rows.size && !kept[index]) index++
      val count = index - start
      val low = if (start > 0) keys[start - 1] else null
      val high = if (index < rows.size) keys[index] else null
      when {
        low == null && high == null -> for (i in 0 until count) keys[start + i] = i * GAP
        low == null -> for (i in 0 until count) keys[start + i] = high!! - (count - i) * GAP
        high == null -> for (i in 0 until count) keys[start + i] = low + (i + 1) * GAP
        else -> {
          val step = (high - low) / (count + 1)
          if (step == 0L) return renumbered(rows.size)
          for (i in 0 until count) keys[start + i] = low + (i + 1) * step
        }
      }
    }
    return keys
  }

  private fun renumbered(size: Int): LongArray = LongArray(size) { it * GAP }

  companion object {
    const val GAP = 1L shl 20
  }
}

internal val pendingListSerializer = ListSerializer(PendingCard.serializer())
