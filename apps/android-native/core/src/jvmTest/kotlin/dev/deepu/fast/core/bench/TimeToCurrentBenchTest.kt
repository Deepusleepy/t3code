package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.runtime.NetworkEvent
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * How long until the screen shows what the host has now, for each way back to it. The clock starts at
 * the return, tap or host event and stops at the first published screen that is both labelled current
 * and holds everything the host had at that moment. The stopped screen is then compared row by row with
 * what a client that never stored anything gets, and any difference fails the case whatever its time.
 * Run with `:core:hostBench -PbenchRounds=n --tests '*TimeToCurrentBenchTest'`, and with `-PbenchSlow=true` for a network of 128 kbit/s.
 */
class TimeToCurrentBenchTest {
  /** What the host did while the client was away: medians of 26.8 h of a real host's events. */
  private class Missed(val turns: Int, val toolsPerTurn: Int, val threads: Int)

  private class Returned(val threadMs: Double, val listMs: Double, val calledCurrentWhileBehindMs: Double)

  private inner class Host(profile: NetworkProfile, id: String, answerDelayed: Boolean = false) : AutoCloseable {
    val server = SeededT3Server(simulateHostLatency = true, environmentId = id)
    val proxy = TcpShapingProxy(server.port, if (answerDelayed) profile.copy(name = "slow-host", oneWayDelayMs = SLOW_ONE_WAY_MS) else profile)
    val env = EnvironmentId(id)
    val thread = ThreadRef(env, ThreadId("t-stale-large"))
    val pairUrl = "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE"
    private var told = 0

    fun work(missed: Missed): String {
      val sentinel = "$${++told}$"
      server.mutateThread(thread.threadId.value, missed.turns, missed.toolsPerTurn, sentinel)
      server.mutateShell(missed.threads, sentinel)
      return sentinel
    }

    override fun close() {
      proxy.close()
      server.close()
    }
  }

  private class SuiteOutcome(
    val results: LinkedHashMap<Pair<String, String>, MutableList<Returned>> = LinkedHashMap(),
    val failures: ArrayList<String> = ArrayList(),
  )

  private val results = LinkedHashMap<Pair<String, String>, MutableList<Returned>>()
  private val failures = ArrayList<String>()

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun measureTimeToCurrent() {
    val rounds = System.getProperty("fast.benchRounds")?.toIntOrNull() ?: 1
    val parallel = System.getProperty("fast.benchParallel") == "true"
    val networks = if (System.getProperty("fast.benchSlow") == "true") listOf(NetworkProfile.Slow) else listOf(NetworkProfile.WifiLan, NetworkProfile.WanRelay)
    val warmup = runBlocking { suite(NetworkProfile.WifiLan, record = false) }
    failures += warmup.failures
    val outcomes =
      if (parallel && networks.size > 1) {
        val pool = Dispatchers.Default.limitedParallelism(2)
        List(rounds) {
          runBlocking {
            networks.map { profile -> async(pool) { suite(profile, record = true) } }.awaitAll()
          }
        }.flatten()
      } else {
        List(rounds) { networks.map { profile -> runBlocking { suite(profile, record = true) } } }.flatten()
      }
    for (outcome in outcomes) {
      for ((key, runs) in outcome.results) results.getOrPut(key, ::ArrayList) += runs
      failures += outcome.failures
    }
    val report = report(rounds)
    File("build/bench").apply { mkdirs() }.resolve("time-to-current.txt").writeText(report)
    println(report)
    assertTrue(failures.isEmpty(), failures.joinToString("\n"))
  }

