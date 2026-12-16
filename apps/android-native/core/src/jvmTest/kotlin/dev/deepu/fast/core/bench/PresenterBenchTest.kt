package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.ThreadPresenter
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
  fun theNewPresenterOnRows3And4() {
    SeededT3Server().use { server ->
      val fixture = server.addDeriveFixture()
      assertEquals(3_000, fixture.turnItems.size)
      val state = decodeSnapshot(snapshotOf(server).toString(), thread)
      assertEquals(3_000, state.items.size)

      val probe = ThreadPresenter()
      val model = probe.present(view(state), emptyList(), null, emptyList())
      val markdownRows = model.rows.takeLast(WINDOW).count { it is AssistantMessageRow || it is PlanRow }
      assertTrue(markdownRows > 0)
      assertEquals(markdownRows, probe.parsedRows, "every markdown row of the default window is parsed")
      assertTrue(model.rows.dropLast(WINDOW).filterIsInstance<AssistantMessageRow>().all { it.blocks == null }, "nothing above the window is parsed")

      repeat(WARMUP) { newCold(state) }
      val row4 = ArrayList<Sample>()
      repeat(SAMPLES) { row4 += measure { newCold(state) } }
      report("row 4 cold present 3000 + parse window", row4)
      lines += "row 4 window: parses $markdownRows markdown rows of the last $WINDOW rows"

      var held = state
      val presenter = ThreadPresenter()
      presenter.present(view(held), emptyList(), null, emptyList())
      val row3 = ArrayList<Sample>()
      repeat(WARMUP + SAMPLES) { index ->
        val wire = server.appendToolItem(SeededT3Server.DERIVE_THREAD).toString()
        val sample = measure {
          held = held.reduced(decodeThread(wire, thread), thread)
          presenter.present(view(held), emptyList(), null, emptyList()).rows.size.toLong()
        }
        if (index >= WARMUP) row3 += sample
      }
      report("row 3 one tool item on 3000", row3)
      val incremental = presenter.present(view(held), emptyList(), null, emptyList()).rows
      assertEquals(ThreadPresenter().present(view(held), emptyList(), null, emptyList()).rows.map { it.key }, incremental.map { it.key }, "the patched rows are the rows a cold present derives")
      val everyFold = incremental.filterIsInstance<RunFoldRow>().mapTo(HashSet()) { it.key }
      val expanded = ThreadPresenter().apply { folds(everyFold) }.present(view(held), emptyList(), null, emptyList()).rows
      lines += "row 3 rows: ${incremental.size} with completed runs folded, ${expanded.size} with every fold open"

      File("build/bench").mkdirs()
      File("build/bench/presenter.txt").writeText(lines.joinToString("\n", postfix = "\n"))
    }
  }

  private fun newCold(state: ThreadState): Long = ThreadPresenter().present(view(state), emptyList(), null, emptyList()).rows.size.toLong()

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
