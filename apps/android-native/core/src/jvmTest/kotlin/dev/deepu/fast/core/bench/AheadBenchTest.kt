package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.AheadLimits
import dev.deepu.fast.core.persist.MemoryVault
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue

/**
 * What a tap on a thread the user had not opened costs after a time away with agents at work, with and
 * without reading likely threads ahead. Three threads move while the app is dead. The app starts, the
 * user looks at the list, presses the second most recent one for 80 ms and lets go: that is when the
 * clock starts. Both ways run against the same host state.
 * Run with `:core:hostBench -PbenchRounds=n --tests '*AheadBenchTest'`. One round is a quick check of
 * the fast Wi-Fi setup, cold. From two on every setup runs after a warmup, each its own test so they can run apart.
 */
class AheadBenchTest {
  private enum class Way(val title: String) {
    Never("never read ahead"),
    AtOnce("read ahead, tapped as the list goes live"),
    Ready("read ahead, tapped once it was done"),
  }

  private class Away(val title: String, val turns: Int, val toolsPerTurn: Int)

  private class Setup(val profile: NetworkProfile, val hostName: String, val threadSnapshotMs: Long)

  private data class Case(val network: String, val host: String, val away: String, val way: Way)

  private class Run(
    val firstFrameIsNewest: Boolean,
    val newestMs: Double,
    val currentMs: Double,
    /** From the live list to the stored copy of the tapped thread, and of all three. */
    val targetReadyMs: Double,
    val allReadyMs: Double,
    val listReads: Int,
    val listSnapshots: Int,
    val listKb: Double,
    val tapReads: Int,
    val tapKb: Double,
    val clientCpuMs: Double,
    val clientAllocMb: Double,
  )

  private class Spent(val cpuNs: Long, val allocated: Long)

  private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val results = LinkedHashMap<Case, MutableList<Run>>()
  private val failures = ArrayList<String>()
  private var told = 0

  @Test fun wifiWithAFastHost() = measure(NetworkProfile.WifiLan, FAST, quick = true)

  @Test fun wifiWithASlowHost() = measure(NetworkProfile.WifiLan, SLOW)

  @Test fun wifiWithAStrugglingHost() = measure(NetworkProfile.WifiLan, STRUGGLING)

  @Test fun relayWithAFastHost() = measure(NetworkProfile.WanRelay, FAST)

  @Test fun relayWithASlowHost() = measure(NetworkProfile.WanRelay, SLOW)

  @Test fun relayWithAStrugglingHost() = measure(NetworkProfile.WanRelay, STRUGGLING)

  private fun measure(profile: NetworkProfile, threadSnapshotMs: Long, quick: Boolean = false) {
    val rounds = System.getProperty("fast.benchRounds")?.toIntOrNull() ?: 1
    require(rounds > 0) { "Set -PbenchRounds to a positive number" }
    assumeTrue("Run with -PbenchRounds=2 or more to include the full matrix", quick || rounds > 1)
    val setup = Setup(profile, "$threadSnapshotMs ms", threadSnapshotMs)
    if (rounds > 1) runBlocking { suite(setup, rounds = 1, record = false) }
    runBlocking { suite(setup, rounds, record = true) }
    val report = report(rounds)
    File("build/bench").apply { mkdirs() }.resolve("ahead-${profile.name}-$threadSnapshotMs.txt").writeText(report)
    println(report)
    assertEquals(emptyList(), failures)
  }

  private suspend fun suite(setup: Setup, rounds: Int, record: Boolean) {
    SeededT3Server(simulateHostLatency = true, threadSnapshotMs = setup.threadSnapshotMs).use { server ->
      TcpShapingProxy(server.port, setup.profile).use { proxy ->
        val phones = listOf(false, true).associateWith { Phone(server, proxy, readsAhead = it) }
        try {
          for (phone in phones.values) phone.client().use { it.seed(SeedPlan(MOVING + STILL, emptyMap())) }
          for (phone in phones.values) phone.catchUp()
          server.awaitIdle(SEEDED_QUIET_MS)
          server.visited.clear()
          repeat(rounds) {
            for (away in AWAYS) {
              suspend fun measure(way: Way, sentinel: String) {
                val run = phones.getValue(way != Way.Never).run(way, sentinel)
                if (record) results.getOrPut(Case(setup.profile.name, setup.hostName, away.title, way), ::ArrayList) += run
              }
              val first = work(server, away)
              measure(Way.Never, first)
              measure(Way.Ready, first)
              measure(Way.AtOnce, work(server, away))
              phones.getValue(false).catchUp()
            }
          }
          for (thread in server.visited - TAPPED.threadId.value) failures += "${setup.profile.name} ${setup.hostName}: $thread was marked as read and nobody opened it"
        } finally {
          for (phone in phones.values) phone.dir.deleteRecursively()
        }
      }
    }
  }

