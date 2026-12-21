package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInSupport
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.testing.PresentFixtures
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal suspend fun <T> StateFlow<T>.await(what: String, timeoutMs: Long = 15_000, predicate: (T) -> Boolean): T =
  try {
    withTimeout(timeoutMs) { first(predicate) }
  } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
    throw AssertionError("Timed out waiting for $what; last=$value", timeout)
  }

/**
 * The end-to-end sync benchmark: the client against one seeded host through a shaping proxy. Run
 * with `-PsyncBench -PbenchRounds=n`. The client asks for every form it ships; the server records
 * what was asked and the suite asserts it, so the client cannot pass by asking for less.
 */
class SyncBenchmarkTest {
  private class Profile(val title: String, val network: NetworkProfile, val hostLatency: Boolean, val streams: Boolean)

  private class Scenario(val name: String, val visits: Int?, val opens: String? = null)

  private data class PlacementProbe(val mainUs: Double, val defaultUs: Double, val ioUs: Double) {
    val maxUs: Double
      get() = maxOf(mainUs, defaultUs, ioUs)

    val spread: Double
      get() = maxUs / minOf(mainUs, defaultUs, ioUs).coerceAtLeast(1.0)
  }

  private data class Metrics(
    val name: String,
    val firstPaintMs: Double?,
    val liveMs: Double,
    val fpCpuMs: Double?,
    val liveCpuMs: Double,
    val probeUs: Double,
    val probeSpread: Double,
    val gcCount: Long,
    val gcMs: Long,
    val rx: Long,
    val tx: Long,
    val decoded: Long,
    val rxFrameHeaders: Long,
    val tcp: Long,
    val rpcs: Long,
    val streams: Long,
    val acks: Long,
    val expectedAcks: Long,
    val unackedOnInterrupt: Long,
    val ackWindows: List<Int>,
    val configRpcs: Long,
    val configTx: Long,
    val configRx: Long,
    val configDecoded: Long,
    val flagTx: Long,
    val visits: Long,
    val expectedVisits: Int?,
    val sqlReads: Long,
    val sqlWrites: Long,
    val sqlTxns: Long,
    val sqlMs: Double,
    val draftReads: Long,
    val draftWrites: Long,
    val allocMb: Double,
    val note: String = "",
  )

  private val threadMxBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
  private val osMxBean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
  private val gcBeans = ManagementFactory.getGarbageCollectorMXBeans()
  @Volatile private var probeSink = 0L

  private fun processCpuNs(): Long = osMxBean?.processCpuTime ?: 0L

  private fun gcCount(): Long = gcBeans.sumOf { it.collectionCount }

  private fun gcTimeMs(): Long = gcBeans.sumOf { it.collectionTime }

  private fun cpuProbeUs(): Double {
    val t0 = System.nanoTime()
    var x = 123456789L
    for (i in 0 until 200_000) x = x * 6364136223846793005L + 1442695040888963407L
    probeSink = probeSink xor x
    return (System.nanoTime() - t0) / 1_000.0
  }

  private fun steadyProbeUs(): Double {
    cpuProbeUs()
    return cpuProbeUs()
  }

  private suspend fun placementProbe(): PlacementProbe {
    val mainUs = steadyProbeUs()
    val defaultUs = withContext(Dispatchers.Default) { steadyProbeUs() }
    val ioUs = withContext(Dispatchers.IO) { steadyProbeUs() }
    return PlacementProbe(mainUs, defaultUs, ioUs)
  }

  private fun isNonClientThread(name: String): Boolean =
    NON_CLIENT_THREAD_PREFIXES.any(name::startsWith)

  private fun currentThreadAllocatedBytes(): Long {
    val bean = threadMxBean ?: return 0L
    if (!bean.isThreadAllocatedMemorySupported) return 0L
    return bean.getThreadAllocatedBytes(Thread.currentThread().id).coerceAtLeast(0L)
  }

  private fun clientAllocatedBytes(): Long {
    val bean = threadMxBean ?: return 0L
    if (!bean.isThreadAllocatedMemorySupported) return 0L
    val ids = bean.allThreadIds
    val infos = bean.getThreadInfo(ids, 0)
    val bytes = bean.getThreadAllocatedBytes(ids)
    var sum = 0L
    for (i in ids.indices) {
      val info = infos[i] ?: continue
      if (isNonClientThread(info.threadName)) continue
      val b = bytes[i]
      if (b > 0L) sum += b
    }
    return sum
  }

