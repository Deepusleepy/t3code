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
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The live-token budget on real threads: from the socket's reader handing a frame to the session
 * until the thread's published view changes. That path is the router, the decode lane, one hop to
 * the thread's owner, the reducer and the publish.
 */
class EngineTokenPerfTest {
  private val counters = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val thread = ThreadId(HeavyThread.THREAD)
  private val lifecycle = Trace("lifecycle")

  /** A host on the other end of one socket. Whatever it sends is delivered on the caller's thread, as a socket reader would. */
  private inner class DirectHost(private val snapshot: JsonObject, private val after: List<JsonObject>) : WireSocketFactory {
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

    private fun receive(text: String, listener: WireListener) {
      val frames = when (val root = WireJson.parseToJsonElement(text)) {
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
        SubscribeWire.SHELL -> listener.onMessage(HostWire.chunk(id, listOf(Golden.values("shell/snapshot").first(), HostWire.shellSynchronized())))
        SubscribeWire.THREAD -> {
          listener.onMessage(HostWire.chunk(id, HostWire.shapeThreadValues(payload, listOf<JsonElement>(snapshot) + after + HostWire.threadSynchronized)))
          threadStream = id
        }
      }
    }
  }

  /** The heavy thread grown to [rows] rows, followed by a run with one streaming message at the tail. */
  private fun longThread(rows: Int): Pair<JsonObject, List<JsonObject>> {
    val plain = HeavyThread.plain()
    val projection = plain.obj("projection")!!
    val items = ArrayList((projection.getValue("turnItems") as JsonArray).map { it as JsonObject })
    val visible = ArrayList((projection.getValue("visibleTurnItems") as JsonArray).map { it as JsonObject })
    val template = items.last { it.string("type") == "command_execution" }
    var ordinal = items.size
    while (visible.size < rows) {
      ordinal++
      val item = JsonObject(template + ("id" to JsonPrimitive("i-row-$ordinal")) + ("ordinal" to JsonPrimitive(ordinal)))
      items += item
      visible += JsonObject(visible.last() + ("position" to JsonPrimitive(visible.size)) + ("sourceItemId" to JsonPrimitive("i-row-$ordinal")) + ("item" to item))
    }
    val grown = JsonObject(projection + ("turnItems" to JsonArray(items)) + ("visibleTurnItems" to JsonArray(visible)))
    val snapshot = JsonObject(plain + ("projection" to grown) + ("latestLocalTurnOrdinal" to JsonPrimitive(ordinal)))
    val sequence = snapshot.long("snapshotSequence")!!
    val streaming = listOf(68L, 69L, 70L).mapIndexed { index, source -> json(lifecycle.event(source).toString().replace("\"t1\"", "\"${thread.value}\"")).at(sequence + 1 + index) }
    return snapshot to streaming
  }

  private fun token(stream: String, sequence: Long, offset: Int): String =
    """{"_tag":"Chunk","requestId":"$stream","values":[{"kind":"text-delta","sequence":$sequence,"target":"message","id":"m2","mirrorItemId":"i2","offset":$offset,"chunk":"$CHUNK","occurredAt":"2026-12-15T08:00:00.000Z"}]}"""

  private fun percentile(sorted: LongArray, p: Int): Long = sorted[((sorted.size - 1) * p) / 100]

  private fun awaitTrue(what: String, check: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (!check()) {
      check(System.nanoTime() < deadline) { "timed out waiting for $what" }
      Thread.sleep(2)
    }
  }

  /** What one hand-over to a parked thread costs on this machine with nothing else on the path: the floor under any paced token. */
  private fun bareHop(count: Int, pauseNs: Long): LongArray {
    val pool = Executors.newSingleThreadExecutor { work -> Thread(work, "bare-hop") }
    val samples = LongArray(count)
    try {
      for (index in -WARMUP_HOPS until count) {
        val until = System.nanoTime() + pauseNs
        while (System.nanoTime() < until) Thread.onSpinWait()
        val before = hops
        val start = System.nanoTime()
        pool.execute { hops = before + 1 }
        while (hops == before) Thread.onSpinWait()
        if (index >= 0) samples[index] = System.nanoTime() - start
      }
    } finally {
      pool.shutdownNow()
    }
    samples.sort()
    return samples
  }

  @Volatile private var hops = 0L