  private fun work(server: SeededT3Server, away: Away): String {
    val sentinel = "$${++told}$"
    for (ref in MOVING) server.mutateThread(ref.threadId.value, away.turns, away.toolsPerTurn, sentinel)
    return sentinel
  }

  private inner class Phone(private val server: SeededT3Server, private val proxy: TcpShapingProxy, private val readsAhead: Boolean) {
    val dir: File = Files.createTempDirectory("fast-ahead").toFile()
    private val vault = MemoryVault()

    fun client() =
      BenchClient(
        BundledSQLiteDriver(),
        dir,
        vault,
        "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE",
        0,
        ahead = if (readsAhead) AheadLimits() else AheadLimits(threads = 0, threadsMetered = 0),
      )

    suspend fun catchUp() =
      client().use {
        it.start()
        it.open(TAPPED)
        it.awaitLive()
        it.awaitThreadLive(TAPPED)
        it.leave()
      }

    /** The app goes behind another one, so what it holds is stored before the process dies. */
    private suspend fun BenchClient.leave() {
      release(TAPPED)
      lifecycle(BenchLifecycle.Background)
      delay(STORED_MS)
    }

    suspend fun run(way: Way, sentinel: String): Run {
      server.awaitIdle(QUIET_MS, waitForDisconnect = true)
      server.resetStats()
      proxy.resetStats()
      val result = client().use { client ->
        client.unmetered()
        val before = spent()
        client.start()
        client.awaitLive()
        val liveNs = System.nanoTime()
        val ready = if (way == Way.Ready) awaitReady(client, liveNs) else emptyMap()
        if (way == Way.Never) delay(LOOK_MS)
        val after = spent()
        val reads = server.stats().subscribes.filter { it.stream == "thread" }
        val listBytes = proxy.stats().rxWireBytes

        client.press(TAPPED, PRESS_MS)
        val upNs = System.nanoTime()
        client.open(TAPPED)
        val firstFrameIsNewest = client.rowTexts(TAPPED).any { sentinel in it }
        client.awaitRow(TAPPED, "Completed analysis for $sentinel.")
        val newestMs = msSince(upNs)
        client.awaitThreadLive(TAPPED)
        val currentMs = msSince(upNs)
        val all = server.stats().subscribes.filter { it.stream == "thread" }
        val run =
          Run(
            firstFrameIsNewest = firstFrameIsNewest,
            newestMs = newestMs,
            currentMs = currentMs,
            targetReadyMs = ready[TAPPED] ?: Double.NaN,
            allReadyMs = ready.values.maxOrNull() ?: Double.NaN,
            listReads = reads.size,
            listSnapshots = reads.count { it.snapshotForm != null },
            listKb = listBytes / 1e3,
            tapReads = all.count { it.thread == TAPPED.threadId.value } - reads.count { it.thread == TAPPED.threadId.value },
            tapKb = (proxy.stats().rxWireBytes - listBytes) / 1e3,
            clientCpuMs = (after.cpuNs - before.cpuNs) / 1e6,
            clientAllocMb = (after.allocated - before.allocated) / 1e6,
          )
        client.leave()
        run
      }
      server.awaitIdle(QUIET_MS, waitForDisconnect = true)
      return result
    }

    private suspend fun awaitReady(client: BenchClient, liveNs: Long): Map<ThreadRef, Double> {
      val ready = LinkedHashMap<ThreadRef, Double>()
      withTimeoutOrNull(READY_TIMEOUT_MS) {
        var reading = emptySet<String>()
        while (ready.size < MOVING.size) {
          val now = client.resident
          for (ref in MOVING) if (ref.threadId.value in reading && ref.threadId.value !in now) ready.putIfAbsent(ref, msSince(liveNs))
          reading = now
          delay(1)
        }
      } ?: error("only ${ready.keys} were read ahead; the host was asked for ${server.stats().subscribes.map { "${it.stream} ${it.thread} whole=${it.snapshotForm != null}" }}; still reading ${client.resident}; errors ${client.errors}")
      return ready
    }
  }

