package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.runtime.Front
import dev.deepu.fast.core.runtime.Residents
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.PresentFixtures
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Rows 1 and 2 of the benchmark gate: a live token from the socket router to the published [ThreadModel]. */
class CoreTokenPerfTest {
  private val counters = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val thread = ThreadId(HeavyThread.THREAD)

  private class DirectHost(private val snapshot: JsonObject) : WireSocketFactory {
    @Volatile var listener: WireListener? = null
    @Volatile var threadStream: String? = null
    private val reader = Executors.newSingleThreadExecutor { work -> Thread(work, "socket-reader") }

    override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
      this.listener = listener
      reader.execute(listener::onOpen)
      return object : WireSocket {
        override fun send(text: String): Boolean {
          reader.execute { receive(text, listener) }
          return true
        }

        override fun close() = Unit

        override fun cancel() = Unit
      }
    }

    fun stop() {
      reader.shutdownNow()
    }

    fun deliver(frame: String) {
      reader.execute { listener!!.onMessage(frame) }
    }

    private fun receive(text: String, listener: WireListener) {
      val frames =
        when (val root = WireJson.parseToJsonElement(text)) {
          is JsonArray -> root.map { it as JsonObject }
          else -> listOf(root as JsonObject)
        }
      for (frame in frames) {
        when (frame.string("_tag")) {
          "Ping" -> listener.onMessage(HostWire.PONG)
          "Request" -> request(frame.string("id")!!, frame.string("tag")!!, frame.obj("payload") ?: JsonObject(emptyMap()), listener)
        }
      }
    }

