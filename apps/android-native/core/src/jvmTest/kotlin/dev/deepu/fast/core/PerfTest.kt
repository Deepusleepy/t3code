package dev.deepu.fast.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.FeedRowLedger
import dev.deepu.fast.core.store.ScreenCache
import dev.deepu.fast.core.store.ThreadStore
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.sync.ThreadReducer
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

class PerfTest {
  private val items = 3_000
  private val deltas = 2_000
  private val ref = ThreadRef(EnvironmentId("env1"), ThreadId("t1"))
  private val screen = ScreenCache(ThreadHeader("Perf", null, RowStatus.Idle), emptyList(), HistoryState.HasOlder, "gpt-5.4")

  private fun item(index: Int, text: String, streaming: Boolean): String {
    val type = if (index % 2 == 0) "user_message" else "assistant_message"
    return """{"id":"i$index","threadId":"t1","runId":"r${index / 2}","nodeId":null,"providerThreadId":null,"providerTurnId":null,"nativeItemRef":null,"parentItemId":null,"ordinal":$index,"status":"${if (streaming) "running" else "completed"}","title":null,"startedAt":"2026-12-15T08:00:00.000Z","completedAt":null,"updatedAt":"2026-12-15T08:00:00.000Z","type":"$type","messageId":"m$index","text":${kotlinx.serialization.json.JsonPrimitive(text)},"streaming":$streaming}"""
  }

  private fun message(index: Int, text: String, streaming: Boolean): String {
    val role = if (index % 2 == 0) "user" else "assistant"
    return """{"createdBy":"agent","creationSource":"provider","id":"m$index","threadId":"t1","runId":"r${index / 2}","nodeId":null,"role":"$role","text":${kotlinx.serialization.json.JsonPrimitive(text)},"attachments":[],"streaming":$streaming,"createdAt":"2026-12-15T08:00:00.000Z","updatedAt":"2026-12-15T08:00:00.000Z"}"""
  }

  private fun snapshotFrame(): String {
    val body = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore. ".repeat(4)
    val last = items - 1
    val turnItems = (0 until items).joinToString(",") { item(it, if (it == last) "" else body, it == last) }
    val messages = (0 until items).joinToString(",") { message(it, if (it == last) "" else body, it == last) }
    val visible = (0 until items).joinToString(",") { """{"position":$it,"visibility":"local","sourceThreadId":"t1","sourceItemId":"i$it","item":${item(it, if (it == last) "" else body, it == last)}}""" }
    val thread = """{"id":"t1","projectId":"p1","title":"Perf","modelSelection":{"instanceId":"codex","model":"gpt-5.4"},"createdAt":"2026-12-15T08:00:00.000Z","updatedAt":"2026-12-15T08:00:00.000Z","archivedAt":null,"deletedAt":null}"""
    return """{"_tag":"Chunk","requestId":"20","values":[{"kind":"snapshot","snapshotSequence":40,"historyCursor":"c","hasMoreHistory":true,"latestLocalTurnOrdinal":$last,"projection":{"thread":$thread,"runs":[],"messages":[$messages],"turnItems":[$turnItems],"visibleTurnItems":[$visible],"updatedAt":"2026-12-15T08:00:00.000Z"}}]}"""
  }

  private fun deltaFrame(sequence: Long, offset: Int, chunk: String) =
    """{"_tag":"Chunk","requestId":"20","values":[{"kind":"text-delta","sequence":$sequence,"target":"message","id":"m${items - 1}","mirrorItemId":"i${items - 1}","offset":$offset,"chunk":"$chunk","occurredAt":"2026-12-15T08:00:01.000Z"}]}"""

  private fun values(text: String): List<JsonObject> = (RpcFrames.parse(text).single() as ServerFrame.Chunk).values.map { it as JsonObject }

  private inline fun timeMs(block: () -> Unit): Double {
    val start = System.nanoTime()
    block()
    return (System.nanoTime() - start) / 1e6
  }