  private fun spent(): Spent {
    val ids = threads.allThreadIds
    val infos = threads.getThreadInfo(ids, 0)
    val allocated = threads.getThreadAllocatedBytes(ids)
    var cpuNs = 0L
    var bytes = 0L
    for (index in ids.indices) {
      val name = infos[index]?.threadName ?: continue
      if (SyncBenchmarkTest.NON_CLIENT_THREAD_PREFIXES.any(name::startsWith)) continue
      cpuNs += threads.getThreadCpuTime(ids[index]).coerceAtLeast(0)
      bytes += allocated[index].coerceAtLeast(0)
    }
    return Spent(cpuNs, bytes)
  }

  private fun report(rounds: Int) = buildString {
    appendLine("### Taps after time away, $rounds rounds")
    appendLine("network\t${NetworkProfile.MODEL}")
    appendLine("Open runs from press to current and includes concurrent reads. Earlier runs waited for the host to go idle.")
    appendLine("| Network | Host | Away | Way | First frame newest | Newest ms, median (worst) | Current ms, median (worst) | Tapped thread ready ms | All ready ms | Thread replies before press (whole) | KB before press | Tapped thread replies during open | Total KB during open | Client CPU ms before press | Client MB allocated before press |")
    appendLine("| --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for ((case, runs) in results) {
      fun median(of: (Run) -> Double) = runs.map(of).sorted()[runs.size / 2]
      fun spread(of: (Run) -> Double) = runs.map(of).sorted().let { "%.0f (%.0f)".format(it[it.size / 2], it.last()) }
      fun whole(of: (Run) -> Int) = median { of(it).toDouble() }.toInt()
      val ready = if (case.way == Way.Ready) "${spread(Run::targetReadyMs)} | ${spread(Run::allReadyMs)}" else "- | -"
      appendLine(
        "| ${case.network} | ${case.host} | ${case.away} | ${case.way.title} | ${runs.count(Run::firstFrameIsNewest)}/${runs.size} | ${spread(Run::newestMs)} | ${spread(Run::currentMs)} | $ready | " +
          "${whole(Run::listReads)} (${whole(Run::listSnapshots)}) | ${"%.0f".format(median(Run::listKb))} | ${whole(Run::tapReads)} | ${"%.1f".format(median(Run::tapKb))} | ${"%.0f".format(median(Run::clientCpuMs))} | ${"%.1f".format(median(Run::clientAllocMb))} |"
      )
    }
  }

  private fun msSince(from: Long) = (System.nanoTime() - from) / 1e6

  private companion object {
    val ENV = EnvironmentId("env-bench-1")
    val TAPPED = ThreadRef(ENV, ThreadId("t-untouched"))
    /** In the order they move, so the tapped one is the second most recent. */
    val MOVING = listOf(ThreadRef(ENV, ThreadId("t-stale-small")), TAPPED, ThreadRef(ENV, ThreadId("t-stale-large")))
    val STILL = listOf(ThreadRef(ENV, ThreadId("t-approval")), ThreadRef(ENV, ThreadId("t-heavy-turn")))
    /** What a whole thread costs the host: a quick Mac, a PC with many agents, and that PC at its worst tenth. */
    const val FAST = 13L
    const val SLOW = 200L
    const val STRUGGLING = 1_000L
    /** Medians of 26.8 h of a real host's events. */
    val AWAYS = listOf(Away("1 min", turns = 4, toolsPerTurn = 8), Away("5 min", turns = 13, toolsPerTurn = 8), Away("1 h", turns = 32, toolsPerTurn = 15))
    const val PRESS_MS = 80L
    const val STORED_MS = 250L
    const val LOOK_MS = 300L
    const val QUIET_MS = 60L
    const val SEEDED_QUIET_MS = 1_000L
    const val READY_TIMEOUT_MS = 20_000L
  }
}
