package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.CoreDispatchers
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.ScreenScript
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.testing.PresentFixtures
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Row 7: two hosts, one thread on screen and five recently viewed, each of 3,000 message rows of the
 * rich fixture's blocks. The heap they cost, after three forced GCs and less the heap of the same
 * core with nothing open, against what the engines report to the process-wide bounds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RetentionBenchTest {
  private class Sample(val measured: Long, val reported: Long, val markdown: Long, val rows: List<Int>, val overflows: Long, val errors: List<String>)

  @Test
  fun sixRichThreadsOfThreeThousandRowsOnTwoHostsStayInsideTheProcessBounds() {
    val samples = List(RUNS) { measure() }
    val median = samples.sortedBy { it.measured }[RUNS / 2]
    val line =
      "row 7 retention: measured %.2f MB reported %.2f MB markdown %d KB rows %s overflows %d (measured runs %s MB)".format(
        median.measured / MB,
        median.reported / MB,
        median.markdown / 1024,
        median.rows,
        median.overflows,
        samples.joinToString(", ") { "%.2f".format(it.measured / MB) },
      )
    println(line)
    File("build/bench").apply { mkdirs() }.resolve("retention.txt").writeText(line + "\n")
    for (sample in samples) assertEquals(emptyList(), sample.errors, line)
    assertEquals(List(THREADS) { ROWS }, median.rows, line)
    assertTrue(median.reported <= EngineBounds().maxModelBytes, line)
    assertTrue(median.markdown <= MARKDOWN_BUDGET, line)
    assertTrue(median.measured <= median.reported * 5 / 4 + HARNESS_BYTES, line)
    assertEquals(0L, median.overflows, line)
  }

  private fun measure(): Sample {
    lateinit var sample: Sample
    runTest(timeout = 10.minutes) { sample = retain() }
    return sample
  }

  private suspend fun TestScope.retain(): Sample {
    val hosts = ORIGINS.associateWith { FakeHost(backgroundScope).apply { keepsFrames = false } }
    val worlds =
      ORIGINS.mapIndexed { index, origin ->
        FakeWorld(hosts.getValue(origin), backgroundScope, longRows = ROWS, environment = "retention-$index", origin = origin, longThreads = HOST_THREADS, answers = ANSWERS)
      }
    val router = Router(hosts)
    val temp = TempStorage()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val errors = ArrayList<Throwable>()
    var ids = 0
    val vault = MemoryVault()
    val core =
      T3Core(
        CorePlatform(
          driver = BundledSQLiteDriver(),
          paths = temp.paths,
          files = JvmDatabaseFiles,
          fileExists = { File(it).exists() },
          vault = vault,
          proofKeys = SealedProofKeys(vault),
          sockets = router,
          http = router,
          scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
          dispatchers = CoreDispatchers(EngineDispatchers(dispatcher, dispatcher, dispatcher), StorageDispatchers(dispatcher, dispatcher, dispatcher), dispatcher),
          nowMs = { testScheduler.currentTime + WALL_MS },
          elapsedMs = { testScheduler.currentTime },
          newId = { "id-${++ids}" },
          onError = errors::add,
          appBuild = { "test" },
        ),
      )
    val registry = core as Registry
    core.start()
    runCurrent()
    for (world in worlds) assertIs<PairResult.Paired>(core.pair(world.pairingLink))
    until("both lists") { core.threads.value.rows.size >= worlds.sumOf { it.threadIds.size } }
    pass(SETTLE_MS)
    val empty = usedHeap()

    val ui = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
    val refs = worlds.flatMap { world -> world.threadIds.take(HOST_THREADS).map { ThreadRef(EnvironmentId(world.environment), ThreadId(it)) } }
    lateinit var front: ScreenScript
    for (ref in refs) {
      val screen = ScreenScript(core.thread(ref), ui, recording = false)
      until("${ref.threadId.value} current with $ROWS rows") { screen.model.status == ThreadStatus.Current && messageRows(screen.model) == ROWS }
      pass(SETTLE_MS)
      if (ref == refs.last()) front = screen else screen.leave()
    }
    pass(SETTLE_MS)

    val owners = registry.engines.flatMap { it.owners }
    val sample =
      Sample(
        measured = usedHeap() - empty,
        reported = registry.residents.bytes,
        markdown = owners.sumOf { it.markdownBytes },
        rows = owners.map { messageRows(it.model.value) },
        overflows = registry.residents.overflows,
        errors = errors.map { it.toString() },
      )
    front.leave()
    return sample
  }

  private fun TestScope.pass(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
  }

  private fun TestScope.until(what: String, done: () -> Boolean) {
    repeat(WAIT_STEPS) {
      if (done()) return
      pass(STEP_MS)
    }
    error("never $what")
  }

  private fun messageRows(model: ThreadModel): Int = model.rows.count { it is AssistantMessageRow || it is UserMessageRow }

  private fun usedHeap(): Long {
    val runtime = Runtime.getRuntime()
    repeat(3) {
      System.gc()
      Thread.sleep(50)
    }
    return runtime.totalMemory() - runtime.freeMemory()
  }

  private class Router(private val hosts: Map<String, FakeHost>) : WireSocketFactory, HttpTransport {
    private fun hostOf(url: String): FakeHost {
      val authority = url.substringAfter("://").substringBefore('/')
      return hosts.entries.first { it.key.substringAfter("://") == authority }.value
    }

    override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket = hostOf(url).open(url, headers, listener)

    override suspend fun execute(request: HttpRequest): HttpResponse = hostOf(request.url).execute(request)
  }

  private companion object {
    const val RUNS = 3
    const val ROWS = 3_000
    const val HOST_THREADS = 3
    const val THREADS = 6
    const val SETTLE_MS = 2_000L
    const val STEP_MS = 50L
    const val WAIT_STEPS = 2_000
    const val WALL_MS = 1_765_780_000_000L
    const val MARKDOWN_BUDGET = 864L * 1024
    const val HARNESS_BYTES = 2L * 1024 * 1024
    const val MB = 1024.0 * 1024.0
    val ORIGINS = listOf("http://retention-a.t3.local", "http://retention-b.t3.local")
    val ANSWERS: List<String> = PresentFixtures.richReply.split("\n\n").filter { it.isNotBlank() }
  }
}
