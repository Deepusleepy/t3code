package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.feed.FeedOutput
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.ThreadPresenter
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import dev.deepu.fast.core.model.AssistantMessageRow as OldAssistantMessageRow
import dev.deepu.fast.core.model.ReasoningRow as OldReasoningRow
import dev.deepu.fast.core.model.UserMessageRow as OldUserMessageRow
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

class PresenterBenchTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val lines = ArrayList<String>()
  private val thread = ThreadId(SeededT3Server.DERIVE_THREAD)

  private class Sample(val micros: Double, val bytes: Long)

  private inline fun measure(block: () -> Long): Sample {
    val id = Thread.currentThread().id
    val b0 = mx.getThreadAllocatedBytes(id)
    val t0 = System.nanoTime()
    sink = sink xor block()
    val micros = (System.nanoTime() - t0) / 1_000.0
    return Sample(micros, (mx.getThreadAllocatedBytes(id) - b0).coerceAtLeast(0L))
  }

  private fun p50(samples: List<Sample>): Double = samples.map { it.micros }.sorted()[samples.size / 2]

  private fun report(label: String, samples: List<Sample>) {
    val times = samples.map { it.micros }.sorted()
    val bytes = samples.map { it.bytes }.sorted()
    val line =
      "%-44s p50 %9.1f µs  p90 %9.1f µs  min %9.1f µs  alloc p50 %9.1f KB  n=%d"
        .format(label, times[times.size / 2], times[times.size * 9 / 10], times.first(), bytes[bytes.size / 2] / 1024.0, samples.size)
    println(line)
    lines += line
  }

  private fun view(state: ThreadState) = ThreadView(1, state, ViewSource.Live, Freshness.Current, emptyMap(), 1)

  @Test
  fun thePresenterIsNoSlowerThanTheOldDeriveOnRows3And4() {
    SeededT3Server().use { server ->
      val fixture = server.addDeriveFixture()
      assertEquals(3_000, fixture.turnItems.size)
      val snapshot = snapshotOf(server)
      val state = decodeSnapshot(snapshot.toString(), thread)
      assertEquals(3_000, state.items.size)

      val messageText = fixture.messages.associate { it.string("id")!! to it.string("text")!! }
      val oldWindow = DefaultFeedDeriver().derive(FeedInputBuilder().build(ShippedThreadReducer.snapshot(snapshot)), null).rows.takeLast(WINDOW)
      val oldTexts =
        oldWindow.mapNotNull { row ->
          when (row) {
            is OldUserMessageRow -> row.text
            is OldReasoningRow -> row.text
            is OldAssistantMessageRow -> messageText.getValue(row.messageId.value)
            else -> null
          }
        }

      val probe = ThreadPresenter()
      val model = probe.present(view(state), emptyList(), null, emptyList())
      val markdownRows = model.rows.takeLast(WINDOW).count { it is AssistantMessageRow || it is PlanRow }
      assertTrue(markdownRows > 0)
      assertEquals(markdownRows, probe.parsedRows, "every markdown row of the default window is parsed")
      assertTrue(model.rows.dropLast(WINDOW).filterIsInstance<AssistantMessageRow>().all { it.blocks == null }, "nothing above the window is parsed")

      repeat(WARMUP) {
        oldCold(snapshot, oldTexts)
        newCold(state)
      }
      val oldRow4 = ArrayList<Sample>()
      val newRow4 = ArrayList<Sample>()
      repeat(SAMPLES) {
        val projection = ShippedThreadReducer.snapshot(snapshot)
        oldRow4 += measure { DefaultFeedDeriver().derive(FeedInputBuilder().build(projection), null).rows.size.toLong() + oldTexts.sumOf { MarkdownParser.parse(it).size.toLong() } }
        newRow4 += measure { newCold(state) }
      }
      report("old row 4 cold derive 3000 + parse window", oldRow4)
      report("new row 4 cold present 3000 + parse window", newRow4)
      lines += "row 4 window: old parses ${oldTexts.size} texts of the last $WINDOW rows, new parses $markdownRows markdown rows of the last $WINDOW rows"

      val projection = ShippedThreadReducer.snapshot(snapshot)
      val builder = FeedInputBuilder()
      val deriver = DefaultFeedDeriver()
      var previous: FeedOutput = deriver.derive(builder.build(projection), null)
      var held = state
      val presenter = ThreadPresenter()
      presenter.present(view(held), emptyList(), null, emptyList())
      val oldRow3 = ArrayList<Sample>()
      val newRow3 = ArrayList<Sample>()
      repeat(WARMUP + SAMPLES) { index ->
        val event = server.appendToolItem(SeededT3Server.DERIVE_THREAD)
        val wire = event.toString()
        val old = measure {
          ShippedThreadReducer.apply(projection, event.getValue("event").jsonObject)
          previous = deriver.derive(builder.build(projection), previous)
          previous.rows.size.toLong()
        }
        val new = measure {
          held = held.reduced(decodeThread(wire, thread), thread)
          presenter.present(view(held), emptyList(), null, emptyList()).rows.size.toLong()
        }
        if (index >= WARMUP) {
          oldRow3 += old
          newRow3 += new
        }
      }
      report("old row 3 one tool item on 3000", oldRow3)
      report("new row 3 one tool item on 3000", newRow3)
      lines += "row 3: the new side decodes the event text; the old side is handed the event already parsed"
      val incremental = presenter.present(view(held), emptyList(), null, emptyList()).rows
      assertEquals(ThreadPresenter().present(view(held), emptyList(), null, emptyList()).rows.map { it.key }, incremental.map { it.key }, "the patched rows are the rows a cold present derives")
      val everyFold = incremental.filterIsInstance<RunFoldRow>().mapTo(HashSet()) { it.key }
      val expanded = ThreadPresenter().apply { folds(everyFold) }.present(view(held), emptyList(), null, emptyList()).rows
      assertEquals(previous.rows.size, expanded.size, "with every fold open the new side shows the rows the old one does")
      lines += "row 3 rows: old ${previous.rows.size}, new ${incremental.size} with completed runs folded, ${expanded.size} with every fold open"

      File("build/bench").mkdirs()
      File("build/bench/presenter.txt").writeText(lines.joinToString("\n", postfix = "\n"))
      assertTrue(p50(newRow4) <= p50(oldRow4), "row 4 regressed: new ${p50(newRow4)} µs, old ${p50(oldRow4)} µs")
      assertTrue(p50(newRow3) <= p50(oldRow3), "row 3 regressed: new ${p50(newRow3)} µs, old ${p50(oldRow3)} µs")
    }
  }

  private fun newCold(state: ThreadState): Long = ThreadPresenter().present(view(state), emptyList(), null, emptyList()).rows.size.toLong()

  private fun oldCold(snapshot: JsonObject, texts: List<String>): Long =
    DefaultFeedDeriver().derive(FeedInputBuilder().build(ShippedThreadReducer.snapshot(snapshot)), null).rows.size.toLong() + texts.sumOf { MarkdownParser.parse(it).size.toLong() }

  private fun snapshotOf(server: SeededT3Server): JsonObject {
    val request = JsonObject(mapOf("threadId" to JsonPrimitive(SeededT3Server.DERIVE_THREAD), "requestCompletionMarker" to JsonPrimitive(true)))
    return server.handleSubscribeThread(request).map { it.jsonObject }.first { it.string("kind") == "snapshot" }
  }

  private companion object {
    const val WINDOW = 16
    const val WARMUP = 15
    const val SAMPLES = 31
  }
}