  private val profiles =
    listOf(
      Profile("Wi-Fi LAN (12ms RTT, 80/40 Mbps), pure wire and client", NetworkProfile.WifiLan, hostLatency = false, streams = true),
      Profile("Wi-Fi LAN (12ms RTT, 80/40 Mbps), calibrated host latency", NetworkProfile.WifiLan, hostLatency = true, streams = false),
      Profile("WAN relay (70ms RTT, 20/8 Mbps), calibrated host latency", NetworkProfile.WanRelay, hostLatency = true, streams = false),
    )

  @Test
  fun measureSyncEndToEnd() {
    val rounds = System.getProperty("fast.benchRounds")?.toIntOrNull() ?: 1
    val out = File("build/bench").apply { mkdirs() }
    if (System.getProperty("fast.benchSkipWarmup") != "true") warmup()
    for (round in 1..rounds) {
      val report = StringBuilder()
      for (profile in profiles) report.append(table(profile, runSuite(profile)))
      verifyEveryFormDelivered()
      File(out, "sync-new-$round.txt").writeText(report.toString())
      println(report)
    }
  }

  private fun warmup() = runBlocking {
    val server = SeededT3Server(simulateHostLatency = false)
    val proxy = TcpShapingProxy(server.port, NetworkProfile.WifiLan)
    val dir = Files.createTempDirectory("fast-sync-warmup").toFile()
    val sqlite = CountingSQLiteDriver(BundledSQLiteDriver())
    val factory = clientFactory(proxy, sqlite)
    val env = EnvironmentId(server.environmentId)
    val cached = ThreadRef(env, ThreadId("t-untouched"))
    val approval = ThreadRef(env, ThreadId("t-approval"))
    val long = ThreadRef(env, ThreadId("t-long-3000"))
    try {
      repeat(20) { placementProbe() }
      factory(dir, 0).use { it.seed(SeedPlan(listOf(cached, approval), emptyMap())) }
      repeat(WARMUP_COLD_STARTS) { iteration ->
        proxy.awaitNoSockets()
        server.awaitIdle()
        factory(dir, 0).use { client ->
          client.start()
          client.awaitLive()
          if (iteration % 2 == 0) {
            client.touchDownImmediate(cached)
            delay(40)
          }
          client.open(cached)
          client.awaitThreadLive(cached)
          client.release(cached)
          client.open(approval)
          client.awaitThreadLive(approval)
          client.release(approval)
          if (iteration == 0 || iteration == WARMUP_COLD_STARTS - 1) {
            client.open(long)
            client.awaitThreadLive(long)
            client.loadOlder(long)
            client.release(long)
          }
        }
      }
    } finally {
      proxy.close()
      server.close()
      dir.deleteRecursively()
    }
  }

  private fun clientFactory(proxy: TcpShapingProxy, sqlite: CountingSQLiteDriver): (File, Long) -> BenchClient {
    val pairUrl = "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE"
    val vault = MemoryVault()
    return { dir, offsetMs -> BenchClient(sqlite, dir, vault, pairUrl, offsetMs) }
  }

