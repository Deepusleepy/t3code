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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What an hour with a list of 40 active threads downloads on a link of 0.5 Mbit/s, where the host has a
 * whole message on its way before a cancel can reach it. On a virtual clock.
 * Run with `:core:timedBench --tests '*SlowLinkBenchTest'`.
 */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class SlowLinkBenchTest {
  private val lifecycle = Trace("lifecycle")

  @Test
  fun hour() {
    println(
      buildString {
        appendLine("| Network | Each thread | Touches | Reads | MB | Threads stored |")
        appendLine("| --- | ---: | --- | ---: | ---: | ---: |")
        for (metered in listOf(true, false)) for (kb in listOf(24L, 198L, 2_000L)) for (touchEveryMs in listOf(null, 4_000L)) {
          appendLine("| ${if (metered) "metered" else "Wi-Fi"} | $kb KB | ${touchEveryMs?.let { "every ${it / 1_000} s" } ?: "none"} | ${hour(metered, kb * 1_000, touchEveryMs)} |")
        }
      }
    )
  }

  private fun hour(metered: Boolean, threadBytes: Long, touchEveryMs: Long?): String {
    var told = ""
    runTest {
      val rig = EngineRig(this)
      val link = Mutex()
      var done = 0L
      var sendingSinceMs: Long? = null
      fun arrived() = done + (sendingSinceMs?.let { ((testScheduler.currentTime - it) * SLOW_BYTES_PER_MS).toLong() } ?: 0)
      rig.ahead = AheadLane({ testScheduler.currentTime }, AheadLimits(), ::arrived).also { it.metered(metered) }
      rig.thread(lifecycle, 60)
      for (index in 1..40) {
        rig.shell.happened += row(index)
        val thread = rig.thread(lifecycle, 60, ThreadId("a$index"))
        val whole = json(lifecycle.snapshot.toString().replace("\"t1\"", "\"a$index\""))
        thread.answerSubscribe = { stream ->
          backgroundScope.launch {
            delay(ROUND_TRIP_MS)
            link.withLock {
              if (!stream.open) return@launch
              sendingSinceMs = testScheduler.currentTime
              delay((threadBytes / SLOW_BYTES_PER_MS).toLong())
              sendingSinceMs = null
              done += threadBytes
            }
            if (stream.open) stream.emit(listOf(whole, HostWire.threadSynchronized))
          }
          true
        }
      }
      rig.start()
      repeat((3_600_000 / STEP_MS).toInt()) { step ->
        rig.pass(STEP_MS)
        if (touchEveryMs != null && step * STEP_MS % touchEveryMs == 0L) {
          checkNotNull(rig.ahead).touched()
        }
      }
      rig.assertQuiet()
      val stored = rig.threads.keys.count { rig.storage.cache.manifest(rig.owner, ThreadId(it)) != null }
      told = "${rig.threads.values.sumOf { it.asks.size }} | ${"%.1f".format(arrived() / 1e6)} | $stored"
    }
    return told
  }

  private fun row(index: Int): JsonObject {
    val golden = Golden.values("shell/thread-updated").first()
    val first = Golden.values("shell/snapshot").first().obj("snapshot")!!.long("snapshotSequence")!!
    val changed =
      (golden["thread"] as JsonObject) +
        mapOf(
          "id" to JsonPrimitive("a$index"),
          "status" to JsonPrimitive("idle"),
          "updatedAt" to JsonPrimitive("2026-12-15T09:${10 + index}:00.000Z"),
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
