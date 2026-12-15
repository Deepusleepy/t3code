package dev.deepu.fast.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.feed.IsoInstant
import dev.deepu.fast.core.feed.SyntheticThread
import dev.deepu.fast.core.feed.TurnItemDecoder
import dev.deepu.fast.core.markdown.CodeHighlighter
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.FeedBinaryCodec
import dev.deepu.fast.core.store.FeedRowLedger
import dev.deepu.fast.core.store.ScreenCache
import dev.deepu.fast.core.store.ThreadStore
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.sync.ThreadReducer
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.CredentialStore
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class CoreBenchmarkTest {
  private val threadMx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun allocBytes(): Long = threadMx.getThreadAllocatedBytes(Thread.currentThread().id)

  private data class Sample(val micros: Double, val bytes: Long)

  private inline fun measure(block: () -> Unit): Sample {
    val b0 = allocBytes()
    val t0 = System.nanoTime()
    block()
    val dt = (System.nanoTime() - t0) / 1_000.0
    val db = (allocBytes() - b0).coerceAtLeast(0L)
    return Sample(dt, db)
  }

  private fun report(label: String, samples: List<Sample>) {
    val times = samples.map { it.micros }.sorted()
    val allocs = samples.map { it.bytes }.sorted()
    val medT = times[times.size / 2]
    val p90T = times[(times.size * 9) / 10]
    val medB = allocs[allocs.size / 2]
    println(
      "core-bench %-34s median %9.1f µs  p90 %9.1f µs  alloc %10.1f KB  (n=%d)"
        .format(label, medT, p90T, medB / 1024.0, samples.size),
    )
  }

  private fun richMarkdown(targetBytes: Int): String = buildString {
    var section = 0
    while (length < targetBytes) {
      append("## Section $section\n\nThis paragraph has **bold**, *italic*, `code`, and a [link](https://example.com/$section).\n\n")
      append("Plain paragraph without any inline formatting at all, just ordinary prose describing what changed in module $section.\n\n")
      append("- item one with `inline`\n- item two\n  - nested item\n- [x] done task\n\n")
      append("```kotlin\nfun section$section(value: Int): String {\n  val doubled = value * 2 // comment\n  return \"v=\$doubled\"\n}\n```\n\n")
      append("| Name | Value |\n| --- | ---: |\n| alpha | $section |\n| beta | ${section * 2} |\n\n")
      section++
    }
  }

  private fun kotlinCode(targetBytes: Int): String = buildString {
    var i = 0
    while (length < targetBytes) {
      append("class Worker$i(private val count: Int) {\n")
      append("  // compute result for batch $i\n")
      append("  fun process(items: List<String>): Int {\n")
      append("    var total = 0\n")
      append("    for (item in items) {\n")
      append("      if (item.isNotEmpty() && count > 0) total += item.length * 2\n")
      append("    }\n")
      append("    return total\n")
      append("  }\n}\n\n")
      i++
    }
  }

  @Test
  fun runAllCoreBenchmarks(): Unit = runBlocking {
    val thread = SyntheticThread(turns = 300, liveTail = true)
    val input = thread.input()

    val rawItems = input.visible.map { it.item }
    repeat(5) { for (it in rawItems) TurnItemDecoder.decode(it) }
    report("turn-item decode 3000", List(10) { measure { for (it in rawItems) TurnItemDecoder.decode(it) } })

    val stamps = List(1000) { "2026-12-15T08:${"%02d".format(it % 60)}:${"%02d".format((it * 7) % 60)}.123Z" }
    repeat(10) { for (s in stamps) IsoInstant.parseEpochMs(s) }
    report("iso-instant parse 1000", List(20) { measure { for (s in stamps) IsoInstant.parseEpochMs(s) } })

    val fullDerive = List(15) { measure { DefaultFeedDeriver().derive(input, null) } }.drop(5)
    report("feed full derive 3000", fullDerive)

    val deriver = DefaultFeedDeriver()
    var output = deriver.derive(input, null)
    repeat(100) { output = deriver.derive(thread.appendToTail(" tok"), output) }
    val tailDeltas = List(200) { i ->
      val next = thread.appendToTail(if (i % 25 == 0) "\n\nNew paragraph" else " word")
      measure { output = deriver.derive(next, output) }
    }
    report("feed tail delta (300 turns)", tailDeltas)

    val longRun = SyntheticThread(turns = 200, liveTail = true, liveRunExtraCommands = 1_000)
    val longDeriver = DefaultFeedDeriver()
    var longOut = longDeriver.derive(longRun.input(), null)
    repeat(100) { longOut = longDeriver.derive(longRun.appendToTail(" tok"), longOut) }
    val longDeltas = List(200) { i ->
      val next = longRun.appendToTail(if (i % 25 == 0) "\n\nNew paragraph" else " word")
      measure { longOut = longDeriver.derive(next, longOut) }
    }
    report("feed tail delta (1k live run)", longDeltas)

    val md = richMarkdown(20_000)
    repeat(20) { MarkdownParser.parse(md) }
    report("markdown parse 20 KB rich", List(30) { measure { MarkdownParser.parse(md) } })

    val plainMd = "Ordinary prose line in a response without markdown tokens or urls.\n\n".repeat(300)
    repeat(20) { MarkdownParser.parse(plainMd) }
    report("markdown parse 20 KB plain", List(30) { measure { MarkdownParser.parse(plainMd) } })

    var doc = MarkdownParser.parse(md.substring(0, 100), null)
    val mdStream = List(200) { step ->
      val end = minOf(md.length, 100 + (step + 1) * 99)
      val text = md.substring(0, end)
      measure { doc = MarkdownParser.parse(text, doc) }
    }
    report("markdown streaming append", mdStream)

    val code = kotlinCode(20_000)
    repeat(20) { CodeHighlighter.highlight("kotlin", code) }
    report("code highlight 20 KB kotlin", List(30) { measure { CodeHighlighter.highlight("kotlin", code) } })

    val dir = Files.createTempDirectory("fast-core-bench").toFile()
    val dbPath = File(dir, "cache.db").absolutePath
    val ref = ThreadRef(EnvironmentId("env1"), ThreadId("t1"))
    val screen = ScreenCache(ThreadHeader("Bench", null, RowStatus.Idle), emptyList(), HistoryState.HasOlder, "gpt-5.4")
    val derivedRows = DefaultFeedDeriver().derive(input, null).rows

    val ledgerSaveSamples = ArrayList<Sample>()
    var dbSizeBytes = 0L
    repeat(7) { run ->
      File(dbPath).delete()
      File("$dbPath-wal").delete()
      File("$dbPath-shm").delete()
      val db = Database.open(BundledSQLiteDriver(), dbPath)
      val ledger = FeedRowLedger(ref)
      val s = measure {
        runBlocking {
          db.write {
            ledger.save(this, derivedRows)
            execute("INSERT OR REPLACE INTO thread_state(env, thread, sequence, meta, visible, screen) VALUES (?, ?, ?, ?, ?, ?)", "env1", "t1", 40L, "{}", "[]", FeedBinaryCodec.encodeScreen(screen))
          }
        }
      }
      if (run >= 2) ledgerSaveSamples += s
      db.close()
      if (run == 6) dbSizeBytes = File(dbPath).length()
    }
    report("sqlite save ${derivedRows.size} feed rows", ledgerSaveSamples)
    println("core-bench sqlite feed_rows db size: ${dbSizeBytes / 1024} KB")

    val coldReadSamples = ArrayList<Sample>()
    repeat(10) { run ->
      val db = Database.open(BundledSQLiteDriver(), dbPath)
      val store = ThreadStore(db)
      val s = measure {
        val tail = runBlocking { store.readTail(ref, 60) }
        assertEquals(60, tail.rows.size)
      }
      if (run >= 3) coldReadSamples += s
      db.close()
    }
    report("sqlite cold readTail(60)", coldReadSamples)

    val startupPath = File(dir, "startup.db").absolutePath
    val seedDb = Database.open(BundledSQLiteDriver(), startupPath)
    seedDb.write {
      execute("INSERT INTO environments(id, label, origin, descriptor, added_at) VALUES (?, ?, ?, ?, ?)", "env1", "Studio", "http://127.0.0.1:1", "{}", 1L)
      val rowSer = ThreadListRow.serializer()
      repeat(60) { i ->
        val row = ThreadListRow(
          ref = ThreadRef(EnvironmentId("env1"), ThreadId("t$i")),
          section = if (i < 15) ThreadListSection.Active else ThreadListSection.Settled,
          sortKey = "%04d".format(i),
          title = "Thread number $i doing work",
          projectId = ProjectId("p1"),
          projectTitle = "t3code",
          environmentLabel = "Studio",
          providerInstanceId = "codex",
          providerLabel = "codex",
          status = RowStatus.Idle,
          statusSinceEpochMs = null,
          updatedAtEpochMs = 1_765_800_000_000L - i * 60_000L,
          settledAtEpochMs = 1_765_800_000_000L - i * 60_000L,
          snoozedUntilEpochMs = null,
          pinned = i == 0,
          unread = i < 3,
          errorText = null,
          groupName = null,
          previewText = null,
        )
        execute("INSERT INTO list_rows(env, thread, row) VALUES (?, ?, ?)", "env1", "t$i", WireJson.encodeToString(rowSer, row))
      }
    }
    seedDb.close()

    val startupSamples = ArrayList<Sample>()
    val noopHttp = HttpTransport { _: HttpRequest -> HttpResponse(503, "") }
    val noopSockets = WireSocketFactory { _, _, _ ->
      object : WireSocket {
        override fun send(text: String) = false
        override fun close() {}
        override fun cancel() {}
      }
    }
    val noopCreds =
      object : CredentialStore {
        override suspend fun load(environmentId: EnvironmentId): Credential? = null
        override suspend fun save(credential: Credential) {}
        override suspend fun remove(environmentId: EnvironmentId) {}
      }
    repeat(10) { run ->
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val t0 = System.nanoTime()
      val client = DefaultFastClient(
        openDatabase = { Database.open(BundledSQLiteDriver(), startupPath) },
        credentials = noopCreds,
        http = noopHttp,
        sockets = noopSockets,
        deriver = DefaultFeedDeriver(),
        scope = scope,
        monotonicMs = { System.nanoTime() / 1_000_000L },
        wallClockMs = System::currentTimeMillis,
      )
      client.start()
      client.startup.first { it == Startup.Ready }
      val dt = (System.nanoTime() - t0) / 1_000.0
      assertEquals(60, client.threadList.value.rows.size)
      if (run >= 3) startupSamples += Sample(dt, 0L)
      scope.cancel()
    }
    report("startup to Ready (60 list_rows)", startupSamples)

    dir.deleteRecursively()
  }
}
