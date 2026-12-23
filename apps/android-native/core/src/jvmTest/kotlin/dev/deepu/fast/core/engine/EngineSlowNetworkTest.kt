package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.SlowLink
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** 128 kbit/s each way, most often with 600 ms there and back: a network that works, only slowly. */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineSlowNetworkTest {
  private val lifecycle = Trace("lifecycle")

  private fun TestScope.slowRig(roundTripMs: Long = 600) =
    EngineRig(this).also {
      it.host.latencyMs = roundTripMs / 2
      it.host.slowLink = { SlowLink(downBytesPerMs = 16, upBytesPerMs = 16) { testScheduler.currentTime } }
    }

  private suspend fun EngineRig.opened(): Pair<HostThread, ThreadLease> {
    val thread = thread(lifecycle, through = 60)
    start()
    val lease = engine.lease(T1)
    repeat(100) { if (lease.view.value.freshness != Freshness.Current) pass(100) }
    pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, host.connections.size)
    return thread to lease
  }

  @Test
  fun aLongPasteArrivesOnceOnTheConnectionItLeftOn() = runTest {
    val rig = slowRig()
    val (_, lease) = rig.opened()
    val random = Random(1)
    val paste = String(CharArray(30_000) { 'a' + random.nextInt(26) })
    val sent = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send(paste, emptyList(), SendMode.Auto, 1))).result).operation.id
    val phases = LinkedHashSet<ReceiptStatus?>()
    repeat(200) {
      rig.pass(100)
      phases += rig.engine.receipts.value[sent]?.status
      if (it % 10 == 0) rig.engine.touched()
    }
    assertEquals(1, rig.host.connections.size)
    assertEquals(1, rig.host.requests.count { it.tag == "orchestration.dispatchCommand" })
    assertEquals(listOf<String?>(paste), rig.ledger.texts())
    assertFalse(ReceiptStatus.Failed in phases, "$phases")
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun aHeavyThreadLoadsOnOneConnectionWhileTheUserKeepsTouching() = runTest {
    for ((splits, roundTripMs) in listOf(true to 600L, true to 50L, false to 600L)) {
      val network = "with frames in parts: $splits, round trip: $roundTripMs ms"
      val rig = slowRig(roundTripMs)
      rig.host.splitsFrames = splits
      if (splits) rig.ackWindow = 4
      val id = ThreadId(HeavyThread.THREAD)
      val heavy = HostThread(id, longThread(rows = 100, id).first)
      rig.threads[id.value] = heavy
      rig.start()
      val lease = rig.engine.lease(id)
      repeat(300) {
        rig.engine.touched()
        rig.pass(100)
      }
      assertEquals(1, rig.host.connections.size, network)
      assertEquals(Freshness.Current, lease.view.value.freshness, network)
      assertEquals(1, heavy.asks.size)
      rig.assertQuiet()
    }
  }

  @Test
  fun aTouchOnAQuietHealthyConnectionNeverDialsAnother() = runTest {
    val rig = slowRig()
    rig.opened()
    repeat(20) {
      rig.engine.touched()
      rig.pass(3_000)
    }
    assertEquals(1, rig.host.connections.size)
  }

  @Test
  fun aHostThatStallsKeepsItsConnectionAndIsNotCalledCurrentMeanwhile() = runTest {
    val rig = EngineRig(this)
    val (thread, lease) = rig.opened()
    rig.host.faults.delay(4_000) { it.tag == "Pong" }
    rig.host.refuseUpgrades = 503
    rig.engine.touched()
    rig.pass(1_600)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    assertNotEquals(LinkState.Online, rig.engine.link.value)
    rig.pass(2_500)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertTrue(rig.host.connections[0].open)
    assertEquals(1, thread.asks.size)
    assertSameThread(thread.expected(), lease.view.value.live())
  }

  @Test
  fun aStallThatEndsWhileTheAppIsAwayLeavesNoThreadBehind() = runTest {
    val rig = EngineRig(this)
    val (_, lease) = rig.opened()
    var stalls = true
    rig.host.faults.delay(4_000) { stalls && it.tag == "Pong" }
    rig.host.refuseUpgrades = 503
    rig.engine.touched()
    rig.pass(1_600)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    rig.background()
    rig.pass(3_000)
    stalls = false
    rig.foreground()
    rig.pass(1_000)
    assertEquals(listOf(rig.host.connections[0]), rig.host.connections.filter { it.open })
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertEquals(Freshness.Current, lease.view.value.freshness)
  }

  @Test
  fun aSpareThatOpensAndSaysNothingNeverReplacesAConnectionThatAnswersLate() = runTest {
    val rig = EngineRig(this)
    val (_, lease) = rig.opened()
    rig.host.faults.delay(1_000) { it.tag == "Pong" }
    rig.host.faults.drop { it.connection > 0 }
    rig.engine.touched()
    rig.pass(1_200)
    assertTrue(rig.host.connections.size > 1, "nothing was dialled beside it")
    assertTrue(rig.host.connections[0].open)
    assertEquals(1, rig.host.connections.count { it.open })
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, rig.host.requestsFor("orchestration.subscribeThread").count { it.connection == 0 })
  }

  @Test
  fun aConnectionThatDiesWhileSomethingLoadsStopsBeingCalledCurrentAsSoon() = runTest {
    val rig = EngineRig(this)
    val loading = rig.thread(lifecycle, through = 60, id = ThreadId("t2"))
    val (_, lease) = rig.opened()
    loading.answers = false
    rig.engine.lease(ThreadId("t2"))
    rig.pass(2_000)
    rig.host.faults.drop { true }
    rig.host.refuseUpgrades = 503
    rig.engine.touched()
    rig.pass(1_600)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
  }

  @Test
  fun aCheckOnTheOldNetworkSaysNothingAboutTheNewConnection() = runTest {
    val rig = EngineRig(this)
    val (_, lease) = rig.opened()
    rig.host.latencyMs = 250
    rig.engine.networkChanged()
    rig.host.connections[0].kill()
    rig.engine.touched()
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(2, rig.host.connections.size)
  }
}
