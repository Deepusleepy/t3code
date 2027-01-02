package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.SlowLink
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 128 kbit/s each way, most often with 600 ms there and back: a network that works, only slowly. */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineSlowNetworkTest {
  private val lifecycle = Trace("lifecycle")

  private fun TestScope.slowRig(roundTripMs: Long = 600, bytesPerMs: Int = 16) =
    EngineRig(this).also {
      it.host.latencyMs = roundTripMs / 2
      it.host.slowLink = { SlowLink(downBytesPerMs = bytesPerMs, upBytesPerMs = bytesPerMs) { testScheduler.currentTime } }
    }

  private fun EngineRig.longThread(chars: Int): HostThread =
    HostThread(T1, JsonObject(lifecycle.snapshot + ("padding" to JsonPrimitive("x".repeat(chars))))).also { threads[T1.value] = it }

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
    for (network in listOf(Network(true, 600, 16, 330_000), Network(true, 50, 16, 330_000), Network(false, 600, 16, 330_000), Network(true, 50, 4, 330_000), Network(false, 50, 4, 90_000))) {
      val rig = slowRig(network.roundTripMs, network.bytesPerMs)
      rig.host.splitsFrames = network.splits
      if (network.splits) rig.ackWindow = 4
      val heavy = rig.longThread(network.chars)
      rig.start()
      val lease = rig.engine.lease(heavy.id)
      repeat(network.chars / network.bytesPerMs / 100 + 90) {
        rig.engine.touched()
        rig.pass(100)
      }
      assertEquals(1, rig.host.connections.size, "$network")
      assertEquals(Freshness.Current, lease.view.value.freshness, "$network")
      assertEquals(1, heavy.asks.size)
      rig.assertQuiet()
    }
  }

  private data class Network(val splits: Boolean, val roundTripMs: Long, val bytesPerMs: Int, val chars: Int)

  @Test
  fun anAnswerThatKeepsArrivingIsAskedForOnceHoweverLongItTakesAndASilentOneBesideItIsAskedForAgain() = runTest {
    val rig = slowRig(roundTripMs = 50, bytesPerMs = 4)
    rig.ackWindow = 4
    val heavy = rig.longThread(400_000)
    val mute = rig.thread(lifecycle, through = 60, id = ThreadId("t2")).also { it.answers = false }
    rig.start()
    val lease = rig.engine.lease(heavy.id)
    rig.engine.lease(mute.id)
    rig.pass(rig.limits.progressMs + 10_000)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(mute.asks.size > 1, "${mute.asks.size} asks")
    repeat(120) { if (lease.view.value.freshness != Freshness.Current) rig.pass(1_000) }
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, heavy.asks.size)
    assertEquals(1, rig.host.connections.size)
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
  fun aSendWhileSomethingLoadsStillFindsADeadConnectionAsSoon() = runTest {
    val rig = EngineRig(this)
    val loading = rig.thread(lifecycle, through = 60, id = ThreadId("t2"))
    val (_, lease) = rig.opened()
    loading.answers = false
    rig.engine.lease(ThreadId("t2"))
    rig.pass(2_000)
    rig.host.faults.drop { true }
    rig.host.refuseUpgrades = 503
    lease.submit(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1))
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

  @Test
  fun aTwoSecondPacketStallOnHighRttKeepsSingleConnectionWithoutSpareDial() = runTest {
    val rig = slowRig(roundTripMs = 600, bytesPerMs = 16)
    val (_, lease) = rig.opened()
    rig.host.faults.delay(2_200) { it.tag == "Pong" }
    rig.pass(3_500)
    rig.engine.touched()
    rig.pass(3_000)
    assertEquals(1, rig.host.connections.size)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(LinkState.Online, rig.engine.link.value)
  }

  @Test
  fun slowLinkSuppressesSpeculativeColdReadAhead() = runTest {
    val lane = AheadLane({ testScheduler.currentTime })
    assertTrue(lane.threads > 0)
    lane.slow(true)
    assertEquals(0, lane.threads)
    assertTrue(lane.conserveData)
    lane.slow(false)
    assertTrue(lane.threads > 0)
  }
}
