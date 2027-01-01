package dev.deepu.fast.core.engine

import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.ThreadId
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
  @Test
  fun aSlowDialAlwaysRestsAfterFailure() {
    var now = 0L
    val bounds = EngineBounds().apply { jitter = { it * 4 / 5 } }
    val pace = RetryPace(bounds, { now }, { false })
    repeat(60) {
      pace.dialled()
      now += 10_000
      pace.failed(hostAnswered = false)
      assertTrue(pace.waitMs(true) >= 1_000)
      now += pace.waitMs(true)
    }
  }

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
  fun aHostThatComesBackIsFoundWithinASecondAndLaterWithinTheWaitItEarned() = runTest {
    val (rig, thread, lease) = opened()
    for ((round, outage) in listOf(1_300L to 1_000L, 8_000L to 1_000L, 45_000L to 1_000L, 90_000L to 5_000L, 8 * 3_600_000L to 15_000L).withIndex()) {
      val (downMs, withinMs) = outage
      rig.hostDown()
      rig.pass(downMs)
      thread.happen(lifecycle.event(61L + round))
      rig.host.refuseUpgrades = null
      val back = msUntil(rig) { lease.view.value.freshness == Freshness.Current }
      assertTrue(back <= withinMs + 20, "current again $back ms after the host was, which had been away for $downMs ms")
      assertSameThread(thread.expected(), lease.view.value.live())
      rig.pass(rig.bounds.healthyMs)
    }
    rig.assertQuiet()
  }

  @Test
  fun aHostThatStaysDownIsTriedLessAndLessEvenWithItsThreadOpen() = runTest {
    val (rig, _, _) = opened()
    rig.hostDown()
    fun triesIn(ms: Long): Int {
      val before = rig.host.connections.size
      rig.pass(ms)
      return rig.host.connections.size - before
    }
    assertTrue(triesIn(60_000) in 58..62)
    assertTrue(triesIn(9 * 60_000) in 107..109)
    assertTrue(triesIn(3_600_000) in 239..241)
  }

  @Test
  fun onAMeteredNetworkAHostThatStaysDownIsTriedAtHalfTheCost() = runTest {
    val (rig, _, _) = opened()
    rig.metered = true
    rig.hostDown()
    val before = rig.host.connections.size
    rig.pass(3_600_000)
    val inAnHour = rig.host.connections.size - before
    assertTrue(inAnHour in 178..186, "$inAnHour tries in the first hour")
    rig.pass(3_600_000)
    assertTrue(rig.host.connections.size - before - inAnHour in 119..121)
  }

  @Test
  fun anOutageIsRememberedWhenTheAppIsLeftAndOpenedAgain() = runTest {
    val (rig, _, _) = opened()
    rig.hostDown()
    rig.pass(700_000)
    repeat(3) {
      rig.background()
      rig.pass(3_600_000)
      val before = rig.host.connections.size
      rig.foreground()
      rig.pass(10)
      assertEquals(before + 1, rig.host.connections.size, "a return tries at once")
      rig.pass(60_000)
      assertTrue(rig.host.connections.size - before in 3..7, "${rig.host.connections.size - before} tries in the first minute back")
    }
  }

  @Test
  fun aTouchFindsAWatchedHostAtOnceAndNeverWakesOneNobodyLooksAt() = runTest {
    for (watched in listOf(true, false)) {
      val rig = EngineRig(this)
      rig.thread(lifecycle, through = 60)
      rig.start()
      if (watched) rig.engine.lease(T1)
      rig.pass(2_000)
      rig.hostDown()
      rig.pass(700_000)
      rig.pass(3_000)
      val before = rig.host.connections.size
      rig.host.refuseUpgrades = null
      rig.engine.touched()
      rig.pass(10)
      assertEquals(if (watched) before + 1 else before, rig.host.connections.size)
      assertEquals(watched, rig.engine.link.value == LinkState.Online)
    }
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
  fun aHostThatAnswersWithANoIsNotAskedEverySecondHoweverMuchTheUserScrolls() = runTest {
    for (answer in listOf(426, 429, 200, 302)) {
      val rig = EngineRig(this)
      rig.thread(lifecycle, through = 60)
      rig.host.refuseUpgrades = answer
      rig.start()
      rig.engine.lease(T1)
      repeat(600) {
        rig.engine.touched()
        rig.pass(100)
      }
      assertTrue(rig.host.connections.size in 5..9, "$answer: ${rig.host.connections.size} tries in a minute")
      rig.host.refuseUpgrades = null
      rig.engine.hurry()
      rig.pass(10)
      assertEquals(LinkState.Online, rig.engine.link.value, "an explicit retry goes at once")
    }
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
  fun aMessageSentIntoADeadConnectionArrivesOnceOnTheNextOneHoweverLongItIs() = runTest {
    for (text in listOf("hello", "a long paste ".repeat(8_000))) {
      val (rig, _, lease) = opened()
      rig.goSilent()
      assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send(text, emptyList(), SendMode.Auto, 1)))
      val took = msUntil(rig) { rig.host.connections.size == 2 && rig.host.requests.any { it.connection == 1 && it.tag == "orchestration.dispatchCommand" } }
      assertTrue(took <= rig.bounds.spareAfterMs + 20, "${text.length} characters took $took ms")
      rig.pass(5_000)
      assertEquals(listOf<String?>(text), rig.ledger.texts())
      assertEquals(2, rig.host.connections.size)
      assertEquals(Freshness.Current, lease.view.value.freshness)
      rig.assertQuiet()
    }
  }

  @Test
  fun aSilentDeathAfterAHealthySessionStartsWithQuickTries() = runTest {
    val (rig, _, lease) = opened()
    rig.hostDown()
    rig.pass(700_000)
    rig.host.refuseUpgrades = null
    msUntil(rig) { lease.view.value.freshness == Freshness.Current }
    rig.pass(rig.bounds.healthyMs + 2_000)
    rig.goSilent()
    rig.host.refuseUpgrades = 503
    val before = rig.host.connections.size
    rig.engine.touched()
    rig.pass(30_000)
    val tries = rig.host.connections.size - before
    assertTrue(tries in 28..32, "$tries tries in the first 30 s")
  }

  @Test
  fun aRefusalOutlivesTheConnectionThatDiedAndTheStatusHoldsStill() = runTest {
    val (rig, _, _) = opened()
    rig.goSilent()
    rig.host.refuseUpgrades = 429
    val before = rig.host.connections.size
    rig.pass(2_000)
    rig.engine.touched()
    rig.pass(rig.bounds.probeMs + 100)
    val shown = HashSet<Boolean>()
    repeat(600) {
      rig.engine.touched()
      rig.pass(100)
      shown += rig.engine.link.value is LinkState.Offline
    }
    assertFalse(rig.host.connections[0].open)
    assertEquals(setOf(true), shown)
    assertTrue(rig.host.connections.size - before in 5..9, "${rig.host.connections.size - before} tries in a minute")
  }

  @Test
  fun aNewMessageWakesAHostThatIsBeingWaitedFor() = runTest {
    val (rig, _, lease) = opened()
    rig.host.refuseUpgrades = 429
    rig.host.killAll()
    rig.pass(40_000)
    rig.host.refuseUpgrades = null
    assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1)))
    rig.pass(20)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.pass(100)
    assertEquals(listOf<String?>("hello"), rig.ledger.texts())
  }

  @Test
  fun afterAReconnectWhatIsOnScreenIsAskedForFirstAndTheRestOnceItIsHere() = runTest {
    val rig = EngineRig(this)
    val seen = rig.thread(lifecycle, through = 60)
    val left = rig.thread(lifecycle, through = 60, id = ThreadId("t2"))
    rig.start()
    val other = rig.engine.lease(left.id)
    val lease = rig.engine.lease(seen.id)
    rig.pass(2_000)
    other.release()
    rig.pass(100)
    seen.answers = false
    rig.host.killAll()
    rig.pass(2_000)
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertEquals(2 to 1, seen.asks.size to left.asks.size)
    seen.answers = true
    rig.pass(rig.limits.progressMs)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(2, left.asks.size)
    assertEquals(1, left.openStreams)
    assertEquals(Freshness.Current, other.view.value.freshness)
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
    rig.host.latencyMs = 200
    repeat(3) {
      rig.engine.touched()
      rig.pass(100)
      rig.background()
      rig.pass(100)
      rig.foreground()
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
    assertTrue(took <= 1_505, "still called current after $took ms")
  }

  @Test
  fun aDeadConnectionStillBeingCheckedIsGivenUpAfterTheGraceInTheBackground() = runTest {
    val (rig, _, _) = opened()
    rig.screenOn = true
    rig.goSilent()
    rig.host.refuseUpgrades = 503
    rig.pass(rig.bounds.backgroundGraceMs)
    rig.engine.touched()
    rig.pass(100)
    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 100)
    val tries = rig.host.connections.size
    assertFalse(rig.host.connections[0].open)
    rig.pass(rig.bounds.idleSocketMs)
    assertEquals(tries, rig.host.connections.size)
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
