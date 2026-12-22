package dev.deepu.fast.core.engine

import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineReconnectTest {
  private val lifecycle = Trace("lifecycle")

  private suspend fun TestScope.opened(): Triple<EngineRig, HostThread, ThreadLease> {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    return Triple(rig, thread, lease)
  }

  private fun EngineRig.hostDown() {
    host.refuseUpgrades = 503
    host.killAll()
  }

  private fun EngineRig.goSilent() {
    val connection = host.connections.last().index
    host.faults.drop { it.connection == connection }
  }

  private fun TestScope.msUntil(rig: EngineRig, limitMs: Long = 60_000, reached: () -> Boolean): Long {
    val from = currentTime
    while (!reached() && currentTime - from < limitMs) rig.pass(1)
    assertTrue(reached(), "not reached within $limitMs ms")
    return currentTime - from
  }

  private fun EngineRig.pings() = host.sent.count { it.tag == "Pong" }

  @Test
  fun aHostThatComesBackIsFoundWithinASecondHoweverLongItWasAway() = runTest {
    val (rig, thread, lease) = opened()
    for ((round, downMs) in listOf(1_300L, 8_000L, 90_000L, 8 * 3_600_000L).withIndex()) {
      rig.hostDown()
      val before = rig.host.connections.size
      rig.pass(downMs)
      val tries = rig.host.connections.size - before
      assertTrue(tries <= downMs / 1_000 + 2, "$tries tries in $downMs ms")
      thread.happen(lifecycle.event(61L + round))
      rig.host.refuseUpgrades = null
      val back = msUntil(rig) { lease.view.value.freshness == Freshness.Current }
      assertTrue(back <= 1_020, "current again $back ms after the host was, which had been away for $downMs ms")
      assertSameThread(thread.expected(), lease.view.value.live())
      rig.pass(rig.bounds.healthyMs)
    }
    rig.assertQuiet()
  }

  @Test
  fun aLongOutageWithNoThreadOnScreenIsTriedLessAndATouchFindsTheHostAtOnce() = runTest {
    val rig = EngineRig(this)
    rig.start()
    rig.pass(2_000)
    rig.hostDown()
    rig.pass(rig.bounds.longOutageMs + 10_000)
    val before = rig.host.connections.size
    rig.pass(60_000)
    assertEquals(12, rig.host.connections.size - before)
    rig.host.refuseUpgrades = null
    rig.pass(1_100)
    assertEquals(before + 12, rig.host.connections.size)
    rig.engine.touched()
    rig.pass(10)
    assertEquals(LinkState.Online, rig.engine.link.value)
  }

  @Test
  fun behindTheFrontAHostThatIsDownIsHardlyTriedAndThenNotAtAll() = runTest {
    val (rig, _, _) = opened()
    rig.hostDown()
    rig.pass(60_000)
    rig.background()
    val before = rig.host.connections.size
    rig.pass(3_600_000)
    assertTrue(rig.host.connections.size - before <= 1)
  }

  @Test
  fun aHostThatAnswersWithANoIsNotAskedEverySecond() = runTest {
    val rig = EngineRig(this)
    rig.host.refuseUpgrades = 426
    rig.start()
    rig.pass(60_000)
    assertTrue(rig.host.connections.size in 5..9, "${rig.host.connections.size} tries in a minute")
  }

  @Test
  fun aHostThatKeepsDroppingItsSessionsIsNotStormed() = runTest {
    val rig = EngineRig(this)
    rig.start()
    var opened = 0
    repeat(60_000) {
      rig.pass(1)
      if (rig.engine.link.value == LinkState.Online) {
        opened++
        rig.host.killAll()
      }
    }
    assertTrue(opened in 5..9, "$opened sessions in a minute")
  }

  @Test
  fun aTouchFindsADeadConnectionAndTheThreadIsCurrentAgainOnAnother() = runTest {
    val (rig, thread, lease) = opened()
    rig.goSilent()
    thread.happen(lifecycle.event(61))
    rig.pass(2_000)
    assertEquals(60, lease.view.value.live().cursor.value)
    rig.engine.touched()
    val took = msUntil(rig) { lease.view.value.state?.cursor?.value == 61L && lease.view.value.freshness == Freshness.Current }
    assertTrue(took <= rig.bounds.spareAfterMs + 20, "took $took ms")
    assertFalse(rig.host.connections[0].open)
    assertEquals(2, rig.host.connections.size)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aTouchCostsNothingWhileTheHostIsHeardAndOnePingAfterAQuietSecond() = runTest {
    val (rig, _, _) = opened()
    rig.engine.touched()
    rig.pass(10)
    val pings = rig.pings()
    repeat(100) {
      rig.engine.touched()
      rig.pass(5)
    }
    assertEquals(pings, rig.pings())
    rig.pass(5_000)
    repeat(10) { rig.engine.touched() }
    rig.pass(10)
    assertEquals(pings + 1, rig.pings())
    assertEquals(1, rig.host.connections.size)
  }

  @Test
  fun aMessageSentIntoADeadConnectionArrivesOnceOnTheNextOne() = runTest {
    val (rig, _, lease) = opened()
    rig.goSilent()
    assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1)))
    val took = msUntil(rig) { rig.host.connections.size == 2 && rig.host.requests.any { it.connection == 1 && it.tag == "orchestration.dispatchCommand" } }
    assertTrue(took <= rig.bounds.spareAfterMs + 20, "took $took ms")
    rig.pass(5_000)
    assertEquals(listOf<String?>("hello"), rig.ledger.texts())
    assertEquals(2, rig.host.connections.size)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun aSlowAnswerKeepsTheSessionWhenNoOtherOpensFirst() = runTest {
    val (rig, _, lease) = opened()
    rig.host.faults.delay(600) { it.tag == "Pong" }
    rig.host.refuseUpgrades = 503
    rig.engine.touched()
    rig.pass(3_000)
    assertTrue(rig.host.connections[0].open)
    assertEquals(1, rig.host.connections.count { it.open })
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(LinkState.Online, rig.engine.link.value)
  }

  @Test
  fun aFarAwayHostThatAnswersAtItsUsualPaceIsNeverDialledTwice() = runTest {
    val rig = EngineRig(this)
    rig.host.latencyMs = 120
    rig.thread(lifecycle, through = 60)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(5_000)
    repeat(20) {
      rig.engine.touched()
      rig.pass(3_000)
    }
    assertEquals(1, rig.host.connections.size)
  }

  @Test
  fun withNoHostToReplaceItADeadConnectionIsCalledOfflineWithinTheCheck() = runTest {
    val (rig, _, lease) = opened()
    rig.goSilent()
    rig.host.refuseUpgrades = 503
    rig.engine.touched()
    val took = msUntil(rig) { lease.view.value.freshness != Freshness.Current }
    assertTrue(took <= rig.bounds.probeMs + 5, "still called current after $took ms")
  }

  @Test
  fun aSilentConnectionNobodyTouchesIsFoundByItsSilence() = runTest {
    val (rig, _, lease) = opened()
    rig.goSilent()
    rig.pass(rig.bounds.silentMs + rig.bounds.spareAfterMs + 50)
    assertEquals(2, rig.host.connections.size)
    assertEquals(Freshness.Current, lease.view.value.freshness)
  }

  @Test
  fun aTouchNeverCutsAThreadThatIsStillLoadingOnASlowNetwork() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.host.faults.delay(4_000) { it.tag == "Pong" || it.text.contains("projection") }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(20)
    repeat(35) {
      rig.engine.touched()
      rig.pass(100)
    }
    assertEquals(1, rig.host.connections.size)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertEquals(1, rig.host.connections.size)
  }
}