  private fun runSuite(profile: Profile): List<Metrics> = runBlocking {
    val server = SeededT3Server(simulateHostLatency = profile.hostLatency)
    val proxy = TcpShapingProxy(server.port, profile.network)
    val dir = Files.createTempDirectory("fast-sync-bench").toFile()
    val sqlite = CountingSQLiteDriver(BundledSQLiteDriver())
    val factory = clientFactory(proxy, sqlite)
    val env = EnvironmentId(server.environmentId)
    fun ref(id: String) = ThreadRef(env, ThreadId(id))
    val results = ArrayList<Metrics>()
    val home = (1..20).map { ref("active-$it") }
    val seedPlan =
      SeedPlan(
        cached = listOf("t-untouched", "t-stale-small", "t-stale-large", "t-approval").map(::ref),
        drafts = home.take(5).associateWith { "Draft for ${it.threadId.value}, kept while the list scrolls." },
      )

    fun reset() {
      proxy.resetStats()
      server.resetStats()
      sqlite.reset()
    }

    fun capture(
      scenario: Scenario,
      firstPaintMs: Double?,
      liveMs: Double,
      fpCpuMs: Double?,
      liveCpuMs: Double,
      probe: PlacementProbe,
      gcDeltaCount: Long,
      gcDeltaMs: Long,
      allocBefore: Long,
      note: String = "",
      allocExcludeBytes: Long = 0L,
    ): Metrics {
      val host = settledAcks(server)
      val wire = proxy.stats()
      val db = sqlite.stats()
      val metrics =
        Metrics(
          name = scenario.name,
          firstPaintMs = firstPaintMs,
          liveMs = liveMs,
          fpCpuMs = fpCpuMs,
          liveCpuMs = liveCpuMs,
          probeUs = probe.maxUs,
          probeSpread = probe.spread,
          gcCount = gcDeltaCount,
          gcMs = gcDeltaMs,
          rx = wire.rxWireBytes,
          tx = wire.txWireBytes,
          decoded = host.rawDecodedWsTxBytes + host.rawDecodedHttpTxBytes,
          rxFrameHeaders = host.wsTxFrameHeaderBytes,
          tcp = wire.tcpConnections,
          rpcs =
            host.subscribeShellCalls + host.subscribeThreadCalls + host.dispatchCommandCalls + host.visitCommands + host.getOlderSettledCalls +
              host.getTurnItemCalls + host.httpRequests + host.configRpcs,
          streams = host.subscribeShellCalls + host.subscribeThreadCalls,
          acks = host.ackFrames,
          expectedAcks = host.expectedAcks,
          unackedOnInterrupt = host.unackedOnInterrupt,
          ackWindows = host.ackWindows,
          configRpcs = host.configRpcs,
          configTx = host.configTxBytes,
          configRx = host.configRxBytes,
          configDecoded = host.configDecodedBytes,
          flagTx = host.subscribes.sumOf(::flagBytes),
          visits = host.visitCommands,
          expectedVisits = scenario.visits,
          sqlReads = db.readQueries,
          sqlWrites = db.writeOps,
          sqlTxns = db.writeTxns,
          sqlMs = db.totalSqliteNs / 1e6,
          draftReads = db.draftReads,
          draftWrites = db.draftWrites,
          allocMb = (clientAllocatedBytes() - allocBefore - allocExcludeBytes).coerceAtLeast(0L) / (1024.0 * 1024.0),
          note = note,
        )
      println("sync-bench ${profile.title} ${scenario.name} live=%.1fms".format(liveMs))
      verify(scenario, host, metrics)
      return metrics
    }

    suspend fun coldStart(scenario: Scenario, offsetMs: Long = 0, sentinel: String? = null, files: File = dir): BenchClient {
      proxy.awaitNoSockets()
      server.awaitIdle()
      reset()
      val probe = placementProbe()
      val alloc = clientAllocatedBytes()
      val gc0 = gcCount()
      val gct0 = gcTimeMs()
      val cpu0 = processCpuNs()
      val t0 = System.nanoTime()
      val client = factory(files, offsetMs)
      client.start()
      val firstPaint = (System.nanoTime() - t0) / 1e6
      val fpCpu = (processCpuNs() - cpu0) / 1e6
      if (sentinel != null) client.awaitList(sentinel) else client.awaitLive()
      val live = (System.nanoTime() - t0) / 1e6
      val liveCpu = (processCpuNs() - cpu0) / 1e6
      val gcs = gcCount() - gc0
      val gct = gcTimeMs() - gct0
      delay(100)
      results += capture(scenario, firstPaint, live, fpCpu, liveCpu, probe, gcs, gct, alloc, note = WARM_CLASS_NOTE)
      return client
    }

    try {
      factory(dir, 0).use { it.seed(seedPlan) }
      factory(dir, 0).use { settled ->
        settled.start()
        settled.awaitLive()
        settled.lifecycle(BenchLifecycle.Background)
        delay(250)
      }

      coldStart(Scenario("S1_cold_start_noop", visits = 0)).close()
      val aged = Files.createTempDirectory("fast-sync-aged").toFile()
      try {
        dir.copyRecursively(aged, overwrite = true)
        coldStart(Scenario("S1_aged", visits = 0), offsetMs = 13 * 3_600_000L, files = aged).close()
      } finally {
        aged.deleteRecursively()
      }

      server.mutateShell(10, "ColdDelta")
      coldStart(Scenario("S2_cold_start_delta10", visits = 0), sentinel = "ColdDelta").close()

      server.simulateServerRestart()
      server.mutateShell(2, "PostRestart")
      val client = coldStart(Scenario("S3_cold_start_snapshot", visits = 0), sentinel = "PostRestart")
      try {
        suspend fun openTimed(scenario: Scenario, ref: ThreadRef, touchMs: Long?, sentinel: String?) {
          reset()
          val probe = placementProbe()
          val alloc = clientAllocatedBytes()
          if (touchMs != null) {
            val touchStartNs = System.nanoTime()
            client.touchDown(ref)
            preciseWaitNs(touchStartNs + touchMs * 1_000_000L)
          }
          val gc0 = gcCount()
          val gct0 = gcTimeMs()
          val cpu0 = processCpuNs()
          val tap = System.nanoTime()
          client.open(ref)
          val firstPaint = (System.nanoTime() - tap) / 1e6
          val fpCpu = (processCpuNs() - cpu0) / 1e6
          client.awaitThreadLive(ref)
          if (sentinel != null) client.awaitRow(ref, sentinel)
          val live = (System.nanoTime() - tap) / 1e6
          val liveCpu = (processCpuNs() - cpu0) / 1e6
          val gcs = gcCount() - gc0
          val gct = gcTimeMs() - gct0
          delay(100)
          val note = if (touchMs != null) CORE_TAP_NOTE else ""
          results += capture(scenario, firstPaint, live, fpCpu, liveCpu, probe, gcs, gct, alloc, note)
          client.release(ref)
        }

        openTimed(Scenario("S4a_open_heavy_touch80ms", visits = 1, opens = "t-heavy-turn"), ref("t-heavy-turn"), touchMs = 80, sentinel = null)

        val coldDir = Files.createTempDirectory("fast-s4b").toFile()
        try {
          factory(coldDir, 0).use { it.seed(SeedPlan(emptyList(), emptyMap())) }
          factory(coldDir, 0).use { cold ->
            cold.start()
            cold.awaitLive()
            delay(100)
            reset()
            val probe = placementProbe()
            val alloc = clientAllocatedBytes()
            val gc0 = gcCount()
            val gct0 = gcTimeMs()
            val cpu0 = processCpuNs()
            val tap = System.nanoTime()
            cold.open(ref("t-heavy-turn"))
            val firstPaint = (System.nanoTime() - tap) / 1e6
            val fpCpu = (processCpuNs() - cpu0) / 1e6
            cold.awaitThreadLive(ref("t-heavy-turn"))
            val live = (System.nanoTime() - tap) / 1e6
            val liveCpu = (processCpuNs() - cpu0) / 1e6
            val gcs = gcCount() - gc0
            val gct = gcTimeMs() - gct0
            delay(100)
            results += capture(Scenario("S4b_open_heavy_instant", visits = 0, opens = "t-heavy-turn"), firstPaint, live, fpCpu, liveCpu, probe, gcs, gct, alloc)
            cold.release(ref("t-heavy-turn"))
          }
        } finally {
          coldDir.deleteRecursively()
        }

        openTimed(Scenario("S5_open_cached_untouched", visits = 0, opens = "t-untouched"), ref("t-untouched"), touchMs = 40, sentinel = null)

        server.mutateThread("t-stale-small", turns = 3, toolsPerTurn = 2, sentinel = "REPLAY_OK")
        openTimed(Scenario("S6_open_stale_replay", visits = 1, opens = "t-stale-small"), ref("t-stale-small"), touchMs = 40, sentinel = "Completed analysis for REPLAY_OK")

        server.mutateThread("t-stale-large", turns = 25, toolsPerTurn = 5, sentinel = "SNAP_FALLBACK_OK")
        openTimed(Scenario("S7_open_stale_snapshot", visits = 1, opens = "t-stale-large"), ref("t-stale-large"), touchMs = 40, sentinel = "Completed analysis for SNAP_FALLBACK_OK")

        run {
          val long = ref("t-long-3000")
          client.open(long)
          client.awaitThreadLive(long)
          delay(100)
          reset()
          val probe = placementProbe()
          val alloc = clientAllocatedBytes()
          val gc0 = gcCount()
          val gct0 = gcTimeMs()
          val cpu0 = processCpuNs()
          val t0 = System.nanoTime()
          client.loadOlder(long)
          val live = (System.nanoTime() - t0) / 1e6
          val liveCpu = (processCpuNs() - cpu0) / 1e6
          val gcs = gcCount() - gc0
          val gct = gcTimeMs() - gct0
          delay(100)
          results += capture(Scenario("S8_load_older_history", visits = 0, opens = "t-long-3000"), null, live, null, liveCpu, probe, gcs, gct, alloc)
          client.release(long)
        }

        run {
          val short = ref("t-short-tools")
          client.open(short)
          client.awaitThreadLive(short)
          server.awaitIdle()
          client.lifecycle(BenchLifecycle.Background)
          delay(5_400)
          server.mutateThread("t-short-tools", turns = 1, toolsPerTurn = 1, sentinel = "BG_RESUME_OK")
          reset()
          val probe = placementProbe()
          val alloc = clientAllocatedBytes()
          val gc0 = gcCount()
          val gct0 = gcTimeMs()
          val cpu0 = processCpuNs()
          val t0 = System.nanoTime()
          client.lifecycle(BenchLifecycle.Foreground)
          client.awaitThreadLive(short)
          client.awaitRow(short, "Completed analysis for BG_RESUME_OK")
          val live = (System.nanoTime() - t0) / 1e6
          val liveCpu = (processCpuNs() - cpu0) / 1e6
          val gcs = gcCount() - gc0
          val gct = gcTimeMs() - gct0
          delay(100)
          results += capture(Scenario("S9_bg_6s_fg_resume", visits = 1), null, live, null, liveCpu, probe, gcs, gct, alloc, note = "BG_RESUME_OK")
          client.release(short)
        }

        if (profile.streams) {
          results += streamReply(client, server, ref("t-short-tools"), ::reset) { sc, fp, live, fpCpu, liveCpu, probe, gc, gct, alloc, note, exclude ->
            capture(sc, fp, live, fpCpu, liveCpu, probe, gc, gct, alloc, note, exclude)
          }
        }

        run {
          reset()
          val probe = placementProbe()
          val alloc = clientAllocatedBytes()
          val gc0 = gcCount()
          val gct0 = gcTimeMs()
          val cpu0 = processCpuNs()
          val t0 = System.nanoTime()
          for (row in home) {
            client.touchDown(row)
            delay(15)
            client.cancelTouch(row)
          }
          val done = (System.nanoTime() - t0) / 1e6
          val liveCpu = (processCpuNs() - cpu0) / 1e6
          val gcs = gcCount() - gc0
          val gct = gcTimeMs() - gct0
          delay(400)
          server.awaitIdle()
          results += capture(Scenario("S12_home_fling", visits = 0), null, done, null, liveCpu, probe, gcs, gct, alloc, note = "Call 35: 30ms touch-slop warm delay")
        }

        run {
          reset()
          val probe = placementProbe()
          val alloc = clientAllocatedBytes()
          val gc0 = gcCount()
          val gct0 = gcTimeMs()
          val cpu0 = processCpuNs()
          val t0 = System.nanoTime()
          for (row in home.take(5)) {
            client.touchDownImmediate(row)
            delay(40)
            client.cancelTouch(row)
          }
          val done = (System.nanoTime() - t0) / 1e6
          val liveCpu = (processCpuNs() - cpu0) / 1e6
          val gcs = gcCount() - gc0
          val gct = gcTimeMs() - gct0
          delay(400)
          server.awaitIdle()
          results += capture(Scenario("S12_press_cancel_drafts", visits = 0), null, done, null, liveCpu, probe, gcs, gct, alloc, note = "stress: 5 draft rows warmed past 30ms then cancelled")
        }
      } finally {
        client.close()
      }

      proxy.awaitNoSockets()
      server.awaitIdle()
      server.mutateThread("t-approval", turns = 1, toolsPerTurn = 2, sentinel = "TOP_UNREAD_OK", addApproval = true)
      factory(dir, 0).use { fresh ->
        fresh.start()
        fresh.awaitLive()
        delay(600)
        reset()
        val probe = placementProbe()
        val alloc = clientAllocatedBytes()
        val gc0 = gcCount()
        val gct0 = gcTimeMs()
        val cpu0 = processCpuNs()
        val tap = System.nanoTime()
        val approval = ref("t-approval")
        fresh.open(approval)
        val firstPaint = (System.nanoTime() - tap) / 1e6
        val fpCpu = (processCpuNs() - cpu0) / 1e6
        fresh.awaitThreadLive(approval)
        fresh.awaitRow(approval, "for TOP_UNREAD_OK")
        val live = (System.nanoTime() - tap) / 1e6
        val liveCpu = (processCpuNs() - cpu0) / 1e6
        val gcs = gcCount() - gc0
        val gct = gcTimeMs() - gct0
        delay(100)
        results += capture(Scenario("S10_tap_top_after_600ms", visits = 1, opens = "t-approval"), firstPaint, live, fpCpu, liveCpu, probe, gcs, gct, alloc, note = "TOP_UNREAD_OK")
        fresh.release(approval)
      }
    } finally {
      proxy.close()
      server.close()
      dir.deleteRecursively()
    }
    results
  }

