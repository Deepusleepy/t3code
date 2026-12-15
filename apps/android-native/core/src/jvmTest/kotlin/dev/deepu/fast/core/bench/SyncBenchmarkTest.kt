package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.DefaultFastClient
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.PairResult
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.InMemoryCredentialStore
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.sync.Backoff
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SyncBenchmarkTest {
  private data class ScenarioMetrics(
    val name: String,
    val firstPaintMs: Double?,
    val liveMs: Double,
    val wireRxBytes: Long,
    val wireTxBytes: Long,
    val decodedBytes: Long,
    val tcpConns: Long,
    val rpcs: Long,
    val acks: Long,
    val sqlReads: Long,
    val sqlWrites: Long,
    val sqlTxns: Long,
    val sqlMs: Double,
    val allocMb: Double,
  )

  private val threadMxBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean

  private fun totalAllocatedBytes(): Long {
    val bean = threadMxBean ?: return 0L
    if (!bean.isThreadAllocatedMemorySupported) return 0L
    val ids = bean.allThreadIds
    var sum = 0L
    for (b in bean.getThreadAllocatedBytes(ids)) if (b > 0) sum += b
    return sum
  }

  private suspend fun <T> StateFlow<T>.await(what: String, timeoutMs: Long = 15_000, predicate: (T) -> Boolean): T =
    try {
      withTimeout(timeoutMs) { first(predicate) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
      throw AssertionError("Timed out waiting for $what; last=$value", e)
    }

  private fun runSuite(profile: NetworkProfile, simulateHostLatency: Boolean): List<ScenarioMetrics> = runBlocking {
    val server = SeededT3Server(simulateHostLatency = simulateHostLatency)
    val proxy = TcpShapingProxy(server.port, profile)
    val dir = Files.createTempDirectory("fast-sync-bench").toFile()
    val dbPath = File(dir, "bench.db").absolutePath
    val sqlite = CountingSQLiteDriver(BundledSQLiteDriver())
    val credentials = InMemoryCredentialStore()
    val envId = EnvironmentId(server.environmentId)
    fun ref(id: String) = ThreadRef(envId, ThreadId(id))

    val results = ArrayList<ScenarioMetrics>()

    fun newClient(scope: CoroutineScope, transport: OkHttpTransport): DefaultFastClient =
      DefaultFastClient(
        openDatabase = { Database.open(sqlite, dbPath) },
        credentials = credentials,
        http = transport,
        sockets = transport,
        deriver = DefaultFeedDeriver(),
        scope = scope,
        monotonicMs = { System.nanoTime() / 1_000_000L },
        wallClockMs = System::currentTimeMillis,
        liveness = Liveness(idleBeforePingMs = 30_000, pingEveryMs = 30_000, inboundTimeoutMs = 60_000),
        backoff = Backoff(initialMs = 50, maxMs = 500),
      )

    fun resetAll() {
      proxy.resetStats()
      server.resetStats()
      sqlite.reset()
    }

    fun capture(name: String, firstPaintMs: Double?, liveMs: Double, allocBefore: Long): ScenarioMetrics {
      val ws = proxy.stats()
      val ss = server.stats()
      val db = sqlite.stats()
      val allocAfter = totalAllocatedBytes()
      return ScenarioMetrics(
        name = name,
        firstPaintMs = firstPaintMs,
        liveMs = liveMs,
        wireRxBytes = ws.rxWireBytes,
        wireTxBytes = ws.txWireBytes,
        decodedBytes = ss.rawDecodedWsTxBytes + ss.rawDecodedHttpTxBytes,
        tcpConns = ws.tcpConnections,
        rpcs = ss.subscribeShellCalls + ss.subscribeThreadCalls + ss.dispatchCommandCalls + ss.getOlderSettledCalls + ss.getTurnItemCalls + ss.httpRequests,
        acks = ss.ackFrames,
        sqlReads = db.readQueries,
        sqlWrites = db.writeOps,
        sqlTxns = db.writeTxns,
        sqlMs = db.totalSqliteNs / 1e6,
        allocMb = ((allocAfter - allocBefore).coerceAtLeast(0L)) / (1024.0 * 1024.0),
      )
    }

    try {
      // --- Seed warm local DB by pairing + caching threads once ---
      run {
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OkHttpTransport()
        val client = newClient(seedScope, transport)
        client.start()
        val paired = client.pair("http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE")
        assertIs<PairResult.Paired>(paired)
        client.threadList.await("seed list live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
        // Cache t-untouched, t-stale-small, t-stale-large, t-approval
        for (tid in listOf("t-untouched", "t-stale-small", "t-stale-large", "t-approval")) {
          val s = client.openThread(ref(tid))
          s.state.await("seed $tid live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
          s.close()
        }
        client.onBackground()
        delay(250)
        seedScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        transport.client.dispatcher.executorService.shutdown()
        transport.client.connectionPool.evictAll()
      }

      // --- S1: Cold start with warm cache, 0 server changes (noop) ---
      run {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OkHttpTransport()
        resetAll()
        val alloc0 = totalAllocatedBytes()
        val t0 = System.nanoTime()
        val client = newClient(scope, transport)
        client.start()
        client.threadList.await("S1 first paint") { it.rows.isNotEmpty() }
        val fpMs = (System.nanoTime() - t0) / 1e6
        client.threadList.await("S1 live") { it.sync == SyncState.Live }
        val liveMs = (System.nanoTime() - t0) / 1e6
        delay(100)
        results += capture("S1_cold_start_noop", fpMs, liveMs, alloc0)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        transport.client.dispatcher.executorService.shutdown()
        transport.client.connectionPool.evictAll()
      }

      // --- S2: Cold start with 10 shell deltas ---
      run {
        server.mutateShell(10, "ColdDelta")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OkHttpTransport()
        resetAll()
        val alloc0 = totalAllocatedBytes()
        val t0 = System.nanoTime()
        val client = newClient(scope, transport)
        client.start()
        client.threadList.await("S2 first paint") { it.rows.isNotEmpty() }
        val fpMs = (System.nanoTime() - t0) / 1e6
        val live = client.threadList.await("S2 live") { it.sync == SyncState.Live && it.rows.any { r -> r.title.startsWith("ColdDelta") } }
        val liveMs = (System.nanoTime() - t0) / 1e6
        assertTrue(live.rows.any { it.title.startsWith("ColdDelta") })
        delay(100)
        results += capture("S2_cold_start_delta10", fpMs, liveMs, alloc0)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        transport.client.dispatcher.executorService.shutdown()
        transport.client.connectionPool.evictAll()
      }

      // --- S3: Cold start after server restart (forces full shell snapshot!) ---
      run {
        server.simulateServerRestart()
        server.mutateShell(2, "PostRestart")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OkHttpTransport()
        resetAll()
        val alloc0 = totalAllocatedBytes()
        val t0 = System.nanoTime()
        val client = newClient(scope, transport)
        client.start()
        client.threadList.await("S3 first paint") { it.rows.isNotEmpty() }
        val fpMs = (System.nanoTime() - t0) / 1e6
        val live = client.threadList.await("S3 live") { it.sync == SyncState.Live && it.rows.any { r -> r.title.startsWith("PostRestart") } }
        val liveMs = (System.nanoTime() - t0) / 1e6
        assertTrue(live.rows.isNotEmpty())
        delay(150)
        results += capture("S3_cold_start_snapshot", fpMs, liveMs, alloc0)

        // Keep this live client open for S4..S11!

        // --- S4a: Open uncached heavy thread WITH 80ms touch-down prefetch ---
        run {
          resetAll()
          val a0 = totalAllocatedBytes()
          client.prefetch(ref("t-heavy-turn"))
          delay(80)
          val tapAt = System.nanoTime()
          val session = client.openThread(ref("t-heavy-turn"))
          val st = session.state.await("S4a heavy live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
          val lMs = (System.nanoTime() - tapAt) / 1e6
          assertTrue(st.rows.any { it is AssistantMessageRow })
          delay(100)
          results += capture("S4a_open_heavy_touch80ms", null, lMs, a0)
          session.close()
        }

        // --- S4b: Open uncached heavy thread directly (0ms touch-down, e.g. deep link) ---
        run {
          // Use a fresh client with empty DB for t-heavy-turn so it's truly uncached
          val coldScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
          val coldTransport = OkHttpTransport()
          val coldDir = Files.createTempDirectory("fast-s4b").toFile()
          val coldDbPath = File(coldDir, "s4b.db").absolutePath
          val coldClient =
            DefaultFastClient(
              openDatabase = { Database.open(sqlite, coldDbPath) },
              credentials = credentials,
              http = coldTransport,
              sockets = coldTransport,
              deriver = DefaultFeedDeriver(),
              scope = coldScope,
              monotonicMs = { System.nanoTime() / 1_000_000L },
              wallClockMs = System::currentTimeMillis,
              liveness = Liveness(idleBeforePingMs = 30_000, pingEveryMs = 30_000, inboundTimeoutMs = 60_000),
              backoff = Backoff(initialMs = 50, maxMs = 500),
            )
          coldClient.start()
          assertIs<PairResult.Paired>(coldClient.pair("http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE"))
          coldClient.threadList.await("S4b list live") { it.sync == SyncState.Live }
          delay(100)
          resetAll()
          val a0 = totalAllocatedBytes()
          val tapAt = System.nanoTime()
          val session = coldClient.openThread(ref("t-heavy-turn"))
          val st = session.state.await("S4b heavy live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
          val lMs = (System.nanoTime() - tapAt) / 1e6
          assertTrue(st.rows.any { it is AssistantMessageRow })
          delay(100)
          results += capture("S4b_open_heavy_instant", null, lMs, a0)
          session.close()
          coldScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
          coldTransport.client.dispatcher.executorService.shutdown()
          coldTransport.client.connectionPool.evictAll()
          coldDir.deleteRecursively()
        }

        // --- S5: Reopen cached untouched thread (0 server events) ---
        run {
          resetAll()
          val a0 = totalAllocatedBytes()
          client.prefetch(ref("t-untouched"))
          delay(40)
          val tapAt = System.nanoTime()
          val session = client.openThread(ref("t-untouched"))
          session.state.await("S5 cached") { it.rows.isNotEmpty() }
          val fp = (System.nanoTime() - tapAt) / 1e6
          session.state.await("S5 live") { it.sync == SyncState.Live }
          val lMs = (System.nanoTime() - tapAt) / 1e6
          delay(100)
          results += capture("S5_open_cached_untouched", fp, lMs, a0)
          session.close()
        }

        // --- S6: Reopen stale cached thread (+3 turns = 18 events -> replay) ---
        run {
          server.mutateThread("t-stale-small", turns = 3, toolsPerTurn = 2, sentinel = "REPLAY_OK")
          resetAll()
          val a0 = totalAllocatedBytes()
          client.prefetch(ref("t-stale-small"))
          delay(40)
          val tapAt = System.nanoTime()
          val session = client.openThread(ref("t-stale-small"))
          session.state.await("S6 cached") { it.rows.isNotEmpty() }
          val fp = (System.nanoTime() - tapAt) / 1e6
          session.state.await("S6 live") { st ->
            st.sync == SyncState.Live && st.rows.any { it is AssistantMessageRow && it.blocks.toString().contains("REPLAY_OK") }
          }
          val lMs = (System.nanoTime() - tapAt) / 1e6
          delay(100)
          results += capture("S6_open_stale_replay", fp, lMs, a0)
          session.close()
        }

        // --- S7: Reopen stale cached thread (>128 events -> server sends snapshot!) ---
        run {
          server.mutateThread("t-stale-large", turns = 25, toolsPerTurn = 5, sentinel = "SNAP_FALLBACK_OK")
          resetAll()
          val a0 = totalAllocatedBytes()
          client.prefetch(ref("t-stale-large"))
          delay(40)
          val tapAt = System.nanoTime()
          val session = client.openThread(ref("t-stale-large"))
          session.state.await("S7 cached") { it.rows.isNotEmpty() }
          val fp = (System.nanoTime() - tapAt) / 1e6
          session.state.await("S7 live") { st ->
            st.sync == SyncState.Live && st.rows.any { it is AssistantMessageRow && it.blocks.toString().contains("SNAP_FALLBACK_OK") }
          }
          val lMs = (System.nanoTime() - tapAt) / 1e6
          delay(100)
          results += capture("S7_open_stale_snapshot", fp, lMs, a0)
          session.close()
        }

        // --- S8: Load older history page on t-long-3000 ---
        run {
          val session = client.openThread(ref("t-long-3000"))
          val initial = session.state.await("S8 initial live") { it.sync == SyncState.Live && it.history == HistoryState.HasOlder }
          delay(100)
          resetAll()
          val a0 = totalAllocatedBytes()
          val tStart = System.nanoTime()
          session.loadOlder()
          val after = session.state.await("S8 older loaded") { it.rows.size > initial.rows.size && it.history != HistoryState.LoadingOlder }
          val lMs = (System.nanoTime() - tStart) / 1e6
          assertTrue(after.rows.size > initial.rows.size)
          delay(100)
          results += capture("S8_load_older_history", null, lMs, a0)
          session.close()
        }

        // --- S9: Background 6s (>5s current grace) then Foreground resume ---
        run {
          val session = client.openThread(ref("t-short-tools"))
          session.state.await("S9 short live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
          client.onBackground()
          delay(5_400)
          server.mutateThread("t-short-tools", turns = 1, toolsPerTurn = 1, sentinel = "BG_RESUME_OK")
          resetAll()
          val a0 = totalAllocatedBytes()
          val fgAt = System.nanoTime()
          client.onForeground()
          session.state.await("S9 fg live") { st ->
            st.sync == SyncState.Live && st.rows.any { it is AssistantMessageRow && it.blocks.toString().contains("BG_RESUME_OK") }
          }
          val lMs = (System.nanoTime() - fgAt) / 1e6
          delay(100)
          results += capture("S9_bg_6s_fg_resume", null, lMs, a0)
          session.close()
        }

        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        transport.client.dispatcher.executorService.shutdown()
        transport.client.connectionPool.evictAll()
      }

      // --- S10: Cold launch -> wait 600ms scanning Home -> tap top unread thread (t-approval) ---
      run {
        server.mutateThread("t-approval", turns = 1, toolsPerTurn = 2, sentinel = "TOP_UNREAD_OK", addApproval = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OkHttpTransport()
        val client = newClient(scope, transport)
        client.start()
        client.threadList.await("S10 shell live") { it.sync == SyncState.Live }
        delay(600)
        resetAll()
        val a0 = totalAllocatedBytes()
        val tapAt = System.nanoTime()
        val session = client.openThread(ref("t-approval"))
        session.state.await("S10 cached") { it.rows.isNotEmpty() }
        val fp = (System.nanoTime() - tapAt) / 1e6
        session.state.await("S10 live") { st ->
          st.sync == SyncState.Live && st.pending.isNotEmpty()
        }
        val lMs = (System.nanoTime() - tapAt) / 1e6
        delay(100)
        results += capture("S10_tap_top_after_600ms", fp, lMs, a0)
        session.close()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        transport.client.dispatcher.executorService.shutdown()
        transport.client.connectionPool.evictAll()
      }
    } finally {
      proxy.close()
      server.close()
      dir.deleteRecursively()
    }
    return@runBlocking results
  }

  private fun formatTable(title: String, rows: List<ScenarioMetrics>): String = buildString {
    appendLine("### $title")
    appendLine("| Scenario | FirstPaint | Live | Wire RX | Wire TX | Decoded | TCP | RPCs | Acks | SQL R/W/Txn | SQL ms | Alloc MB |")
    appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for (r in rows) {
      val fp = r.firstPaintMs?.let { "%.1f ms".format(it) } ?: "-"
      appendLine(
        "| ${r.name} | $fp | ${"%.1f ms".format(r.liveMs)} | ${fmtBytes(r.wireRxBytes)} | ${fmtBytes(r.wireTxBytes)} | ${fmtBytes(r.decodedBytes)} | ${r.tcpConns} | ${r.rpcs} | ${r.acks} | ${r.sqlReads}/${r.sqlWrites}/${r.sqlTxns} | ${"%.1f".format(r.sqlMs)} | ${"%.2f".format(r.allocMb)} |"
      )
    }
    appendLine()
  }

  private fun fmtBytes(b: Long): String =
    when {
      b >= 1_048_576 -> "%.2f MiB".format(b / 1_048_576.0)
      b >= 1_024 -> "%.1f KiB".format(b / 1_024.0)
      else -> "$b B"
    }

  @Test
  fun measureSyncEndToEnd() {
    val report = StringBuilder()
    val wifiPure = runSuite(NetworkProfile.WifiLan, simulateHostLatency = false)
    val wifiHost = runSuite(NetworkProfile.WifiLan, simulateHostLatency = true)
    val wanHost = runSuite(NetworkProfile.WanRelay, simulateHostLatency = true)
    report.append(formatTable("Wi-Fi LAN (12ms RTT, 80/40 Mbps) — Pure Wire + Client", wifiPure))
    report.append(formatTable("Wi-Fi LAN (12ms RTT, 80/40 Mbps) — With Calibrated Real-Host DB Latency", wifiHost))
    report.append(formatTable("WAN Relay (70ms RTT, 20/8 Mbps) — With Calibrated Real-Host DB Latency", wanHost))
    val out = File("build/perf/sync-bench.txt")
    out.parentFile.mkdirs()
    out.writeText(report.toString())
    println(report)
  }
}
