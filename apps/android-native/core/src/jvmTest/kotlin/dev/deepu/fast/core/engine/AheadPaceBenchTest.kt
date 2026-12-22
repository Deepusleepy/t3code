package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * How long after the list goes live each likely thread is ready, on a virtual clock: round trips, the
 * host's work and the pauses between reads, exact and the same on every machine. It leaves out the
 * phone's own work. Run with `-Pbench=true --tests '*AheadPaceBenchTest'`.
 */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class AheadPaceBenchTest {
  private val lifecycle = Trace("lifecycle")

  @Test
  fun readyTimes() {
    val report = buildString {
      appendLine("| Round trip | Host work | Rest | Wait without reading ahead | Five moved threads ready after ms |")
      appendLine("| ---: | ---: | ---: | ---: | --- |")
      for (roundTripMs in listOf(12L, 70L)) for (hostMs in listOf(13L, 200L, 1_000L)) for (rest in listOf(3, 1)) {
        appendLine("| $roundTripMs | $hostMs | $rest x | ${roundTripMs + hostMs} | ${ready(roundTripMs + hostMs, rest).joinToString(", ")} |")
      }
    }
    println(report)
  }

  private fun ready(answerMs: Long, rest: Int): List<Long> {
    val ready = ArrayList<Long>()
    runTest {
      val rig = EngineRig(this)
      rig.ahead = AheadLane({ testScheduler.currentTime }, AheadLimits(restPerAnswer = rest)).also { it.metered(false) }
      rig.threadAnswerMs = answerMs
      rig.thread(lifecycle, 60)
      for (index in 1..5) rig.shell.happened += row(index).also { rig.thread(lifecycle, 60, ThreadId("a$index")) }
      rig.start()
      while (rig.engine.shell.value.freshness != Freshness.Current) rig.pass(1)
      val live = testScheduler.currentTime
      var reading = emptySet<String>()
      while (ready.size < 5 && testScheduler.currentTime < live + 60_000) {
        rig.pass(1)
        val now = rig.engine.owners.mapTo(HashSet()) { it.thread.value }
        for (thread in reading - now) ready += testScheduler.currentTime - live
        reading = now
      }
      rig.assertQuiet()
    }
    return ready
  }

  private fun row(index: Int): JsonObject {
    val golden = Golden.values("shell/thread-updated").first()
    val first = Golden.values("shell/snapshot").first().obj("snapshot")!!.long("snapshotSequence")!!
    val changed =
      (golden["thread"] as JsonObject) +
        mapOf(
          "id" to JsonPrimitive("a$index"),
          "status" to JsonPrimitive("idle"),
          "updatedAt" to JsonPrimitive("2026-12-15T09:0$index:00.000Z"),
          "settledAt" to JsonNull,
          "pendingRuntimeRequest" to JsonNull,
        )
    return JsonObject(golden + ("thread" to JsonObject(changed))).at(first + index)
  }
}