  private suspend fun suite(profile: NetworkProfile, record: Boolean): SuiteOutcome {
    val outcome = SuiteOutcome()
    val dir = Files.createTempDirectory("fast-ttc").toFile()
    val vault = MemoryVault()
    val bounds = EngineBounds(backgroundGraceMs = GRACE_MS)
    Host(profile, "env-bench-1").use { host ->
      fun client(bounds: EngineBounds) = BenchClient(BundledSQLiteDriver(), dir, vault, host.pairUrl, 0, bounds)
      suspend fun case(name: String, client: BenchClient, away: suspend () -> String) {
        val sentinel = away()
        val returned = returnTo(client, host, sentinel, name, outcome.failures) { client.lifecycle(BenchLifecycle.Foreground) }
        if (record) outcome.results.getOrPut(profile.name to name, ::ArrayList) += returned
      }
      try {
        client(bounds).use { it.seed(SeedPlan(listOf(host.thread), emptyMap())) }
        client(EngineBounds()).use { held ->
          held.start()
          held.open(host.thread)
          held.awaitThreadLive(host.thread)
          held.awaitLive()
          case("back after 9 s, socket alive", held) {
            held.lifecycle(BenchLifecycle.Background)
            held.skip(9_000)
            host.work(SECONDS_10)
          }
          case("back after 9 s, socket dead", held) {
            held.lifecycle(BenchLifecycle.Background)
            host.proxy.silenceOpenConnections()
            held.skip(9_000)
            host.work(SECONDS_10)
          }
          inFront("network changed", held, host, profile, record, outcome) {
            host.proxy.silenceOpenConnections()
            val sentinel = host.work(SECONDS_10)
            sentinel to { held.network(NetworkEvent.Available) }
          }
          inFront("host restarted, 8 s down", held, host, profile, record, outcome) {
            host.proxy.refusing = true
            host.proxy.dropAll()
            val sentinel = host.work(SECONDS_10)
            delay(8_000)
            sentinel to { host.proxy.refusing = false }
          }
        }
        client(bounds).use { away ->
          away.start()
          away.open(host.thread)
          away.awaitThreadLive(host.thread)
          away.awaitLive()
          suspend fun left(ms: Long, missed: Missed): String {
            away.lifecycle(BenchLifecycle.Background)
            away.awaitLink(host.env, online = false)
            if (ms >= POOLED_CONNECTION_MS) host.proxy.dropAll()
            away.skip(ms)
            return host.work(missed)
          }
          case("back after 1 min", away) { left(60_000, MINUTE_1) }
          case("back after 1 min, cursor pruned", away) { left(60_000, MINUTE_1).also { host.server.forgetEvents(host.thread.threadId.value) } }
          case("back after 5 min", away) { left(300_000, MINUTES_5) }
          case("back after 1 h", away) { left(3_600_000, HOUR_1) }
          pushes(away, host, profile, record, outcome)
        }
        val overnight = host.work(DAY_1)
        BenchClient(BundledSQLiteDriver(), dir, vault, host.pairUrl, DAY_MS).use { morning ->
          host.proxy.dropAll()
          val returned =
            returnTo(morning, host, overnight, "opened after a day", outcome.failures) {
              morning.start()
              morning.open(host.thread)
            }
          if (record) outcome.results.getOrPut(profile.name to "opened after a day", ::ArrayList) += returned
        }
        Host(profile, "env-slow", answerDelayed = true).use { slow ->
          client(bounds).use { both ->
            both.start()
            both.pair(slow.pairUrl)
            both.awaitLink(slow.env, online = true)
            both.awaitListOf(slow.env, "first list") { it.isNotEmpty() }
            both.open(host.thread)
            both.awaitThreadLive(host.thread)
            both.lifecycle(BenchLifecycle.Background)
            both.awaitLink(host.env, online = false)
            both.awaitLink(slow.env, online = false)
            both.skip(60_000)
            case("back after 1 min, another host slow", both) { host.work(MINUTE_1) }
          }
        }
      } finally {
        dir.deleteRecursively()
      }
    }
    return outcome
  }

  private suspend fun inFront(name: String, client: BenchClient, host: Host, profile: NetworkProfile, record: Boolean, outcome: SuiteOutcome, happen: suspend () -> Pair<String, () -> Unit>) {
    val (sentinel, start) = happen()
    val returned = returnTo(client, host, sentinel, name, outcome.failures) { start() }
    if (record) outcome.results.getOrPut(profile.name to name, ::ArrayList) += returned
  }

  private suspend fun returnTo(client: BenchClient, host: Host, sentinel: String, name: String, failures: MutableList<String>, start: suspend () -> Unit): Returned = coroutineScope {
    val shown = "Completed analysis for $sentinel."
    val holds = { model: ThreadModel -> model.rows.any { it is AssistantMessageRow && shown in it.text.toString() } }
    val from = System.nanoTime()
    val claims = StaleClaims(from)
    fun watch() =
      client.shownModels(host.thread)?.let { models ->
        launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { models.collect { claims.shows(System.nanoTime(), it.status == ThreadStatus.Current && !holds(it)) } }
      }
    val standing = watch()
    start()
    val watching = standing ?: watch()
    val list = async { client.awaitListOf(host.env, "$name $sentinel") { rows -> rows.any { it.title?.startsWith(sentinel) == true } } to elapsedMs(from) }
    val thread = client.awaitThread(host.thread, "$name $sentinel") { it.status == ThreadStatus.Current && holds(it) }
    val threadMs = elapsedMs(from)
    val (rows, listMs) = list.await()
    delay(SETTLE_MS)
    watching?.cancelAndJoin()
    compareWithFresh(client.awaitThread(host.thread, "settled") { it.status == ThreadStatus.Current }, thread, rows, host, name, failures)
    Returned(threadMs, listMs, claims.totalMs(System.nanoTime()))
  }

