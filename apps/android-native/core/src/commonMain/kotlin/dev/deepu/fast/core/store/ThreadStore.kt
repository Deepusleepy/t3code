package dev.deepu.fast.core.store

import dev.deepu.fast.core.ThreadRef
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the thread screen shows before any sync work: written with the rows, read in one lookup. */
data class ScreenCache(val header: ThreadHeader, val pending: List<PendingCard>, val history: HistoryState, val modelLabel: String?)

data class CachedThread(val rows: List<FeedRow>, val screen: ScreenCache?, val oldestSortKey: Long?, val hasOlderRows: Boolean)

data class StoredProjection(val projection: ThreadProjection, val sequence: Long?)

/** A sequence of -1 on disk means the projection is a display cache that cannot serve as a resume base. */
private const val NO_RESUME_BASE = -1L

class ThreadStore(private val db: Database) {
  suspend fun readTail(ref: ThreadRef, limit: Int): CachedThread = db.read { readTailIn(this, ref, limit) }

  suspend fun readBefore(ref: ThreadRef, sortKey: Long, limit: Int): CachedThread =
    db.read {
      val env = ref.environmentId.value
      val thread = ref.threadId.value
      val sortKeys = LongArray(limit + 1)
      val blobs = ArrayList<ByteArray>(limit + 1)
      var count = 0
      prepare("SELECT sort_key, row FROM feed_rows WHERE env = ? AND thread = ? AND sort_key < ? ORDER BY sort_key DESC LIMIT ?") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        stmt.bindLong(3, sortKey)
        stmt.bindLong(4, (limit + 1).toLong())
        while (stmt.step()) {
          sortKeys[count++] = stmt.getLong(0)
          blobs.add(stmt.getBlob(1))
        }
      }
      toCached(sortKeys, blobs, count, limit, null)
    }

  fun readTailIn(scope: ReadScope, ref: ThreadRef, limit: Int): CachedThread {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    val sortKeys = LongArray(limit + 1)
    val blobs = ArrayList<ByteArray>(limit + 1)
    var count = 0
    scope.prepare("SELECT sort_key, row FROM feed_rows WHERE env = ? AND thread = ? ORDER BY sort_key DESC LIMIT ?") { stmt ->
      stmt.bindText(1, env)
      stmt.bindText(2, thread)
      stmt.bindLong(3, (limit + 1).toLong())
      while (stmt.step()) {
        sortKeys[count++] = stmt.getLong(0)
        blobs.add(stmt.getBlob(1))
      }
    }
    val screen =
      scope.prepare("SELECT screen FROM thread_state WHERE env = ? AND thread = ?") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        if (stmt.step()) FeedBinaryCodec.decodeScreen(stmt.getBlob(0)) else null
      }
    return toCached(sortKeys, blobs, count, limit, screen)
  }

  private fun toCached(sortKeys: LongArray, blobs: ArrayList<ByteArray>, count: Int, limit: Int, screen: ScreenCache?): CachedThread {
    val pageSize = if (count > limit) limit else count
    val rows = ArrayList<FeedRow>(pageSize)
    for (index in pageSize - 1 downTo 0) rows.add(FeedBinaryCodec.decodeRow(blobs[index]))
    return CachedThread(rows, screen, if (pageSize > 0) sortKeys[pageSize - 1] else null, count > limit)
  }

  fun loadProjection(scope: ReadScope, ref: ThreadRef): StoredProjection? {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    val state =
      scope.prepare("SELECT sequence, meta, visible FROM thread_state WHERE env = ? AND thread = ?") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        if (stmt.step()) Triple(stmt.getLong(0), stmt.getText(1), stmt.getText(2)) else null
      } ?: return null
    val meta = WireJson.parseToJsonElement(state.second) as JsonObject
    val projection = ThreadProjection(meta.obj("thread") ?: return null, meta.requireString("updatedAt"))
    projection.historyCursor = meta.string("historyCursor")
    projection.hasMoreHistory = meta.bool("hasMoreHistory") ?: false
    projection.latestLocalTurnOrdinal = meta.long("latestLocalTurnOrdinal")
    projection.partialTimeline = meta.bool("partialTimeline") ?: false
    scope.prepare("SELECT coll, id, ord, json FROM thread_records WHERE env = ? AND thread = ? ORDER BY coll, ord") { stmt ->
      stmt.bindText(1, env)
      stmt.bindText(2, thread)
      while (stmt.step()) {
        projection[Collection.of(stmt.getLong(0).toInt())].restore(
          stmt.getText(1),
          stmt.getLong(2),
          WireJson.parseToJsonElement(stmt.getText(3)) as JsonObject,
        )
      }
    }
    for (element in WireJson.parseToJsonElement(state.third) as JsonArray) {
      val row = element as JsonObject
      val sourceItemId = row.requireString("i")
      val item = row.obj("item") ?: projection.turnItems[sourceItemId] ?: return null
      projection.visible.add(VisibleRow(row.requireString("v"), row.requireString("t"), sourceItemId, item))
    }
    projection.clearChanges()
    return StoredProjection(projection, state.first.takeIf { it != NO_RESUME_BASE })
  }

  /** Writes what changed since the last save, plus the cursor, in the caller's transaction. */
  fun saveProjection(scope: WriteScope, ref: ThreadRef, projection: ThreadProjection, sequence: Long?, replace: Boolean, screen: ScreenCache) {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    if (replace) {
      scope.prepare("DELETE FROM thread_records WHERE env = ? AND thread = ?") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        stmt.step()
      }
    } else {
      var hasRemovals = false
      for (list in projection.records.values) {
        if (list.removed.isNotEmpty()) {
          hasRemovals = true
          break
        }
      }
      if (hasRemovals) {
        scope.prepare("DELETE FROM thread_records WHERE env = ? AND thread = ? AND coll = ? AND id = ?") { stmt ->
          stmt.bindText(1, env)
          stmt.bindText(2, thread)
          for ((collection, list) in projection.records) {
            if (list.removed.isEmpty()) continue
            stmt.bindLong(3, collection.code.toLong())
            for (id in list.removed) {
              stmt.bindText(4, id)
              stmt.step()
              stmt.reset()
            }
          }
        }
      }
    }
    var hasWrites = false
    for (list in projection.records.values) {
      if ((replace && list.size > 0) || (!replace && list.dirty.isNotEmpty())) {
        hasWrites = true
        break
      }
    }
    if (hasWrites) {
      scope.prepare("INSERT OR REPLACE INTO thread_records(env, thread, coll, id, ord, json) VALUES (?, ?, ?, ?, ?, ?)") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        for ((collection, list) in projection.records) {
          if (replace) {
            if (list.size == 0) continue
            stmt.bindLong(3, collection.code.toLong())
            for (record in list.values) {
              val id = record.requireString("id")
              stmt.bindText(4, id)
              stmt.bindLong(5, list.ordinalOf(id))
              stmt.bindText(6, record.toString())
              stmt.step()
              stmt.reset()
            }
          } else {
            if (list.dirty.isEmpty()) continue
            stmt.bindLong(3, collection.code.toLong())
            for (id in list.dirty) {
              val record = list[id] ?: continue
              stmt.bindText(4, id)
              stmt.bindLong(5, list.ordinalOf(id))
              stmt.bindText(6, record.toString())
              stmt.step()
              stmt.reset()
            }
          }
        }
      }
    }
    val updateMeta = replace || projection.metaDirty
    val updateVisible = replace || projection.visibleDirty
    scope.prepare(
      "INSERT INTO thread_state(env, thread, sequence, meta, visible, screen) VALUES (?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(env, thread) DO UPDATE SET sequence = excluded.sequence, screen = excluded.screen, " +
        "meta = CASE WHEN ? THEN excluded.meta ELSE meta END, visible = CASE WHEN ? THEN excluded.visible ELSE visible END",
    ) { stmt ->
      stmt.bindText(1, env)
      stmt.bindText(2, thread)
      stmt.bindLong(3, sequence ?: NO_RESUME_BASE)
      stmt.bindText(4, if (updateMeta) encodeMeta(projection) else "{}")
      stmt.bindText(5, if (updateVisible) encodeVisible(projection) else "[]")
      stmt.bindBlob(6, FeedBinaryCodec.encodeScreen(screen))
      stmt.bindLong(7, if (updateMeta) 1L else 0L)
      stmt.bindLong(8, if (updateVisible) 1L else 0L)
      stmt.step()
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
        ),
      )
      .toString()

  private fun encodeVisible(projection: ThreadProjection): String {
    val visible = projection.visible
    if (visible.isEmpty()) return "[]"
    val threadId = projection.threadId
    val turnItems = projection.turnItems
    val out = StringBuilder(visible.size * 48)
    out.append('[')
    for (index in visible.indices) {
      if (index > 0) out.append(',')
      val row = visible[index]
      out.append("{\"v\":")
      appendJsonString(out, row.visibility)
      out.append(",\"t\":")
      appendJsonString(out, row.sourceThreadId)
      out.append(",\"i\":")
      appendJsonString(out, row.sourceItemId)
      val sharesRecord = row.sourceThreadId == threadId && turnItems[row.sourceItemId] === row.item
      if (!sharesRecord) {
        out.append(",\"item\":")
        out.append(row.item.toString())
      }
      out.append('}')
    }
    out.append(']')
    return out.toString()
  }

  private fun appendJsonString(out: StringBuilder, value: String) {
    out.append('"')
    for (i in 0 until value.length) {
      when (val c = value[i]) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else -> {
          if (c.code < 0x20) {
            out.append("\\u00")
            val hex = c.code
            out.append(HEX[hex ushr 4]).append(HEX[hex and 0xF])
          } else {
            out.append(c)
          }
        }
      }
    }
    out.append('"')
  }

  fun deleteThread(scope: WriteScope, ref: ThreadRef) {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    scope.execute("DELETE FROM thread_records WHERE env = ? AND thread = ?", env, thread)
    scope.execute("DELETE FROM thread_state WHERE env = ? AND thread = ?", env, thread)
    scope.execute("DELETE FROM feed_rows WHERE env = ? AND thread = ?", env, thread)
  }

  private companion object {
    const val HEX = "0123456789abcdef"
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

  fun load(scope: ReadScope) {
    val next = HashMap<String, Entry>()
    scope.prepare("SELECT key, sort_key, revision FROM feed_rows WHERE env = ? AND thread = ?") { stmt ->
      stmt.bindText(1, ref.environmentId.value)
      stmt.bindText(2, ref.threadId.value)
      while (stmt.step()) {
        next[stmt.getText(0)] = Entry(stmt.getLong(1), stmt.getLong(2))
      }
    }
    entries = next
  }

  /** Writes in the caller's transaction. Pass the result to [commit] once that transaction commits. */
  fun save(scope: WriteScope, rows: List<FeedRow>): Saved {
    val env = ref.environmentId.value
    val thread = ref.threadId.value
    val next = HashMap<String, Any>(rows.size * 2)
    val writer = BinaryWriter(1024)
    if (entries.isEmpty()) {
      if (rows.isEmpty()) return Saved(next)
      scope.prepare("INSERT OR REPLACE INTO feed_rows(env, thread, sort_key, key, fold_key, revision, row) VALUES (?, ?, ?, ?, ?, ?, ?)") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        for (index in rows.indices) {
          val row = rows[index]
          val sortKey = index.toLong() * GAP
          stmt.bindLong(3, sortKey)
          stmt.bindText(4, row.key)
          val foldKey = row.foldKey
          if (foldKey == null) stmt.bindNull(5) else stmt.bindText(5, foldKey)
          stmt.bindLong(6, row.revision)
          stmt.bindBlob(7, FeedBinaryCodec.encodeRow(row, writer))
          stmt.step()
          stmt.reset()
          next[row.key] = Entry(sortKey, row.revision)
        }
      }
      return Saved(next)
    }

    val keys = assignSortKeys(rows)
    val seen = HashSet<String>(rows.size * 2)
    for (index in rows.indices) seen.add(rows[index].key)
    var deleteSortKeys: ArrayList<Long>? = null
    for ((key, entry) in entries) {
      if (key !in seen) (deleteSortKeys ?: ArrayList<Long>().also { deleteSortKeys = it }).add(entry.sortKey)
    }
    val writes = ArrayList<Int>()
    for (index in rows.indices) {
      val row = rows[index]
      val entry = entries[row.key]
      if (entry != null && entry.sortKey == keys[index] && entry.revision == row.revision) {
        next[row.key] = entry
        continue
      }
      if (entry != null && entry.sortKey != keys[index]) {
        (deleteSortKeys ?: ArrayList<Long>().also { deleteSortKeys = it }).add(entry.sortKey)
      }
      writes.add(index)
    }
    val toDelete = deleteSortKeys
    if (toDelete != null && toDelete.isNotEmpty()) {
      scope.prepare("DELETE FROM feed_rows WHERE env = ? AND thread = ? AND sort_key = ?") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        for (index in toDelete.indices) {
          stmt.bindLong(3, toDelete[index])
          stmt.step()
          stmt.reset()
        }
      }
    }
    if (writes.isNotEmpty()) {
      scope.prepare("INSERT OR REPLACE INTO feed_rows(env, thread, sort_key, key, fold_key, revision, row) VALUES (?, ?, ?, ?, ?, ?, ?)") { stmt ->
        stmt.bindText(1, env)
        stmt.bindText(2, thread)
        for (wIndex in writes.indices) {
          val index = writes[wIndex]
          val row = rows[index]
          val sortKey = keys[index]
          stmt.bindLong(3, sortKey)
          stmt.bindText(4, row.key)
          val foldKey = row.foldKey
          if (foldKey == null) stmt.bindNull(5) else stmt.bindText(5, foldKey)
          stmt.bindLong(6, row.revision)
          stmt.bindBlob(7, FeedBinaryCodec.encodeRow(row, writer))
          stmt.step()
          stmt.reset()
          next[row.key] = Entry(sortKey, row.revision)
        }
      }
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
    for (index in rows.indices) {
      val existing = entries[rows[index].key]?.sortKey ?: continue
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