  private suspend fun streamReply(
    client: BenchClient,
    server: SeededT3Server,
    ref: ThreadRef,
    reset: () -> Unit,
    capture: (Scenario, Double?, Double, Double?, Double, PlacementProbe, Long, Long, Long, String, Long) -> Metrics,
  ): List<Metrics> = coroutineScope {
    val out = ArrayList<Metrics>(2)
    client.open(ref)
    client.awaitThreadLive(ref)
    delay(100)
    reset()
    val probe = placementProbe()
    val alloc = clientAllocatedBytes()
    val gc0 = gcCount()
    val gct0 = gcTimeMs()
    val cpu0 = processCpuNs()
    val stamps = Channel<Long>(Channel.UNLIMITED)
    val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.published(ref).collect { stamps.send(it) } }
    var serverEmitAlloc = 0L
    val reply = server.StreamedReply(ref.threadId.value, PresentFixtures.richReply)
    val startAlloc0 = currentThreadAllocatedBytes()
    reply.start()
    serverEmitAlloc += (currentThreadAllocatedBytes() - startAlloc0).coerceAtLeast(0L)
    delay(200)
    while (stamps.tryReceive().isSuccess) Unit
    val tokens = reply.tokens
    val latencies = LongArray(tokens)
    var publications = 0
    for (token in 0 until tokens) {
      val emitAlloc0 = currentThreadAllocatedBytes()
      val sent = System.nanoTime()
      check(reply.emitNext())
      serverEmitAlloc += (currentThreadAllocatedBytes() - emitAlloc0).coerceAtLeast(0L)
      val published = withTimeout(5_000) { stamps.receive() }
      latencies[token] = published - sent
      publications++
      if (token < tokens - 1) {
        delay(1)
        while (stamps.tryReceive().isSuccess) publications++
      }
    }
    val liveCpu = (processCpuNs() - cpu0) / 1e6
    val gcs = gcCount() - gc0
    val gct = gcTimeMs() - gct0
    delay(200)
    collector.cancelAndJoin()
    assertEquals(tokens, publications, "S11: $tokens tokens published $publications screen states")
    val sorted = latencies.sorted()
    val p50 = sorted[sorted.size / 2] / 1e6
    val p99 = sorted[(sorted.size * 99) / 100] / 1e6
    val paced =
      capture(
        Scenario(STREAM_GATED, visits = 2),
        null,
        p50,
        null,
        liveCpu,
        probe,
        gcs,
        gct,
        alloc,
        "tokens=$tokens publications=$publications p50=%.3fms p99=%.3fms".format(p50, p99),
        serverEmitAlloc,
      )
    out += paced
    client.release(ref)

