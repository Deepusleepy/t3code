package dev.deepu.fast.core.bench

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.shellValues
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

class ListPresenterBenchTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val lines = ArrayList<String>()
  private val env = EnvironmentId("env1")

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

  @Test
  fun aListWithPendingActionsCostsWhatAPlainListCosts() {
    val state = wide(THREADS)
    val ids = ArrayList<String>()
    state.threads.forEach { ids += it.id.value }
    val patches =
      listOf(
        RowPatch(ThreadId(ids[1]), RowEffect.Hide, null),
        RowPatch(ThreadId(ids[2]), RowEffect.Title("Renamed"), null),
        RowPatch(ThreadId(ids[3]), RowEffect.Hide, Seq(state.cursor.value + 1)),
      )
    assertEquals(THREADS - 2, ThreadListPresenter(env, "Dev").present(state, emptyList(), NOW, patches).size)

    for ((label, with) in listOf("list cold $THREADS rows" to emptyList(), "list cold $THREADS rows, 3 pending actions" to patches)) {
      repeat(WARMUP) { ThreadListPresenter(env, "Dev").present(state, emptyList(), NOW, with) }
      val samples = ArrayList<Sample>()
      repeat(SAMPLES) { samples += measure { ThreadListPresenter(env, "Dev").present(state, emptyList(), NOW, with).size.toLong() } }
      report(label, samples)
    }

    for ((label, with) in listOf("list warm nudge $THREADS rows" to { emptyList<RowPatch>() }, "list warm nudge, 3 pending actions" to { patches.toList() })) {
      val presenter = ThreadListPresenter(env, "Dev")
      repeat(WARMUP) { presenter.present(state, emptyList(), NOW, with()) }
      val samples = ArrayList<Sample>()
      repeat(SAMPLES) { samples += measure { presenter.present(state, emptyList(), NOW, with()).size.toLong() } }
      report(label, samples)
    }

    run {
      val presenter = ThreadListPresenter(env, "Dev")
      var step = 0
      repeat(WARMUP) { presenter.present(state, emptyList(), NOW, if (step++ % 2 == 0) patches else emptyList()) }
      val samples = ArrayList<Sample>()
      repeat(SAMPLES) { samples += measure { presenter.present(state, emptyList(), NOW, if (step++ % 2 == 0) patches else emptyList()).size.toLong() } }
      report("list patch toggle $THREADS rows, 3 actions", samples)
    }

    File("build/bench").mkdirs()
    File("build/bench/list.txt").writeText(lines.joinToString("\n", postfix = "\n"))
  }

  private fun wide(count: Int): ShellState {
    var state: ShellState? = null
    for (value in shellValues("shell/two-projects-same-titles")) {
      val result = ShellReducer.reduce(state, value)
      if (result is ShellReduction.Applied) state = result.state
    }
    val seed = checkNotNull(state)
    val samples = ArrayList<ThreadSummary>()
    seed.threads.forEach { samples += it }
    var threads = seed.threads
    for (index in 0 until count - seed.threads.size) {
      val id = "bench-$index"
      val from = samples[index % samples.size]
      threads = threads.put(id, from.copy(id = ThreadId(id), title = "${from.title} $index"))
    }
    return seed.copy(threads = threads)
  }

  private companion object {
    const val THREADS = 400
    const val NOW = 1_797_325_200_000L
    const val WARMUP = 15
    const val SAMPLES = 31
  }
}
