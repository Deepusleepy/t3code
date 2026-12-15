package dev.deepu.fast.core.bench

import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.feed.FeedOutput
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.sync.ThreadReducer
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The old runtime's side of benchmark rows 3 and 4: the projection, input builder, deriver and
 * parser the app ships today, on the seeded server's derive fixture of 3,000 turn items.
 */
class OldDeriveBaselineTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val lines = ArrayList<String>()

  private class Sample(val micros: Double, val bytes: Long)

  private inline fun measure(block: () -> Long): Sample {
    val thread = Thread.currentThread().id
    val b0 = mx.getThreadAllocatedBytes(thread)
    val t0 = System.nanoTime()
    sink = sink xor block()
    val micros = (System.nanoTime() - t0) / 1_000.0
    return Sample(micros, (mx.getThreadAllocatedBytes(thread) - b0).coerceAtLeast(0L))
  }

  private fun report(label: String, samples: List<Sample>) {
    val times = samples.map { it.micros }.sorted()
    val bytes = samples.map { it.bytes }.sorted()
    val line =
      "old-derive %-34s p50 %9.1f µs  p90 %9.1f µs  min %9.1f µs  alloc p50 %9.1f KB  n=%d"
        .format(label, times[times.size / 2], times[times.size * 9 / 10], times.first(), bytes[bytes.size / 2] / 1024.0, samples.size)
    println(line)
    lines += line
  }

  @Test
  fun recordsTheOldDeriveOfOneToolItemAndOfAColdThreadOf3000Rows() {
    SeededT3Server().use { server ->
      val fixture = server.addDeriveFixture()
      assertEquals(3_000, fixture.turnItems.size)
      val snapshot = snapshotOf(server)
      assertEquals(3_000, ThreadReducer.snapshot(snapshot).turnItems.size)

      val messageText = fixture.messages.associate { it.string("id")!! to it.string("text")!! }
      val windowRows = DefaultFeedDeriver().derive(FeedInputBuilder().build(ThreadReducer.snapshot(snapshot)), null).rows.takeLast(WINDOW)
      assertEquals(WINDOW, windowRows.size)
      val windowText =
        windowRows.mapNotNull { row ->
          when (row) {
            is UserMessageRow -> row.text
            is ReasoningRow -> row.text
            is AssistantMessageRow -> messageText.getValue(row.messageId.value)
            else -> null
          }
        }
      repeat(WARMUP) { cold(snapshot); parse(windowText) }
      val derive = List(SAMPLES) { val projection = ThreadReducer.snapshot(snapshot); measure { cold(projection) } }
      val markdown = List(SAMPLES) { measure { parse(windowText) } }
      report("row 4 cold derive 3000", derive)
      report("row 4 parse last $WINDOW rows (${windowText.size} texts)", markdown)
      report("row 4 total", derive.zip(markdown) { a, b -> Sample(a.micros + b.micros, a.bytes + b.bytes) })

      val projection = ThreadReducer.snapshot(snapshot)
      val builder = FeedInputBuilder()
      val deriver = DefaultFeedDeriver()
      var previous: FeedOutput = deriver.derive(builder.build(projection), null)
      repeat(WARMUP) { previous = appendOne(server, projection, builder, deriver, previous) }
      val append = List(SAMPLES) {
        val event = server.appendToolItem(SeededT3Server.DERIVE_THREAD)
        measure {
          ThreadReducer.apply(projection, event.getValue("event").jsonObject)
          previous = deriver.derive(builder.build(projection), previous)
          previous.rows.size.toLong()
        }
      }
      report("row 3 one tool item on 3000", append)
    }
    File("build/bench").mkdirs()
    File("build/bench/old-derive.txt").writeText(lines.joinToString("\n", postfix = "\n"))
  }

  private fun snapshotOf(server: SeededT3Server): JsonObject {
    val request = JsonObject(mapOf("threadId" to JsonPrimitive(SeededT3Server.DERIVE_THREAD), "requestCompletionMarker" to JsonPrimitive(true)))
    return server.handleSubscribeThread(request).map { it.jsonObject }.first { it.string("kind") == "snapshot" }
  }

  private fun cold(snapshot: JsonObject): Long = cold(ThreadReducer.snapshot(snapshot))

  private fun cold(projection: ThreadProjection): Long = DefaultFeedDeriver().derive(FeedInputBuilder().build(projection), null).rows.size.toLong()

  private fun parse(texts: List<String>): Long = texts.sumOf { MarkdownParser.parse(it).size.toLong() }

  private fun appendOne(server: SeededT3Server, projection: ThreadProjection, builder: FeedInputBuilder, deriver: DefaultFeedDeriver, previous: FeedOutput): FeedOutput {
    ThreadReducer.apply(projection, server.appendToolItem(SeededT3Server.DERIVE_THREAD).getValue("event").jsonObject)
    return deriver.derive(builder.build(projection), previous)
  }

  private companion object {
    const val WINDOW = 16
    const val WARMUP = 15
    const val SAMPLES = 31
  }
}