    client.open(ref)
    client.awaitThreadLive(ref)
    delay(100)
    reset()
    val freeProbe = placementProbe()
    val freeAlloc = clientAllocatedBytes()
    val freeGc0 = gcCount()
    val freeGct0 = gcTimeMs()
    val freeCpu0 = processCpuNs()
    var freeEmitAlloc = 0L
    val free = server.StreamedReply(ref.threadId.value, PresentFixtures.richReply + "\n\nREPLY_DONE")
    val freeStartAlloc0 = currentThreadAllocatedBytes()
    free.start()
    freeEmitAlloc += (currentThreadAllocatedBytes() - freeStartAlloc0).coerceAtLeast(0L)
    val t0 = System.nanoTime()
    val finished = async { client.awaitRow(ref, "REPLY_DONE") }
    val freeAllAlloc0 = currentThreadAllocatedBytes()
    free.emitAll()
    freeEmitAlloc += (currentThreadAllocatedBytes() - freeAllAlloc0).coerceAtLeast(0L)
    finished.await()
    val total = (System.nanoTime() - t0) / 1e6
    val freeCpu = (processCpuNs() - freeCpu0) / 1e6
    val freeGcs = gcCount() - freeGc0
    val freeGct = gcTimeMs() - freeGct0
    delay(100)
    out += capture(Scenario("S11_stream_20kb_free", visits = null), null, total, null, freeCpu, freeProbe, freeGcs, freeGct, freeAlloc, "report only", freeEmitAlloc)
    client.release(ref)
    out
  }

  private fun settledAcks(server: SeededT3Server): ServerStats {
    val deadline = System.nanoTime() + ACK_SETTLE_NS
    var host = server.stats()
    while (host.ackFrames < host.expectedAcks && System.nanoTime() < deadline) {
      Thread.sleep(5)
      host = server.stats()
    }
    return host
  }

  private fun verify(scenario: Scenario, host: ServerStats, metrics: Metrics) {
    if (scenario.opens != null) {
      val others = host.subscribes.filter { it.stream == "thread" && it.thread != scenario.opens }.map { it.thread }
      assertTrue(others.isEmpty(), "${scenario.name}: thread streams other than ${scenario.opens} were counted: $others")
    }
    for (record in host.subscribes) {
      val expected = askedFlags(record.stream)
      assertEquals(expected, record.flags, "${scenario.name}: asked ${record.flags} on ${record.stream}")
      val partial = OptIn.entries.filter { it.support == OptInSupport.Partial && it.stream.name.lowercase() == record.stream }.map { it.wireKey }
      assertTrue(record.flags.none { it in partial }, "${scenario.name}: a partial form was asked: ${record.flags}")
      if (scenario.name in NO_OP_SCENARIOS) assertTrue(record.markerOnly, "${scenario.name}: a no-op ${record.stream} resume got more than its completion marker: ${record.payload}")
      val form = record.snapshotForm ?: continue
      assertTrue(record.flags.containsAll(form), "${scenario.name}: delivered $form for ${record.flags}")
      val missing = record.flags.filter { it in ALWAYS_DELIVERED_FORMS && it !in form }
      assertTrue(missing.isEmpty(), "${scenario.name}: ${record.stream} snapshot asked $missing and was sent without them")
      deliveredForms += form
    }
    if (scenario.name == "S9_bg_6s_fg_resume") assertTrue(host.pingFrames > 0 || host.subscribeThreadCalls > 0, "S9: nothing after the foreground proved the socket live: no ping and no subscribe")
    if (scenario.name == "S12_home_fling") {
      assertEquals(0L, metrics.draftWrites, "S12: a fling wrote drafts")
      assertEquals(0L, metrics.streams, "S12: 15ms cancelled presses opened ${metrics.streams} streams (violates Call 35 30ms warm delay)")
      assertEquals(0L, metrics.draftReads, "S12: 15ms cancelled presses read ${metrics.draftReads} drafts (violates Call 35 30ms warm delay)")
    }
    if (scenario.name == "S12_press_cancel_drafts") {
      assertEquals(0L, metrics.draftWrites, "S12 stress: cancelled presses wrote drafts")
      assertTrue(metrics.draftReads >= 5L, "S12 stress: expected >= 5 draft reads, got ${metrics.draftReads}")
    }
    assertEquals(host.wsUpgrades, host.configRpcs, "${scenario.name}: one config per socket")
    assertEquals(host.expectedAcks, host.ackFrames, "${scenario.name}: acks for ${host.chunkFrames} chunks at windows ${host.ackWindows}: ${host.ackGaps}")
    if (scenario.visits != null) assertEquals(scenario.visits.toLong(), metrics.visits, "${scenario.name}: visits")
    SQL_WRITES[scenario.name]?.let { assertTrue(metrics.sqlWrites in it, "${scenario.name}: ${metrics.sqlWrites} SQL writes, budget $it") }
  }

  private val deliveredForms = HashSet<String>()

  private fun verifyEveryFormDelivered() {
    val detectable = setOf("compactShell", "compactIds", "acceptCompactIds", "acceptCompactTurnItems", "acceptDedupedBodies")
    val asked = askedFlags("shell") + askedFlags("thread")
    val never = asked.filter { it in detectable && it !in deliveredForms }
    assertTrue(never.isEmpty(), "the client asked $never on every snapshot of the suite and never got them")
  }

  private fun askedFlags(stream: String): Set<String> =
    OptIn.entries.filter { it.stream.name.lowercase() == stream && it.support != OptInSupport.Partial }.mapTo(LinkedHashSet()) { it.wireKey }

  private fun flagBytes(record: SubscribeRecord): Long {
    val baseline = if (record.stream == "shell") BASELINE_SHELL_FLAGS else BASELINE_THREAD_FLAGS
    return record.flags.filter { it !in baseline }.sumOf { flag -> ",\"$flag\":true".length.toLong() }.also {
      for (flag in record.flags) if (flag !in baseline) check(record.payload.contains("\"$flag\":true"))
    }
  }

  private fun table(profile: Profile, rows: List<Metrics>): String = buildString {
    appendLine("### ${profile.title}")
    appendLine("Method: warm class loading (JVM warmed before round 1; unit 8 phone run measures process-cold); S4a/S5-S7 are core-only tap latency with Call 35 30ms touch-slop warm delay.")
    appendLine("| Scenario | FirstPaint | FP CPU | Live | Live CPU | Probe us | GC | RX | TX | TX+RX | Decoded | TCP | RPCs | Streams | Acks | SQL R/W/Txn | SQL ms | Alloc MB | Visits |")
    appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for (r in rows) {
      val fp = r.firstPaintMs?.let { "%.1f ms".format(it) } ?: "-"
      val fpCpu = r.fpCpuMs?.let { "%.1f ms".format(it) } ?: "-"
      val visits = r.visits.toString() + (r.expectedVisits?.let { " (expect $it)" } ?: "")
      appendLine(
        "| ${r.name} | $fp | $fpCpu | ${"%.1f ms".format(r.liveMs)} | ${"%.1f ms".format(r.liveCpuMs)} | ${"%.0f".format(r.probeUs)}(${"%.2fx".format(r.probeSpread)}) | ${r.gcCount}(${r.gcMs}ms) | ${r.rx} | ${r.tx} | ${r.rx + r.tx} | ${r.decoded} | ${r.tcp} | ${r.rpcs} | ${r.streams} | ${r.acks} | ${r.sqlReads}/${r.sqlWrites}/${r.sqlTxns} | ${"%.1f".format(r.sqlMs)} | ${"%.2f".format(r.allocMb)} | $visits |"
      )
    }
    appendLine()
    for (r in rows) {
      appendLine(
        "allowance ${r.name}: config rpcs=${r.configRpcs} tx=${r.configTx} rx=${r.configRx} decoded=${r.configDecoded}; acks=${r.acks} expected=${r.expectedAcks} windows=${r.ackWindows.distinct()} in flight at interrupt or close=${r.unackedOnInterrupt}; drafts r/w=${r.draftReads}/${r.draftWrites}" +
          if (r.note.isEmpty()) "" else "; ${r.note}"
      )
    }
    appendLine()
    for (r in rows) if (r.flagTx > 0) appendLine("flags ${r.name}: tx=${r.flagTx}, subtracted only on resume scenarios (S1, S5, S6, S10; calls 31 and 33)")
    for (r in rows) if (r.name in DECODED_BYTE_GATE) appendLine("bytes ${r.name}: decoded ${r.decoded} + frame headers ${r.rxFrameHeaders} + tx ${r.tx} = ${r.decoded + r.rxFrameHeaders + r.tx} gated; wire ${r.rx + r.tx} printed only")
    appendLine()
    for (r in rows) {
      appendLine(
        listOf(
          "raw", "New", profile.network.name + if (profile.hostLatency) "+host" else "", r.name, r.firstPaintMs ?: "", r.liveMs, r.rx, r.tx, r.decoded, r.tcp, r.rpcs, r.streams,
          r.acks, r.configRpcs, r.configTx, r.configRx, r.flagTx, r.visits, r.sqlReads, r.sqlWrites, r.sqlTxns, r.sqlMs, r.draftReads, r.draftWrites, r.allocMb, r.configDecoded,
          r.rxFrameHeaders, r.fpCpuMs ?: "", r.liveCpuMs, r.probeUs, r.gcCount, r.gcMs, r.probeSpread,
        ).joinToString("\t")
      )
    }
    appendLine()
  }

  private companion object {
    const val WARMUP_COLD_STARTS = 8
    const val ACK_SETTLE_NS = 3_000_000_000L
    const val SPIN_TAIL_NS = 1_500_000L

    fun preciseWaitNs(deadlineNs: Long) {
      while (true) {
        val rem = deadlineNs - System.nanoTime()
        if (rem <= 0L) return
        if (rem > SPIN_TAIL_NS) LockSupport.parkNanos(rem - SPIN_TAIL_NS)
        else Thread.onSpinWait()
      }
    }
    val NON_CLIENT_THREAD_PREFIXES =
      listOf(
        "seeded-t3-",
        "shaping-proxy-",
        "proxy-read-",
        "proxy-write-",
        "bench-probe-",
        "GC ",
        "G1 ",
        "C1 ",
        "C2 ",
        "Compiler",
        "Reference Handler",
        "Finalizer",
        "Signal Dispatcher",
        "Notification Thread",
        "Common-Cleaner",
        "Service Thread",
        "Monitor Deflation",
        "Attach Listener",
        "Sweeper",
        "VM ",
      )
    val BASELINE_SHELL_FLAGS = setOf("requestCompletionMarker", "acceptShellDeltas")
    val BASELINE_THREAD_FLAGS = setOf("requestCompletionMarker", "acceptBoundedSnapshot", "acceptPrunedOffWindowMessages", "acceptTextDeltas")
    const val WARM_CLASS_NOTE = "warm class loading (JVM warmed; unit 8 phone run is process-cold)"
    const val CORE_TAP_NOTE = "core-only tap latency (Call 35: 30ms warm delay)"
    const val STREAM_GATED = "S11_stream_20kb"
    val NO_OP_SCENARIOS = setOf("S1_cold_start_noop", "S5_open_cached_untouched")
    val DECODED_BYTE_GATE = setOf("S6_open_stale_replay")
    val ALWAYS_DELIVERED_FORMS = setOf("compactShell", "compactIds", "acceptCompactIds")
    val SQL_WRITES =
      mapOf(
        "S1_cold_start_noop" to 0L..0L,
        "S1_aged" to 0L..0L,
        "S2_cold_start_delta10" to 1L..1L,
        "S3_cold_start_snapshot" to 1L..1L,
        "S5_open_cached_untouched" to 0L..1L,
        "S10_tap_top_after_600ms" to 0L..1L,
        "S6_open_stale_replay" to 0L..5L,
        "S7_open_stale_snapshot" to 0L..5L,
        "S9_bg_6s_fg_resume" to 0L..5L,
        "S4a_open_heavy_touch80ms" to 0L..5L,
        "S4b_open_heavy_instant" to 0L..5L,
        "S8_load_older_history" to 0L..5L,
        STREAM_GATED to 0L..0L,
      )
  }
}
