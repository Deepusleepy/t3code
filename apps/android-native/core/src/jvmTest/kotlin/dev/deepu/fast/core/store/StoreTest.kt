package dev.deepu.fast.core.store

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.sync.ThreadReducer
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.TestFeedDeriver
import dev.deepu.fast.core.testing.tempDatabase
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.feed.FeedOutput
import dev.deepu.fast.core.feed.SyntheticThread
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.net.WireJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class StoreTest {
  private val ref = ThreadRef(EnvironmentId("env1"), ThreadId("t1"))
  private val screen = ScreenCache(ThreadHeader("Fix scroll", null, RowStatus.Idle), emptyList(), HistoryState.Complete, "gpt-5.4")

  @Test
  fun projectionRoundTripsWithCursorAndSharedItems() = runBlocking {
    val db = tempDatabase()
    val store = ThreadStore(db)
    val projection = ThreadReducer.snapshot(Golden.values("detail/snapshot-bounded").single())
    db.write { store.saveProjection(this, ref, projection, 40, replace = true, screen = screen) }
    val loaded = db.write { store.loadProjection(this, ref) }!!
    assertEquals(40L, loaded.sequence)
    assertEquals(projection.thread, loaded.projection.thread)
    assertEquals(projection.historyCursor, loaded.projection.historyCursor)
    assertEquals(listOf("i2"), loaded.projection.visible.map { it.sourceItemId })
    assertTrue(loaded.projection.visible.single().item === loaded.projection.turnItems["i2"])
    assertEquals(projection.messages["m2"], loaded.projection.messages["m2"])
    db.write { store.invalidateResumeBase(this, ref) }
    assertEquals(null, db.write { store.loadProjection(this, ref) }!!.sequence)
    db.close()
  }

  @Test
  fun incrementalSaveWritesOnlyTouchedRecords() = runBlocking {
    val db = tempDatabase()
    val store = ThreadStore(db)
    val projection = ThreadReducer.snapshot(Golden.values("detail/snapshot-bounded").single())
    db.write { store.saveProjection(this, ref, projection, 40, replace = true, screen = screen) }
    projection.clearChanges()
    val trace = (Golden.json("detail/trace-stream")["chunks"] as kotlinx.serialization.json.JsonArray)
    val run = ((trace[3] as kotlinx.serialization.json.JsonObject)["values"] as kotlinx.serialization.json.JsonArray)[0] as kotlinx.serialization.json.JsonObject
    ThreadReducer.apply(projection, run.obj("event")!!)
    assertEquals(setOf("r1"), projection.runs.dirty)
    db.write { store.saveProjection(this, ref, projection, 48, replace = false, screen = screen) }
    val loaded = db.write { store.loadProjection(this, ref) }!!
    assertEquals("completed", loaded.projection.runs["r1"]!!["status"].toString().trim('"'))
    assertEquals(48L, loaded.sequence)
    db.close()
  }

  @Test
  fun newestRowsComeFromOneIndexedRangeScan() = runBlocking {
    val db = tempDatabase()
    val ledger = FeedRowLedger(ref)
    val rows = syntheticRows(500)
    ledger.commit(db.write { ledger.save(this, rows) })
    val tail = ThreadStore(db).readTail(ref, 60)
    assertEquals(rows.takeLast(60).map { it.key }, tail.rows.map { it.key })
    assertTrue(tail.hasOlderRows)
    val plan = db.read {
      query("EXPLAIN QUERY PLAN SELECT sort_key, row FROM feed_rows WHERE env = ? AND thread = ? ORDER BY sort_key DESC LIMIT ?", "env1", "t1", 61) { it.getText(3) }
    }
    assertTrue(plan.single().contains("SEARCH feed_rows USING PRIMARY KEY"), plan.toString())
    val older = ThreadStore(db).readBefore(ref, tail.oldestSortKey!!, 60)
    assertEquals(rows.dropLast(60).takeLast(60).map { it.key }, older.rows.map { it.key })
    db.close()
  }

  @Test
  fun prependAndAppendKeepExistingSortKeys() = runBlocking {
    val db = tempDatabase()
    val ledger = FeedRowLedger(ref)
    val rows = syntheticRows(300)
    ledger.commit(db.write { ledger.save(this, rows.subList(100, 200)) })
    val before = db.read { query("SELECT key, sort_key FROM feed_rows") { it.getText(0) to it.getLong(1) }.toMap() }
    ledger.commit(db.write { ledger.save(this, rows) })
    val after = db.read { query("SELECT key, sort_key FROM feed_rows ORDER BY sort_key") { it.getText(0) to it.getLong(1) } }
    assertEquals(rows.map { it.key }, after.map { it.first })
    for ((key, sortKey) in before) assertEquals(sortKey, after.toMap()[key], key)
    db.close()
  }

  private fun syntheticRows(count: Int) =
    (0 until count).map { index ->
      dev.deepu.fast.core.model.UnsupportedRow("row-$index", null, 1, dev.deepu.fast.core.ItemId("i$index"), "notification", "Row $index")
    }

  @Test
  fun derivedRowsSurviveTheLedgerWithoutRewrites() = runBlocking {
    val db = tempDatabase()
    val ledger = FeedRowLedger(ref)
    val projection = ThreadReducer.snapshot(Golden.values("detail/snapshot-bounded").single())
    val output = TestFeedDeriver().derive(FeedInputBuilder().build(projection), null)
    ledger.commit(db.write { ledger.save(this, output.rows) })
    val changes = db.write {
      val before = queryOne("SELECT total_changes()") { it.getLong(0) }!!
      ledger.save(this, output.rows)
      queryOne("SELECT total_changes()") { it.getLong(0) }!! - before
    }
    assertEquals(0L, changes)
    db.close()
  }

  private suspend fun Database.changes(block: WriteScope.() -> Unit): Long =
    write {
      val before = queryOne("SELECT total_changes()") { it.getLong(0) }!!
      block()
      queryOne("SELECT total_changes()") { it.getLong(0) }!! - before
    }

  @Test
  fun coldReopenAfterStreamingRewritesNothing() = runBlocking {
    val db = tempDatabase()
    val thread = SyntheticThread(turns = 20, liveTail = true)
    val live = DefaultFeedDeriver()
    val ledger = FeedRowLedger(ref)
    var output = live.derive(thread.input(), null)
    ledger.commit(db.write { ledger.save(this, output.rows) })
    repeat(40) { step ->
      output = live.derive(thread.appendToTail(if (step % 10 == 0) "\n\nNext" else " word"), output)
      ledger.commit(db.write { ledger.save(this, output.rows) })
    }

    for (seed in listOf(null, FeedOutput(ThreadStore(db).readTail(ref, 60).rows, emptyList()))) {
      val reopened = FeedRowLedger(ref)
      db.read { reopened.load(this) }
      val rows = DefaultFeedDeriver().derive(thread.input(), seed).rows
      assertEquals(0L, db.changes { reopened.save(this, rows) }, "seeded with ${seed?.rows?.size ?: 0} cached rows")
    }
    db.close()
  }

  @Test
  fun aChangedRowIsWrittenAfterAColdReopen() = runBlocking {
    val db = tempDatabase()
    val thread = SyntheticThread(turns = 5, liveTail = false)
    val first = FeedRowLedger(ref)
    first.commit(db.write { first.save(this, DefaultFeedDeriver().derive(thread.input(), null).rows) })

    val changed = DefaultFeedDeriver().derive(thread.appendToTail(" Also fixed the flaky test."), null).rows
    val reopened = FeedRowLedger(ref)
    db.read { reopened.load(this) }
    assertTrue(db.changes { reopened.commit(reopened.save(this, changed)) } > 0)
    val stored =
      db.read { query("SELECT key, row FROM feed_rows") { it.getText(0) to it.getText(1) } }.toMap()
    val reply = changed.last { it is AssistantMessageRow }
    assertEquals(reply, WireJson.decodeFromString(FeedRow.serializer(), stored.getValue(reply.key)))
    db.close()
  }
}
