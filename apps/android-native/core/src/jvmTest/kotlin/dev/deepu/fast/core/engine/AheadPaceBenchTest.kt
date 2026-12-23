package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * How long after the list goes live each likely thread is ready, on a virtual clock: round trips, the
 * host's work and the pauses between reads, exact and the same on every machine. It leaves out the
 * phone's own work. Run with `:core:timedBench --tests '*AheadPaceBenchTest'`.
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

  /** What an hour with the list open costs on a link of 0.5 Mbit/s, where the host has a whole message on its way before a cancel can reach it. */
  @Test
  fun slowLinkHour() {
    val before = AheadLimits(failedMeteredMs = 60_000, stoppedMs = 0, stoppedMeteredMs = 0, longestRetryMs = 60_000, progressBytes = Long.MAX_VALUE)
    println(
      buildString {
        appendLine("| Network | Each of the likely threads | Touches | Before: reads, MB, threads stored | After: reads, MB, threads stored |")
        appendLine("| --- | ---: | --- | ---: | ---: |")
        for (metered in listOf(true, false)) for (kb in listOf(198L, 2_000L)) for (touchEveryMs in listOf(null, 4_000L)) {
          appendLine("| ${if (metered) "metered" else "Wi-Fi"} | $kb KB | ${touchEveryMs?.let { "every ${it / 1_000} s" } ?: "none"} | ${hour(before, metered, kb * 1_000, touchEveryMs)} | ${hour(AheadLimits(), metered, kb * 1_000, touchEveryMs)} |")
        }
      }
    )
  }

  private fun hour(limits: AheadLimits, metered: Boolean, threadBytes: Long, touchEveryMs: Long?): String {
    var told = ""
    runTest {
      val rig = EngineRig(this)
      var linkFreeAtMs = 0L
      var sent = 0L
      fun arrived() = sent - ((linkFreeAtMs - testScheduler.currentTime).coerceAtLeast(0) * SLOW_BYTES_PER_MS).toLong()
      rig.ahead = AheadLane({ testScheduler.currentTime }, limits, ::arrived).also { it.metered(metered) }
      rig.thread(lifecycle, 60)
      for (index in 1..5) {
        rig.shell.happened += row(index)
        val thread = rig.thread(lifecycle, 60, ThreadId("a$index"))
        val whole = json(lifecycle.snapshot.toString().replace("\"t1\"", "\"a$index\""))
        thread.answerSubscribe = { stream ->
          backgroundScope.launch {
            delay((linkFreeAtMs - testScheduler.currentTime).coerceAtLeast(0) + ROUND_TRIP_MS)
            if (stream.open) {
              sent += threadBytes
              linkFreeAtMs = testScheduler.currentTime + (threadBytes / SLOW_BYTES_PER_MS).toLong()
              delay(linkFreeAtMs - testScheduler.currentTime)
              if (stream.open) stream.emit(listOf(whole, HostWire.threadSynchronized))
            }
          }
          true
        }
      }
      rig.start()
      repeat((3_600_000 / STEP_MS).toInt()) { step ->
        rig.pass(STEP_MS)
        if (touchEveryMs != null && step * STEP_MS % touchEveryMs == 0L) {
          checkNotNull(rig.ahead).touched()
          rig.engine.touched()
        }
      }
      rig.assertQuiet()
      val stored = rig.threads.keys.count { rig.storage.cache.manifest(rig.owner, ThreadId(it)) != null }
      told = "${rig.threads.values.sumOf { it.asks.size }}, ${"%.1f".format(arrived() / 1e6)}, $stored"
    }
    return told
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

  private companion object {
    const val SLOW_BYTES_PER_MS = 62.5
    const val ROUND_TRIP_MS = 70L
    const val STEP_MS = 100L
  }
}
