package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemandTest {
  private val bounds = EngineBounds(maxResident = 3, maxModelBytes = 1_000, minThreadBytes = 100, retainedMs = 60_000)

  private fun onScreen(id: String, bytes: Long = 10) = Resident(ThreadId(id), DemandLevel.Foreground, 0, bytes)

  private fun viewed(id: String, idleSinceMs: Long, bytes: Long = 10) = Resident(ThreadId(id), DemandLevel.Retained, idleSinceMs, bytes)

  private fun DemandPlan.evicted() = evict.map { it.value }

  @Test
  fun threadsOnScreenStayEvenPastTheResidentBound() {
    val plan = Demand.plan(listOf(onScreen("a"), onScreen("b"), onScreen("c"), onScreen("d")), 1_000, bounds)
    assertTrue(plan.evict.isEmpty())
    assertNull(plan.trim)
    assertNull(plan.nextExpiryAtMs)
  }

  @Test
  fun recentlyViewedThreadsLeaveLeastRecentFirstUntilTheBoundHolds() {
    val plan = Demand.plan(listOf(viewed("new", 900), onScreen("a"), viewed("old", 100), viewed("mid", 500), onScreen("b")), 1_000, bounds)
    assertEquals(listOf("old", "mid"), plan.evicted())
    assertEquals(900 + bounds.retainedMs, plan.nextExpiryAtMs)
  }

  @Test
  fun aRecentlyViewedThreadLeavesWhenItsTimeIsUpAndTheNextExpiryIsTheEarliestLeft() {
    val now = 100_000L
    val plan = Demand.plan(listOf(viewed("gone", now - bounds.retainedMs), viewed("later", now - 10), viewed("sooner", now - 30_000)), now, bounds)
    assertEquals(listOf("gone"), plan.evicted())
    assertEquals(now - 30_000 + bounds.retainedMs, plan.nextExpiryAtMs)
  }

  @Test
  fun tooMuchModelPushesOutRecentlyViewedThreadsBeforeAnyThreadOnScreenIsAskedToShrink() {
    val plan = Demand.plan(listOf(onScreen("a", 600), viewed("old", 100, 300), viewed("new", 200, 300)), 1_000, bounds)
    assertEquals(listOf("old"), plan.evicted())
    assertNull(plan.trim)
  }

  @Test
  fun threadsOnScreenAloneOverTheBudgetAskTheLargestToShrinkToWhatIsLeftButNeverBelowTheFloor() {
    val plan = Demand.plan(listOf(onScreen("small", 300), onScreen("large", 900), viewed("old", 100, 50)), 1_000, bounds)
    assertEquals(listOf("old"), plan.evicted())
    assertEquals(ThreadId("large"), plan.trim)
    assertEquals(700, plan.trimToBytes)
    val crowded = Demand.plan(listOf(onScreen("a", 990), onScreen("b", 995)), 1_000, bounds)
    assertEquals(ThreadId("b"), crowded.trim)
    assertEquals(bounds.minThreadBytes, crowded.trimToBytes)
  }

  @Test
  fun onlyAwaitedThreadsStreamInTheBackgroundWhileForegroundAndRetainedStreamInFront() {
    assertTrue(Demand.streams(DemandLevel.Foreground, appInFront = true))
    assertFalse(Demand.streams(DemandLevel.Foreground, appInFront = false))
    assertTrue(Demand.streams(DemandLevel.Retained, appInFront = true))
    assertFalse(Demand.streams(DemandLevel.Retained, appInFront = false))
    assertTrue(Demand.streams(DemandLevel.Awaited, appInFront = true))
    assertTrue(Demand.streams(DemandLevel.Awaited, appInFront = false))
  }

  @Test
  fun aThreadAMessageWaitsOnNeverLeavesToMakeRoom() {
    val waitedOn = Resident(ThreadId("waited"), DemandLevel.Awaited, 0, 600)
    val plan = Demand.plan(listOf(waitedOn, viewed("old", 100, 300), viewed("new", 900, 300)), 1_000, bounds)
    assertEquals(listOf("old"), plan.evicted())
    assertNull(plan.trim)
  }
}
