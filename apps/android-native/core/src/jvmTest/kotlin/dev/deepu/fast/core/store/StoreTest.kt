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
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.CodeToken
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.InlineSpan
import dev.deepu.fast.core.model.InlineStyle
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdListItem
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind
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
      db.read { query("SELECT key, row FROM feed_rows") { it.getText(0) to it.getBlob(1) } }.toMap()
    val reply = changed.last { it is AssistantMessageRow }
    assertEquals(reply, FeedBinaryCodec.decodeRow(stored.getValue(reply.key)))
    db.close()
  }

  @Test
  fun binaryCodecRoundTripsEveryRowBlockAndScreenVariant() {
    val inline = MdInline("hello world link", listOf(InlineSpan(0, 5, InlineStyle.Bold), InlineSpan(12, 16, InlineStyle.Link, "https://t3.codes")))
    val blocks = listOf(
      MdParagraph(inline),
      MdHeading(2, inline),
      MdCode("kotlin", "fun f() = 42", listOf(CodeSpan(0, 3, CodeToken.Keyword), CodeSpan(4, 5, CodeToken.Function), CodeSpan(10, 12, CodeToken.Number))),
      MdList(true, 3, listOf(MdListItem(true, listOf(MdParagraph(inline))), MdListItem(false, listOf(MdParagraph(MdInline("b", emptyList())))), MdListItem(null, emptyList()))),
      MdQuote(listOf(MdParagraph(inline))),
      MdTable(listOf(inline), listOf(listOf(inline))),
      MdRule,
      MdImage("https://example.com/a.png", "alt"),
    )
    val rows: List<FeedRow> = listOf(
      UserMessageRow("u1", null, 11L, MessageId("m1"), "hi 日本語", listOf(AttachmentChip("a1", "img.png", "image/png", true)), 1234L, Delivery.Queued),
      AssistantMessageRow("a1", "f1", -99L, MessageId("m2"), blocks, true),
      ReasoningRow("r1", "f1", 3L, ItemId("i1"), "thinking...", true, "Checking"),
      RunFoldRow("f1", null, 4L, RunId("run1"), FoldKind.Worked, 100L, 500L, 5, 2),
      WorkGroupRow("w1", "f1", 5L, "Ran 1 command", false, true, listOf(WorkEntry(ItemId("i2"), WorkKind.Command, "rg foo", "out", false, true, -1))),
      SubagentRow("s1", "f1", 6L, ItemId("i3"), "Research", "codex", SubagentStatus.Done, 10L, null),
      PlanRow("p1", null, 7L, ItemId("i4"), blocks, false),
      ErrorRow("e1", null, 8L, ItemId("i5"), "rate_limit", "slow down", 999L),
      NoticeRow("n1", null, 9L, ItemId("i6"), NoticeLevel.Warning, "heads up"),
      DividerRow("d1", null, 10L, DividerKind.Compaction, "Compacted", true, false),
      UnsupportedRow("x1", null, 11L, ItemId("i7"), "custom", "Custom item"),
    )
    val writer = BinaryWriter()
    for (row in rows) {
      assertEquals(row, FeedBinaryCodec.decodeRow(FeedBinaryCodec.encodeRow(row, writer)))
    }
    val richScreen = ScreenCache(
      ThreadHeader("Fix Perf", "Working", RowStatus.Working),
      listOf(
        ApprovalCard(RuntimeRequestId("req1"), "command", "Shell", "rm -rf /tmp/x", "cleanup", listOf(ApprovalOption(ApprovalDecision.Accept, "Allow", "careful")), true, false, true),
        QuestionCard(RuntimeRequestId("req2"), listOf(Question("q1", "Scope", "Pick one", listOf(QuestionOption("A", "desc", "a")), true, 1, true, true, "init", false)), true, false, true),
      ),
      HistoryState.HasOlder,
      "gpt-5.4",
    )
    assertEquals(richScreen, FeedBinaryCodec.decodeScreen(FeedBinaryCodec.encodeScreen(richScreen, writer)))
  }
}