  @Test
  fun aLiveTokenOnThreeThousandRowsReachesThePublishedViewWithinItsBudget() {
    check(counters.isThreadAllocatedMemorySupported) { "this JVM cannot count allocated bytes, so the budget cannot be measured" }
    counters.isThreadAllocatedMemoryEnabled = true
    val workers = CopyOnWriteArrayList<Thread>()
    fun pool(name: String) = Executors.newSingleThreadExecutor { work -> Thread(work, name).also { workers += it } }
    val pools = listOf("engine", "owners", "decode", "store").associateWith(::pool)
    val dispatchers = pools.mapValues { it.value.asCoroutineDispatcher() }
    val scope = CoroutineScope(SupervisorJob())
    val (snapshot, streaming) = longThread(ROWS)
    val host = DirectHost(snapshot, streaming)
    val driver = CountingDriver()
    val errors = CopyOnWriteArrayList<Throwable>()
    val faults = CopyOnWriteArrayList<StreamFault>()
    try {
      val now = System::currentTimeMillis
      val origin = Origin("http", "host", null)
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
                connector = WireConnector(host, origin, { _, _ -> emptyList() }, scope + dispatchers.getValue("engine"), now, Liveness()),
                fills = { _, _, _ -> throw FillFailed("no history in this test") },
                scope = scope,
                dispatchers = EngineDispatchers(dispatchers.getValue("engine"), dispatchers.getValue("owners"), dispatchers.getValue("decode")),
                nowMs = now,
                faults = { _, fault -> faults += fault },
                onError = errors::add,
              )
            )
        }
      val lease = engine.open(thread)
      awaitTrue("the thread to be current") { lease.view.value.freshness == Freshness.Current }
      val opened = lease.view.value.live()
      assertEquals(ROWS + 1, opened.timeline.refs().size)
      val listener = host.listener!!
      val stream = host.threadStream!!
      var sequence = opened.cursor.value
      var offset = opened.messages["m2"]!!.text.toString().length

      fun send(count: Int, pauseNs: Long, total: LongArray?, router: LongArray?) {
        for (index in 0 until count) {
          val frame = token(stream, ++sequence, offset)
          offset += CHUNK.length
          if (pauseNs > 0) {
            val until = System.nanoTime() + pauseNs
            while (System.nanoTime() < until) Thread.onSpinWait()
          }
          val before = lease.view.value.revision
          val start = System.nanoTime()
          listener.onMessage(frame)
          val handed = System.nanoTime()
          while (lease.view.value.revision == before) Thread.onSpinWait()
          val published = System.nanoTime()
          if (total != null) total[index] = published - start
          if (router != null) router[index] = handed - start
        }
      }

      send(WARMUP, 0, null, null)
      val writes = driver.writes
      val measured = workers.toList() + Thread.currentThread()
      val ids = LongArray(measured.size) { measured[it].id }
      val allocatedBefore = counters.getThreadAllocatedBytes(ids).sum()
      val burst = LongArray(TOKENS)
      val burstRouter = LongArray(TOKENS)
      send(TOKENS, 0, burst, burstRouter)
      val perToken = (counters.getThreadAllocatedBytes(ids).sum() - allocatedBefore) / TOKENS
      val paced = LongArray(PACED_TOKENS)
      val pacedRouter = LongArray(PACED_TOKENS)
      send(PACED_TOKENS, PACE_NS, paced, pacedRouter)

      val expected = "Hi😀" + CHUNK.repeat(WARMUP + TOKENS + PACED_TOKENS)
      assertEquals(expected.length, lease.view.value.live().messages["m2"]!!.text.toString().length)
      assertEquals(writes, driver.writes, "a token wrote to the store")
      assertEquals(emptyList<String>(), errors.map { it.toString() })
      assertEquals(emptyList<StreamFault>(), faults.toList())
      val hop = bareHop(PACED_TOKENS, PACE_NS)
      burst.sort(); burstRouter.sort(); paced.sort(); pacedRouter.sort()
      println(
        "engine live-token ($ROWS rows, router to published view): " +
          "burst p50=${percentile(burst, 50) / 1000.0}us p99=${percentile(burst, 99) / 1000.0}us max=${burst.last() / 1000.0}us, " +
          "of which router+decode+post p50=${percentile(burstRouter, 50) / 1000.0}us p99=${percentile(burstRouter, 99) / 1000.0}us; " +
          "paced(${PACE_NS / 1_000_000}ms) p50=${percentile(paced, 50) / 1000.0}us p99=${percentile(paced, 99) / 1000.0}us max=${paced.last() / 1000.0}us, " +
          "router+decode+post p50=${percentile(pacedRouter, 50) / 1000.0}us p99=${percentile(pacedRouter, 99) / 1000.0}us; " +
          "a bare hop to a parked thread at the same pace p50=${percentile(hop, 50) / 1000.0}us p99=${percentile(hop, 99) / 1000.0}us max=${hop.last() / 1000.0}us; " +
          "allocation ${perToken}B per token over all engine threads"
      )
      assertTrue(percentile(burst, 50) <= P50_BUDGET_NS, "p50 was ${percentile(burst, 50)} ns, budget is $P50_BUDGET_NS ns")
      assertTrue(percentile(burst, 99) <= P99_BUDGET_NS, "p99 was ${percentile(burst, 99)} ns, budget is $P99_BUDGET_NS ns")
      assertTrue(percentile(paced, 50) <= P50_BUDGET_NS, "paced p50 was ${percentile(paced, 50)} ns, budget is $P50_BUDGET_NS ns")
      assertTrue(perToken <= TOKEN_BUDGET_BYTES, "a token allocated $perToken B, budget is $TOKEN_BUDGET_BYTES B")
      runBlocking {
        engine.close()
        storage.close()
      }
    } finally {
      scope.cancel()
      host.stop()
      for (pool in pools.values) pool.shutdownNow()
    }
  }

  private companion object {
    const val ROWS = 3_000
    const val CHUNK = "token word "
    const val WARMUP = 20_000
    const val TOKENS = 20_000
    const val PACED_TOKENS = 1_500
    const val WARMUP_HOPS = 200
    const val PACE_NS = 2_000_000L
    const val P50_BUDGET_NS = 100_000L
    const val P99_BUDGET_NS = 150_000L
    const val TOKEN_BUDGET_BYTES = 4_096L
    val CONFIG: JsonObject =
      json("""{"environment":{"serverVersion":"0.9.0","databaseMigration":31,"capabilities":{}},"threadResumeCompletionMarker":true,"shellResumeCompletionMarker":true}""")
  }
}
