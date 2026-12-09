package t3.perf.compose

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import t3.perf.core.ItemRow
import t3.perf.core.RowStore
import t3.perf.core.StoreBatch
import t3.perf.core.ThreadRow

/**
 * The native per-row cache: one SQLite row per thread and per timeline item, so a cold start
 * reads only the rows it paints (no whole-thread JSON blob, no schema decode).
 */
class SqliteRowStore(context: Context) : RowStore {
  private val helper = object : SQLiteOpenHelper(context, "rows.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
      db.enableWriteAheadLogging()
      db.execSQL("PRAGMA synchronous=NORMAL")
    }

    override fun onCreate(db: SQLiteDatabase) {
      db.execSQL(
        """CREATE TABLE threads (id TEXT PRIMARY KEY, project_id TEXT, title TEXT, status TEXT,
          branch TEXT, updated_at TEXT, settled INTEGER, archived INTEGER)""",
      )
      db.execSQL("CREATE INDEX threads_updated ON threads(updated_at DESC)")
      db.execSQL(
        """CREATE TABLE items (thread_id TEXT, id TEXT, position INTEGER, ordinal INTEGER,
          type TEXT, status TEXT, title TEXT, text TEXT, streaming INTEGER, updated_at TEXT,
          PRIMARY KEY (thread_id, id))""",
      )
      db.execSQL("CREATE INDEX items_position ON items(thread_id, position)")
      db.execSQL("CREATE TABLE cursors (key TEXT PRIMARY KEY, sequence INTEGER)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
  }

  private val db: SQLiteDatabase get() = helper.writableDatabase

  override fun readThreads(): List<ThreadRow> {
    val out = ArrayList<ThreadRow>()
    db.rawQuery(
      "SELECT id, project_id, title, status, branch, updated_at, settled, archived FROM threads " +
        "WHERE archived = 0 ORDER BY updated_at DESC",
      null,
    ).use { c ->
      while (c.moveToNext()) {
        out += ThreadRow(
          id = c.getString(0), projectId = c.getString(1) ?: "", title = c.getString(2) ?: "",
          status = c.getString(3) ?: "", branch = c.getString(4), updatedAt = c.getString(5) ?: "",
          settled = c.getInt(6) != 0, archived = c.getInt(7) != 0,
        )
      }
    }
    return out
  }

  override fun readItems(threadId: String, lastN: Int): List<ItemRow> {
    val out = ArrayList<ItemRow>()
    // Newest first with a LIMIT, so painting the tail of a 3,000-row thread reads only the tail.
    db.rawQuery(
      "SELECT id, position, ordinal, type, status, title, text, streaming, updated_at FROM items " +
        "WHERE thread_id = ? ORDER BY position DESC LIMIT ?",
      arrayOf(threadId, lastN.toString()),
    ).use { c ->
      while (c.moveToNext()) {
        out += ItemRow(
          threadId = threadId, id = c.getString(0), position = c.getInt(1), ordinal = c.getInt(2),
          type = c.getString(3) ?: "", status = c.getString(4) ?: "", title = c.getString(5),
          text = c.getString(6) ?: "", streaming = c.getInt(7) != 0, updatedAt = c.getString(8) ?: "",
        )
      }
    }
    out.reverse()
    return out
  }

  override fun cursor(key: String): Long? =
    db.rawQuery("SELECT sequence FROM cursors WHERE key = ?", arrayOf(key)).use { c ->
      if (c.moveToFirst()) c.getLong(0) else null
    }

  override fun write(batch: StoreBatch) {
    val db = db
    db.beginTransactionNonExclusive()
    try {
      batch.replaceThreads?.let { rows ->
        db.delete("threads", null, null)
        rows.forEach { db.insertWithOnConflict("threads", null, it.values(), SQLiteDatabase.CONFLICT_REPLACE) }
      }
      batch.deleteThreads.forEach { db.delete("threads", "id = ?", arrayOf(it)) }
      batch.upsertThreads.values.forEach {
        db.insertWithOnConflict("threads", null, it.values(), SQLiteDatabase.CONFLICT_REPLACE)
      }
      if (batch.replaceItems.isNotEmpty()) {
        val insert = db.compileStatement(
          "INSERT OR REPLACE INTO items (thread_id, id, position, ordinal, type, status, title, text, " +
            "streaming, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        )
        batch.replaceItems.forEach { (threadId, rows) ->
          db.delete("items", "thread_id = ?", arrayOf(threadId))
          rows.forEach { row -> insert.bindItem(row); insert.executeInsert() }
        }
        insert.close()
      }
      batch.upsertItems.values.forEach {
        db.insertWithOnConflict("items", null, it.values(), SQLiteDatabase.CONFLICT_REPLACE)
      }
      batch.cursors.forEach { (key, sequence) ->
        db.insertWithOnConflict(
          "cursors", null,
          ContentValues().apply { put("key", key); put("sequence", sequence) },
          SQLiteDatabase.CONFLICT_REPLACE,
        )
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  private fun ThreadRow.values() = ContentValues().apply {
    put("id", id); put("project_id", projectId); put("title", title); put("status", status)
    put("branch", branch); put("updated_at", updatedAt); put("settled", if (settled) 1 else 0)
    put("archived", if (archived) 1 else 0)
  }

  private fun ItemRow.values() = ContentValues().apply {
    put("thread_id", threadId); put("id", id); put("position", position); put("ordinal", ordinal)
    put("type", type); put("status", status); put("title", title); put("text", text)
    put("streaming", if (streaming) 1 else 0); put("updated_at", updatedAt)
  }

  private fun android.database.sqlite.SQLiteStatement.bindItem(row: ItemRow) {
    clearBindings()
    bindString(1, row.threadId); bindString(2, row.id); bindLong(3, row.position.toLong())
    bindLong(4, row.ordinal.toLong()); bindString(5, row.type); bindString(6, row.status)
    if (row.title == null) bindNull(7) else bindString(7, row.title)
    bindString(8, row.text); bindLong(9, if (row.streaming) 1 else 0); bindString(10, row.updatedAt)
  }
}