  private suspend fun compareWithFresh(settled: ThreadModel, stopped: ThreadModel, list: List<ThreadListRow>, host: Host, name: String, failures: MutableList<String>) {
    val dir = Files.createTempDirectory("fast-ttc-fresh").toFile()
    try {
      BenchClient(BundledSQLiteDriver(), dir, MemoryVault(), "http://127.0.0.1:${host.server.port}/pair#token=BENCHCODE", 0).use { fresh ->
        fresh.start(paired = false)
        fresh.pair("http://127.0.0.1:${host.server.port}/pair#token=BENCHCODE")
        val wantedList = fresh.awaitListOf(host.env, "fresh list") { it.isNotEmpty() }.map { it.ref to it.title }.toSet()
        fresh.open(host.thread)
        val wanted = fresh.awaitThread(host.thread, "fresh") { it.status == ThreadStatus.Current }.rows.map(::written)
        for ((moment, model) in listOf("when the clock stopped" to stopped, "after it settled" to settled)) {
          val got = model.rows.map(::written).takeLast(wanted.size)
          val at = wanted.indices.firstOrNull { got.getOrNull(it) != wanted[it] }
          if (at != null) failures += "$name: $moment row $at of ${wanted.size} is ${got.getOrNull(at)}, a fresh client shows ${wanted[at]}"
        }
        val shown = list.map { it.ref to it.title }
        val missing = wantedList - shown.toSet()
        val extra = shown.size - (wantedList.size - missing.size)
        if (missing.isNotEmpty() || extra != 0) failures += "$name: ${missing.size} of ${wantedList.size} list rows of a fresh client are missing or differ, first ${missing.firstOrNull()}, and $extra others are shown"
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  private fun written(row: FeedRow): String =
    when (row) {
      is UserMessageRow -> "user ${row.key} ${row.text}"
      is AssistantMessageRow -> "assistant ${row.key} ${row.streaming} ${row.text}"
      is ReasoningRow -> "reasoning ${row.key} ${row.text}"
      is WorkGroupRow -> "work ${row.live} ${row.entries.map { "${it.itemId.value} ${it.kind} ${it.detail} ${it.live} ${it.failed}" }}"
      is RunFoldRow -> "fold ${row.runId.value} ${row.kind} ${row.hiddenRowCount}"
      else -> "${row::class.simpleName} ${row.key}"
    }

  private suspend fun pushes(client: BenchClient, host: Host, profile: NetworkProfile, record: Boolean, outcome: SuiteOutcome) {
    client.lifecycle(BenchLifecycle.Foreground)
    client.awaitThreadLive(host.thread)
    client.awaitLive()
    repeat(PUSHES) { index ->
      val from = System.nanoTime()
      val sentinel = "push-$index-$from"
      host.server.mutateThread(host.thread.threadId.value, turns = 1, toolsPerTurn = 1, sentinel = sentinel)
      client.awaitThread(host.thread, sentinel) { model -> model.rows.any { it is AssistantMessageRow && "Completed analysis for $sentinel" in it.text.toString() } }
      if (record) outcome.results.getOrPut(profile.name to PUSH, ::ArrayList) += Returned(elapsedMs(from), Double.NaN, Double.NaN)
      delay(20)
    }
    val settled = client.awaitThread(host.thread, "settled") { it.status == ThreadStatus.Current }
    compareWithFresh(settled, settled, client.awaitListOf(host.env, "settled") { true }, host, PUSH, outcome.failures)
  }

  private fun report(rounds: Int) = buildString {
    appendLine("### Time to current, $rounds rounds")
    appendLine("network\t${NetworkProfile.MODEL}")
    appendLine("| Network | Case | Thread ms, median (worst) | List ms, median (worst) | Called current while behind, worst ms | n |")
    appendLine("| --- | --- | ---: | ---: | ---: | ---: |")
    for ((key, runs) in results) {
      val list = runs.map { it.listMs }.filterNot(Double::isNaN)
      appendLine("| ${key.first} | ${key.second} | ${spread(runs.map { it.threadMs })} | ${if (list.isEmpty()) "-" else spread(list)} | ${runs.map { it.calledCurrentWhileBehindMs }.let { claims -> if (claims.any(Double::isNaN)) "not measured" else "%.0f".format(claims.max()) }} | ${runs.size} |")
    }
    for ((key, runs) in results) for (run in runs) appendLine("raw\tttc\t${key.first}\t${key.second}\t${run.threadMs}\t${run.listMs}\t${run.calledCurrentWhileBehindMs}")
    for (failure in failures) appendLine("FAILED $failure")
  }

  private fun spread(values: List<Double>): String =
    if (values.size < 3) values.joinToString { "%.0f".format(it) } else values.sorted().let { "%.0f (%.0f)".format((it[(it.size - 1) / 2] + it[it.size / 2]) / 2, it.last()) }

  private fun elapsedMs(from: Long) = (System.nanoTime() - from) / 1e6

  private companion object {
    val SECONDS_10 = Missed(turns = 1, toolsPerTurn = 9, threads = 1)
    val MINUTE_1 = Missed(turns = 4, toolsPerTurn = 8, threads = 1)
    val MINUTES_5 = Missed(turns = 13, toolsPerTurn = 8, threads = 3)
    val HOUR_1 = Missed(turns = 32, toolsPerTurn = 15, threads = 10)
    val DAY_1 = Missed(turns = 45, toolsPerTurn = 15, threads = 164)
    const val DAY_MS = 86_400_000L
    const val GRACE_MS = 150L
    const val POOLED_CONNECTION_MS = 300_000L
    const val SLOW_ONE_WAY_MS = 750L
    const val SETTLE_MS = 300L
    const val PUSHES = 10
    const val PUSH = "a turn written on the host, thread open"
  }
}