  private fun median(values: List<Double>) = values.sorted()[values.size / 2]

  @Test
  fun measureSnapshotDeltaAndColdRead() = runBlocking {
    val frame = snapshotFrame()
    val report = StringBuilder()
    val dir = Files.createTempDirectory("fast-perf").toFile()
    val path = File(dir, "cache.db").absolutePath

    val reduceRuns = ArrayList<Double>()
    val persistRuns = ArrayList<Double>()
    var lastRowCount = 0
    repeat(7) { run ->
      File(path).delete()
      File("$path-wal").delete()
      File("$path-shm").delete()
      val db = Database.open(BundledSQLiteDriver(), path)
      val deriver = DefaultFeedDeriver()
      lateinit var rows: List<dev.deepu.fast.core.model.FeedRow>
      lateinit var projection: dev.deepu.fast.core.sync.ThreadProjection
      reduceRuns +=
        timeMs {
          projection = ThreadReducer.snapshot(values(frame).single())
          rows = deriver.derive(FeedInputBuilder().build(projection), null).rows
        }
      persistRuns +=
        timeMs {
          db.write {
            ThreadStore(db).saveProjection(this, ref, projection, 40, replace = true, screen = screen)
            FeedRowLedger(ref).save(this, rows)
          }
        }
      lastRowCount = rows.size
      db.close()
      if (run == 0) report.appendLine("snapshot frame bytes: ${frame.length}")
    }
    val emptyStreamingReplyIsHidden = items - 1
    assertEquals(emptyStreamingReplyIsHidden, lastRowCount)
    report.appendLine("3000-item snapshot parse+reduce+derive: median ${"%.1f".format(median(reduceRuns.drop(2)))} ms (first ${"%.1f".format(reduceRuns[0])} ms)")
    report.appendLine("3000-item snapshot persist (records + feed rows, one txn): median ${"%.1f".format(median(persistRuns.drop(2)))} ms (first ${"%.1f".format(persistRuns[0])} ms)")

    val projection = ThreadReducer.snapshot(values(frame).single())
    val builder = FeedInputBuilder()
    val deriver = DefaultFeedDeriver()
    var output = deriver.derive(builder.build(projection), null)
    val published = MutableStateFlow(output.rows)
    var offset = 0
    val perDelta = ArrayList<Double>()
    for (index in 0 until deltas) {
      val text = deltaFrame(41L + index, offset, "word ")
      perDelta +=
        timeMs {
          for (value in values(text)) ThreadReducer.applyTextDelta(projection, value)
          output = deriver.derive(builder.build(projection), output)
          published.value = output.rows
        }
      offset += 5
    }
    assertEquals(deltas * 5, projection.messages["m${items - 1}"]!!["text"].toString().length - 2)
    assertEquals(items, output.rows.size)
    val reply = output.rows.last() as dev.deepu.fast.core.model.AssistantMessageRow
    assertEquals(true, reply.streaming)
    val steady = perDelta.drop(500)
    report.appendLine(
      "per delta parse+apply+derive+publish on a 3000-row thread: median ${"%.3f".format(median(steady))} ms, p99 ${"%.3f".format(steady.sorted()[steady.size * 99 / 100])} ms"
    )

    val coldRuns = ArrayList<Double>()
    repeat(7) {
      val db = Database.open(BundledSQLiteDriver(), path)
      var count = 0
      coldRuns += timeMs { count = ThreadStore(db).readTail(ref, 60).rows.size }
      assertEquals(60, count)
      db.close()
    }
    report.appendLine("cold read of newest 60 feed rows (fresh connection): median ${"%.2f".format(median(coldRuns.drop(2)))} ms (first ${"%.2f".format(coldRuns[0])} ms)")
    dir.deleteRecursively()

    val out = File("build/perf/sync.txt")
    out.parentFile.mkdirs()
    out.writeText(report.toString())
    println(report)
  }
}
