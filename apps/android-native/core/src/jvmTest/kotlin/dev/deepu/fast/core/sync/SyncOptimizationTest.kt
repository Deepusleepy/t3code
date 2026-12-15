package dev.deepu.fast.core.sync

import dev.deepu.fast.core.DefaultFastClient
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.PairResult
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.BearerAuthorizer
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.InMemoryCredentialStore
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.bench.NetworkProfile
import dev.deepu.fast.core.bench.SeededT3Server
import dev.deepu.fast.core.bench.TcpShapingProxy
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.FakeSockets
import dev.deepu.fast.core.testing.tempDatabase
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

class SyncOptimizationTest {
  @Test
  fun wireCompactionRejectsUnsupportedCompactShellVersion() {
    val bad = WireJson.parseToJsonElement("""{"kind":"snapshot","compactShell":2,"snapshot":{"snapshotSequence":1}}""") as JsonObject
    assertFailsWith<MalformedWire> { WireCompaction.expandShellStreamItem(bad) }
  }

  @Test
  fun deferredWorkExpandsInPlaceAndOlderSettledPagesCleanly() = runBlocking {
    val server = SeededT3Server(simulateHostLatency = false)
    val proxy = TcpShapingProxy(server.port, NetworkProfile.Loopback)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val transport = OkHttpTransport()
    val db = tempDatabase()
    try {
      val client =
        DefaultFastClient(
          openDatabase = { db },
          credentials = InMemoryCredentialStore(),
          http = transport,
          sockets = transport,
          deriver = DefaultFeedDeriver(),
          scope = scope,
          monotonicMs = { System.nanoTime() / 1_000_000L },
          wallClockMs = System::currentTimeMillis,
          idlePrefetchLimit = 0,
        )
      client.start()
      assertIs<PairResult.Paired>(client.pair("http://127.0.0.1:${proxy.port}/pair#token=CODE"))
      val list = withTimeout(5_000) { client.threadList.first { it.sync == SyncState.Live && it.rows.isNotEmpty() } }

      // Server omitted 155 older settled threads (kept 25 of 180) and all 80 idle subagents
      val settledInitial = list.rows.count { it.section == ThreadListSection.Settled }
      assertEquals(25, settledInitial)
      assertEquals(155, list.omittedOlderSettledCount)
      assertTrue(list.rows.none { it.ref.threadId.value.startsWith("sub-") })

      // Page older settled threads on demand
      client.loadOlderSettled()
      val afterOlder = withTimeout(5_000) { client.threadList.first { it.rows.count { r -> r.section == ThreadListSection.Settled } == 50 } }
      assertEquals(130, afterOlder.omittedOlderSettledCount)

      // Open heavy thread -> deferredWork folds must expose deferredCursor & expand in place
      val heavyRef = ThreadRef(EnvironmentId(server.environmentId), ThreadId("t-heavy-turn"))
      val session = client.openThread(heavyRef)
      val state = withTimeout(5_000) { session.state.first { it.sync == SyncState.Live && it.rows.isNotEmpty() } }
      val deferredFold = state.rows.filterIsInstance<RunFoldRow>().firstOrNull { it.deferredCursor != null }
      assertNotNull(deferredFold, "expected a RunFoldRow with deferredCursor")
      assertTrue(deferredFold.deferredItemCount > 20)

      val countBefore = state.rows.size
      session.expandDeferredWork(deferredFold.deferredAnchorId!!, deferredFold.deferredCursor!!)
      val expanded =
        withTimeout(5_000) {
          session.state.first { st ->
            st.rows.size > countBefore &&
              st.rows.filterIsInstance<RunFoldRow>().first { it.key == deferredFold.key }.deferredCursor == null
          }
        }
      assertTrue(expanded.rows.size > countBefore)
      session.close()
    } finally {
      scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
      db.close()
      transport.client.dispatcher.executorService.shutdown()
      proxy.close()
      server.close()
    }
  }