    private fun request(id: String, tag: String, payload: JsonObject, listener: WireListener) {
      when (tag) {
        SubscribeWire.CONFIG -> listener.onMessage(HostWire.exitSuccess(id, CONFIG))
        SubscribeWire.CONFIG_STREAM ->
          listener.onMessage(HostWire.chunk(id, listOf(JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to CONFIG)))))
        SubscribeWire.SHELL -> listener.onMessage(HostWire.chunk(id, listOf(Golden.values("shell/snapshot").first(), HostWire.shellSynchronized())))
        SubscribeWire.THREAD -> {
          listener.onMessage(HostWire.chunk(id, HostWire.shapeThreadValues(payload, listOf<JsonElement>(snapshot, HostWire.threadSynchronized))))
          threadStream = id
        }
      }
    }
  }

  private class Run(
    val lease: ThreadLease,
    val host: DirectHost,
    val driver: CountingDriver,
    val errors: List<Throwable>,
    val faults: List<StreamFault>,
    val workers: List<Thread>,
    private val close: () -> Unit,
  ) : AutoCloseable {
    var sequence = 0L
    var offset = 0

    override fun close() = close.invoke()
  }

  private fun open(credit: Int): Run {
    val workers = CopyOnWriteArrayList<Thread>()
    fun pool(name: String) = Executors.newSingleThreadExecutor { work -> Thread(work, name).also { workers += it } }
    val pools = listOf("engine", "owners", "decode", "store").associateWith(::pool)
    for (pool in pools.values) pool.submit {}.get()
    check(workers.size == pools.size) { "every engine thread must exist before allocation is sampled" }
    val dispatchers = pools.mapValues { it.value.asCoroutineDispatcher() }
    val scope = CoroutineScope(SupervisorJob())
    val host = DirectHost(CONVERSATION)
    val driver = CountingDriver()
    val errors = CopyOnWriteArrayList<Throwable>()
    val faults = CopyOnWriteArrayList<StreamFault>()
    val now = System::currentTimeMillis
    val (storage, engine) =
      runBlocking {
        val storage = TempStorage().open(scope, dispatchers.getValue("store"), driver = driver)
        val owner = storage.pair("e1").owner
        check(owner.env == EnvironmentId("e1"))
        storage to
          EnvironmentEngine.open(
            EngineConfig(
              owner = owner,
              storage = storage,
              cacheFeed = CacheFeed(storage.cacheEvents, scope + dispatchers.getValue("engine")),
              connector = WireConnector(host, Origin("http", "host", null), null, scope + dispatchers.getValue("engine"), now, Liveness()),
              fills = { _, _, _ -> throw FillFailed("no history in this test") },
              scope = scope,
              dispatchers = EngineDispatchers(dispatchers.getValue("engine"), dispatchers.getValue("owners"), dispatchers.getValue("decode")),
              nowMs = now,
              elapsedMs = { System.nanoTime() / 1_000_000 },
              front = { Front(inFront = true, epoch = 0) },
              residents = Residents(EngineBounds()) {},
              faults = { _, fault -> faults += fault },
              onError = errors::add,
              bounds = EngineBounds(unpresentedPatches = credit),
            )
          )
      }
    val lease = engine.lease(thread)
    awaitTrue("the thread to be current") { lease.view.value.freshness == Freshness.Current && lease.model.value.rows.isNotEmpty() }
    val run =
      Run(lease, host, driver, errors, faults, workers) {
        runBlocking {
          lease.release()
          engine.close()
          storage.close()
        }
        scope.cancel()
        host.stop()
        for (pool in pools.values) pool.shutdownNow()
      }
    run.sequence = lease.view.value.live().cursor.value
    return run
  }

  private fun Run.frame(chunk: String, done: Boolean = false): String {
    val frame =
      """{"_tag":"Chunk","requestId":"${host.threadStream}","values":[{"kind":"text-delta","sequence":${++sequence},"target":"message","id":"${HeavyThread.STREAMING_MESSAGE}",""" +
        """"mirrorItemId":"${HeavyThread.STREAMING_ITEM}","offset":$offset,"chunk":${JsonPrimitive(chunk)},"done":$done,"occurredAt":"2026-12-15T08:00:00.000Z"}]}"""
    offset += chunk.length
    return frame
  }

  private fun ThreadModel.reply(): AssistantMessageRow? {
    for (at in rows.size - 1 downTo maxOf(0, rows.size - 4)) {
      val row = rows[at]
      if (row is AssistantMessageRow && row.messageId.value == HeavyThread.STREAMING_MESSAGE) return row
    }
    return null
  }

  private fun ThreadModel.streamingText(): Int = reply()?.text?.length ?: 0

  private class Timed(val samples: LongArray, val bytesPerToken: Long, val derivesBeforeFinal: Long, val derivesAtFinal: Long, val writes: Long)

  private fun Run.stream(reply: String, pauseNs: Long): Timed {
    val tokens = reply.chunked(TOKEN_CHARS)
    host.listener!!.onMessage(frame(tokens[0]))
    awaitTrue("the first token to show") { lease.model.value.streamingText() == tokens[0].length }
    val firstVisibleDerives = lease.presenterWork.first
    val writes = driver.writes
    val frames = Array(tokens.size) { if (it == 0) "" else frame(tokens[it]) }
    val measured = workers.toList() + Thread.currentThread()
    val ids = LongArray(measured.size) { measured[it].id }
    val allocatedBefore = counters.getThreadAllocatedBytes(ids).sum()
    val samples = LongArray(tokens.size - 1)
    for (index in 1 until tokens.size) {
      if (pauseNs > 0) {
        val until = System.nanoTime() + pauseNs
        while (System.nanoTime() < until) Thread.onSpinWait()
      }
      val frame = frames[index]
      val before = lease.model.value
      val start = System.nanoTime()
      host.listener!!.onMessage(frame)
      while (lease.model.value === before) Thread.onSpinWait()
      samples[index - 1] = System.nanoTime() - start
      if (lease.model.value.streamingText() <= before.streamingText()) fail("token $index was timed on a publication that carried no text")
    }
    val bytes = (counters.getThreadAllocatedBytes(ids).sum() - allocatedBefore) / samples.size
    val beforeFinal = lease.presenterWork.first - firstVisibleDerives
    val final = lease.model.value
    host.listener!!.onMessage(frame("", done = true))
    awaitTrue("the final delta to show") { lease.model.value !== final && lease.model.value.reply()?.streaming == false }
    awaitTrue("the owner to settle") { lease.presenterWork.first - firstVisibleDerives - beforeFinal >= 1 }
    Thread.sleep(50)
    samples.sort()
    return Timed(samples, bytes, beforeFinal, lease.presenterWork.first - firstVisibleDerives - beforeFinal, (driver.writes - writes).toLong())
  }

  private fun awaitTrue(what: String, check: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (!check()) {
      check(System.nanoTime() < deadline) { "timed out waiting for $what" }
      Thread.sleep(1)
    }
  }

  private fun percentile(sorted: LongArray, p: Int): Long = sorted[((sorted.size - 1) * p) / 100]

  private fun us(ns: Long): String = "${ns / 1000.0}us"

  @Test
  fun aLiveTokenOnThreeThousandRowsReachesThePublishedModelWithinItsBudget() {
    check(counters.isThreadAllocatedMemorySupported) { "this JVM cannot count allocated bytes, so the budget cannot be measured" }
    counters.isThreadAllocatedMemoryEnabled = true
    val reply = PresentFixtures.richReply
    repeat(WARMUP_RUNS) { open(Int.MAX_VALUE).use { it.stream(reply, 0) } }
    val burst = open(Int.MAX_VALUE).use { run ->
      run.stream(reply, 0).also {
        val shown = run.lease.model.value.rows
        assertEquals(ROWS, shown.count { it is AssistantMessageRow || it is dev.deepu.fast.core.present.UserMessageRow }, "the thread shows 3,000 message rows")
        println("row 1 rows shown: ${shown.size}")
        assertQuiet(run)
      }
    }
    val paced = open(Int.MAX_VALUE).use { run -> run.stream(reply.substring(0, PACED_TOKENS * TOKEN_CHARS), PACE_NS).also { assertQuiet(run) } }
    println(
      "row 1 core live-token ($ROWS rows, ${reply.length}-char rich reply in $TOKEN_CHARS-char tokens, router to published model): " +
        "burst p50=${us(percentile(burst.samples, 50))} p99=${us(percentile(burst.samples, 99))} max=${us(burst.samples.last())}; " +
        "paced(${PACE_NS / 1_000_000}ms) p50=${us(percentile(paced.samples, 50))} p99=${us(percentile(paced.samples, 99))}; " +
        "allocation ${burst.bytesPerToken}B per token over all engine threads; derives before the final delta ${burst.derivesBeforeFinal}, at it ${burst.derivesAtFinal}"
    )
    assertEquals(0L, burst.writes, "a token wrote to the store")
    assertEquals(0L, burst.derivesBeforeFinal, "a token that was not the final one derived")
    assertEquals(1L, burst.derivesAtFinal, "the final delta derives once")
    assertEquals(0L, paced.derivesBeforeFinal)
    assertTrue(percentile(burst.samples, 50) <= P50_BUDGET_NS, "p50 was ${percentile(burst.samples, 50)} ns, budget is $P50_BUDGET_NS ns")
    assertTrue(percentile(burst.samples, 99) <= P99_BUDGET_NS, "p99 was ${percentile(burst.samples, 99)} ns, budget is $P99_BUDGET_NS ns")
    assertTrue(percentile(paced.samples, 50) <= P50_BUDGET_NS, "paced p50 was ${percentile(paced.samples, 50)} ns, budget is $P50_BUDGET_NS ns")
    assertTrue(burst.bytesPerToken <= TOKEN_BUDGET_BYTES, "a token allocated ${burst.bytesPerToken} B on average, budget is $TOKEN_BUDGET_BYTES B")
  }

  @Test
  fun withCreditTwoAndAFrameReporterTextNeverDerivesBeforeTheFinalDelta() {
    val fence = "```kotlin\n" + buildString { while (length < FENCE_CHARS) append("val line").append(length).append(" = listOf(1, 2, 3).map { it * 2 }\n") }
    for ((name, reply) in listOf("rich reply" to PresentFixtures.richReply, "16 KB open fence" to fence)) {
      open(2).use { run ->
        val reporter = Executors.newSingleThreadScheduledExecutor { work -> Thread(work, "frame-reporter") }
        try {
          reporter.scheduleAtFixedRate({ run.lease.presented(run.lease.model.value) }, 0, FRAME_US, TimeUnit.MICROSECONDS)
          val tokens = reply.chunked(TOKEN_CHARS)
          val derives = run.lease.presenterWork.first
          val start = System.nanoTime()
          for (token in tokens) {
            run.host.deliver(run.frame(token))
            val until = System.nanoTime() + REPORTED_PACE_NS
            while (System.nanoTime() < until) Thread.onSpinWait()
          }
          awaitTrue("$name: the last token to show") { run.lease.model.value.streamingText() == reply.length }
          val elapsed = System.nanoTime() - start
          val (derived, patched) = run.lease.presenterWork
          println("row 2 $name: ${tokens.size} tokens, credit 2, 120 Hz reporter: ${patched} patches published, ${derived - derives} derives, ${elapsed / 1_000_000} ms")
          assertEquals(1L, derived - derives, "$name: only the first visible token derives before the final delta")
          assertQuiet(run)
        } finally {
          reporter.shutdownNow()
        }
      }
    }
  }

  private fun assertQuiet(run: Run) {
    assertEquals(emptyList<String>(), run.errors.map { it.toString() })
    assertEquals(emptyList<StreamFault>(), run.faults.toList())
  }

  private companion object {
    const val TURNS = 1_500
    const val ROWS = 3_000
    const val TOKEN_CHARS = 11
    const val WARMUP_RUNS = 6
    const val PACED_TOKENS = 1_500
    const val PACE_NS = 2_000_000L
    const val P50_BUDGET_NS = 100_000L
    const val P99_BUDGET_NS = 150_000L
    const val TOKEN_BUDGET_BYTES = 4_096L
    const val FENCE_CHARS = 16 * 1024
    const val FRAME_US = 8_333L
    const val REPORTED_PACE_NS = 500_000L
    val CONFIG: JsonObject =
      json("""{"environment":{"serverVersion":"0.9.0","databaseMigration":31,"capabilities":{}},"threadResumeCompletionMarker":true,"shellResumeCompletionMarker":true}""")
    val CONVERSATION: JsonObject by lazy { HeavyThread.conversation(TURNS) }
  }
}