  @Test
  fun speculativePrefetchProducesZeroVisitCommandsUntilViewerOpens() = runBlocking {
    val server = SeededT3Server(simulateHostLatency = false)
    val proxy = TcpShapingProxy(server.port, NetworkProfile.Loopback)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val transport = OkHttpTransport()
    val db = tempDatabase()
    try {
      val client =
        DefaultFastClient(
          openDatabase = { db },
          credentials = InMemoryCredentialStore(),
          http = transport,
          sockets = transport,
          deriver = DefaultFeedDeriver(),
          scope = scope,
          monotonicMs = { System.nanoTime() / 1_000_000L },
          wallClockMs = System::currentTimeMillis,
          idlePrefetchDelayMs = 20L,
          idlePrefetchLimit = 2,
        )
      client.start()
      assertIs<PairResult.Paired>(client.pair("http://127.0.0.1:${proxy.port}/pair#token=CODE"))
      withTimeout(5_000) { client.threadList.first { it.sync == SyncState.Live } }
      // Let idle prefetcher warm top 2 threads
      delay(300)
      assertTrue(server.stats().subscribeThreadCalls >= 1, "expected idle prefetch to warm at least 1 thread")
      assertEquals(0L, server.stats().dispatchCommandCalls, "speculative prefetch must never dispatch thread.visit")

      // Now explicitly prefetch another thread without opening it
      val shortRef = ThreadRef(EnvironmentId(server.environmentId), ThreadId("t-short-tools"))
      client.prefetch(shortRef)
      delay(150)
      assertEquals(0L, server.stats().dispatchCommandCalls, "touch-down prefetch must never dispatch thread.visit")

      // Now actually open the thread -> visit MUST fire!
      val session = client.openThread(shortRef)
      withTimeout(5_000) { session.state.first { it.sync == SyncState.Live && it.rows.isNotEmpty() } }
      val deadline = System.currentTimeMillis() + 3_000
      while (server.stats().dispatchCommandCalls == 0L && System.currentTimeMillis() < deadline) delay(20)
      assertTrue(server.stats().dispatchCommandCalls >= 1L, "opening a thread must dispatch thread.visit")
      session.close()
    } finally {
      scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
      db.close()
      transport.client.dispatcher.executorService.shutdown()
      proxy.close()
      server.close()
    }
  }

  @Test
  fun foregroundResumeProbesQuietLiveSocketInsteadOfDroppingIt() = runBlocking {
    val clock = AtomicLong(1_000L)
    val sockets = FakeSockets()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val credential = Credential(EnvironmentId("env1"), "http://192.168.1.5:3774", "ACCESS", TokenBinding.Bearer, emptyList(), Long.MAX_VALUE)
    val link = EnvironmentLink(scope, sockets, { credential }, BearerAuthorizer, { clock.get() }, liveness = Liveness(idleBeforePingMs = 60_000, pingEveryMs = 60_000, inboundTimeoutMs = 120_000))
    try {
      link.start()
      val first = sockets.nextConnection()
      withTimeout(5_000) { link.session.first { it != null && it.isOpen } }

      // Advance clock past maxQuietMs; answer Ping with Pong -> socket MUST stay open without reconnect!
      clock.addAndGet(20_000L)
      val pongResponder =
        scope.launch {
          val ping = first.next(skipControl = false)
          assertEquals("Ping", ping.string("_tag"))
          first.push("""{"_tag":"Pong"}""")
        }
      link.resume(maxQuietMs = 5_000L)
      pongResponder.join()
      delay(100)
      assertEquals(1, sockets.all.size, "healthy probed socket must not reconnect")
      assertTrue(first.open)

      // Now advance clock again and DO NOT answer Ping -> probe times out and link reconnects!
      clock.addAndGet(20_000L)
      link.resume(maxQuietMs = 5_000L)
      val second = withTimeout(5_000) { sockets.nextConnection() }
      assertEquals(2, sockets.all.size)
      assertFalse(first.open)
      assertTrue(second.open)
    } finally {
      scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
    }
  }

  @Test
  fun ackWindowBatchesStreamAcknowledgements() = runBlocking {
    val sockets = FakeSockets()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val session = RpcSession.open(sockets, "ws://127.0.0.1/ws?ackWindow=4", emptyList(), scope, { System.nanoTime() / 1_000_000L }, ackWindow = 4)
      val conn = sockets.nextConnection()
      val stream = session.stream("orchestration.subscribeThread", JsonObject(emptyMap()))
      val req = conn.next(skipControl = true)
      val reqId = req.string("id")!!

      // Push 3 chunks -> 0 Acks sent!
      repeat(3) { i -> conn.chunk(reqId, WireJson.parseToJsonElement("""{"kind":"synchronized","n":$i}""")) }
      repeat(3) { stream.next() }
      delay(50)
      assertTrue(conn.fromClient.tryReceive().isFailure, "should send 0 Acks before reaching ackWindow=4")

      // 4th chunk triggers exactly 1 Ack!
      conn.chunk(reqId, WireJson.parseToJsonElement("""{"kind":"synchronized","n":3}"""))
      stream.next()
      val ack = conn.next(skipControl = false)
      assertEquals("Ack", ack.string("_tag"))
      assertEquals(reqId, ack.string("requestId"))
      session.close()
    } finally {
      scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
    }
  }
}
