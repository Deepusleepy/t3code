package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class OlderSettledTest {
  private val ThreadListModel.total: Int
    get() = shelf.total

  private val ThreadListModel.failed: Boolean
    get() = shelf.failed

  private val CoreRig.list: ThreadListModel
    get() = core.threads.value

  private fun CoreRig.ids(section: ThreadListSection): List<String> = list.section(section).map { it.ref.threadId.value }

  private fun CoreRig.settled(): List<String> = ids(ThreadListSection.Settled)

  private fun names(minutes: IntRange, prefix: String = "s"): List<String> = minutes.map { "$prefix-$it" }

  private fun at(minutesAgo: Int) = JsonPrimitive(isoInstant(SettledHost.NOW - minutesAgo * SettledHost.MINUTE))

  private fun TestScope.home(rig: CoreRig, seen: MutableList<ThreadListModel> = ArrayList()): Job =
    CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)).launch { rig.core.threads.collect { seen += it } }

  private suspend fun TestScope.shown(older: IntRange = 6..65, omits: Boolean = true, prepare: SettledHost.() -> Unit = {}): Pair<CoreRig, SettledHost> {
    val rig = CoreRig(this)
    val host = SettledHost(rig.host, omits = omits)
    host.settle(1..older.last)
    host.put(host.row("active", null))
    host.prepare()
    rig.start()
    rig.pair()
    home(rig)
    rig.pass(700)
    return rig to host
  }

  @Test
  fun aCollapsedShelfCountsWhatTheHostHoldsBackAndReadsNothing() = runTest {
    val (rig, host) = shown()
    assertEquals(names(1..5), rig.settled())
    assertEquals(65, rig.list.total)
    host.put(host.row("active", null, "title" to JsonPrimitive("Renamed")))
    rig.pass(700)
    assertEquals(0, host.pageReads)
    assertEquals(0, host.countReads)
    rig.assertQuiet()
  }

  @Test
  fun theTotalStaysRightPageAfterPageUntilTheShelfEnds() = runTest {
    val (rig, host) = shown()
    for ((wanted, loaded) in listOf(10 to 30, 35 to 55, 60 to 65, 85 to 65)) {
      rig.core.settledDemand(wanted)
      rig.pass(700)
      assertEquals(names(1..loaded), rig.settled())
      assertEquals(65, rig.list.total, "with $loaded loaded")
    }
    assertEquals(3, host.pageReads)
    rig.assertQuiet()
  }

  @Test
  fun aChangeWhileTheCountsAreOnTheirWayIsCountedToo() = runTest {
    val (rig, host) = shown()
    host.slow = true
    host.remove("s-60")
    rig.pass(600)
    assertEquals(1, host.countReads)
    host.remove("s-61")
    rig.pass(2_000)
    assertEquals(63, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun countsThatCouldNotBeReadAreReadAgainWithTheNextChange() = runTest {
    val (rig, host) = shown()
    host.failing = { limit -> limit == 0 }
    host.remove("s-60")
    rig.pass(1_000)
    assertEquals(65, rig.list.total)
    host.failing = { false }
    rig.host.killAll()
    rig.pass(5_000)
    assertEquals(64, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun anOlderThreadThatReturnsNeverStandsInForOneNotLoadedYet() = runTest {
    val (rig, host) = shown(older = 6..6)
    host.failing = { limit -> limit == 0 }
    host.put(host.row("s-7", 7))
    rig.pass(100)
    assertEquals(names(1..5), rig.settled())
    host.put(host.row("active", null, "title" to JsonPrimitive("Renamed")))
    rig.pass(3_000)
    assertEquals(names(1..5), rig.settled())
    rig.core.settledDemand(30)
    rig.pass(700)
    assertEquals(names(1..7), rig.settled())
    assertEquals(7, rig.list.total)
    assertEquals(1, host.pageReads)
    assertTrue(host.countReads <= 2, "a count that fails is not asked again by itself")
    rig.assertQuiet()
  }

  @Test
  fun pagesReadAfterALiveChangeCostNoCountRead() = runTest {
    val (rig, host) = shown()
    host.put(host.row("active", null, "title" to JsonPrimitive("Renamed")))
    rig.core.settledDemand(60)
    rig.pass(3_000)
    assertEquals(names(1..65), rig.settled())
    assertEquals(65, rig.list.total)
    assertEquals(0, host.countReads)
    rig.assertQuiet()
  }

  private suspend fun TestScope.restarted(rig: CoreRig) {
    rig.core.lifecycle(AppLifecycle.Background)
    rig.pass(2_000)
    rig.kill()
    rig.start()
    home(rig)
    rig.pass(3_000)
  }

  @Test
  fun aRestartReadsNoCountsWhenNoneMoved() = runTest {
    val (rig, host) = shown()
    host.put(host.row("active", null, "title" to JsonPrimitive("Renamed")))
    host.put(host.row("s-2", 2, "title" to JsonPrimitive("Renamed")))
    rig.pass(700)
    restarted(rig)
    assertEquals(65, rig.list.total)
    assertEquals(0, host.countReads)
    rig.assertQuiet()
  }

  private fun SettledHost.askingChildOf(parent: String) =
    row(
      "child",
      null,
      "status" to JsonPrimitive("waiting"),
      "lineage" to JsonObject(mapOf("parentThreadId" to JsonPrimitive(parent), "relationshipToParent" to JsonPrimitive("subagent"), "rootThreadId" to JsonPrimitive(parent))),
      "pendingRuntimeRequest" to JsonObject(mapOf("id" to JsonPrimitive("rq"), "kind" to JsonPrimitive("command"), "createdAt" to at(0))),
    )

  private fun CoreRig.assertResumed() = assertNotNull(host.requestsFor("orchestration.subscribeShell").last().payload.long("afterSequence"))

  @Test
  fun aRestartKeepsTheOlderThreadsTheHostSentAndDropsThoseOnlyAPageBrought() = runTest {
    val (rig, host) = shown { put(row("s-40", 40, "snoozedAt" to at(30), "snoozedUntil" to at(-1))) }
    rig.core.settledDemand(10)
    rig.pass(700)
    host.put(host.row("s-20", 20, "snoozedAt" to at(0), "snoozedUntil" to at(-60)))
    rig.pass(700)
    assertEquals(names(1..19) + names(21..30), rig.settled())
    val pages = host.pageReads
    restarted(rig)
    rig.assertResumed()
    assertEquals(listOf("s-40", "s-20"), rig.ids(ThreadListSection.Snoozed))
    assertEquals(names(1..5), rig.settled())
    assertEquals(63, rig.list.total)
    rig.pass(60_000)
    assertEquals(listOf("s-20"), rig.ids(ThreadListSection.Snoozed))
    assertEquals(64, rig.list.total)
    assertEquals(pages, host.pageReads)
    rig.assertQuiet()
  }

  @Test
  fun aRestartKeepsTheSettledParentOfASubagentThatAsks() = runTest {
    val (rig, host) = shown(older = 6..6) { put(askingChildOf("s-6")) }
    restarted(rig)
    rig.assertResumed()
    assertEquals(names(1..6), rig.settled())
    assertEquals(RowStatus.Approval, rig.list.section(ThreadListSection.Settled).last().status)
    assertEquals(6, rig.list.total)
    assertEquals(0, host.pageReads)
    rig.assertQuiet()
  }

  @Test
  fun aRestartKeepsAPagedParentWhoseSubagentAskedAfterwards() = runTest {
    val (rig, host) = shown(older = 6..6)
    rig.core.settledDemand(10)
    rig.pass(700)
    assertEquals(1, host.pageReads)
    host.put(host.askingChildOf("s-6"))
    rig.pass(700)
    restarted(rig)
    rig.assertResumed()
    assertEquals(names(1..6), rig.settled())
    assertEquals(RowStatus.Approval, rig.list.section(ThreadListSection.Settled).last().status)
    assertEquals(1, host.pageReads)
    rig.assertQuiet()
  }

  @Test
  fun changesReplayedAheadOfTheMarkerAreCounted() = runTest {
    val (rig, host) = shown()
    rig.core.settledDemand(10)
    rig.pass(700)
    rig.host.faults.delay(400) { "\"kind\":\"synchronized\"" in it.text }
    rig.host.killAll()
    host.remove("s-20")
    rig.pass(10_000)
    rig.assertResumed()
    assertEquals(names(1..19) + names(21..30), rig.settled())
    assertEquals(64, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aRestartCountsWhatMovedWhileHomeWasHidden() = runTest {
    val rig = CoreRig(this)
    val host = SettledHost(rig.host)
    host.settle(1..65)
    rig.start()
    rig.pair()
    rig.pass(700)
    host.remove("s-60")
    rig.pass(700)
    assertEquals(0, host.countReads)
    restarted(rig)
    assertEquals(64, rig.list.total)
    assertEquals(1, host.countReads)
    restarted(rig)
    assertEquals(64, rig.list.total)
    assertEquals(1, host.countReads)
    rig.assertQuiet()
  }

  @Test
  fun aFailedPageWaitsForARetry() = runTest {
    val (rig, host) = shown()
    host.failing = { limit -> limit > 0 }
    rig.core.settledDemand(10)
    rig.pass(3_000)
    assertTrue(rig.list.failed)
    assertEquals(1, host.pageReads)
    assertEquals(65, rig.list.total)
    host.failing = { false }
    rig.core.retryOlderSettled()
    rig.pass()
    assertFalse(rig.list.failed)
    assertEquals(names(1..30), rig.settled())
    rig.assertQuiet()
  }

  @Test
  fun aPageThatFailedLoadsByItselfAfterAReconnect() = runTest {
    val (rig, host) = shown()
    host.failing = { limit -> limit > 0 }
    rig.core.settledDemand(10)
    rig.pass()
    assertTrue(rig.list.failed)
    host.failing = { false }
    rig.host.killAll()
    rig.pass(5_000)
    assertFalse(rig.list.failed)
    assertEquals(names(1..30), rig.settled())
    rig.assertQuiet()
  }

  @Test
  fun aPageCutOffByADroppedConnectionIsReadAgain() = runTest {
    val (rig, host) = shown()
    host.slow = true
    rig.core.settledDemand(10)
    rig.pass(50)
    assertEquals(1, host.pageReads)
    rig.host.killAll()
    host.slow = false
    rig.pass(5_000)
    assertFalse(rig.list.failed)
    assertEquals(names(1..30), rig.settled())
    rig.assertQuiet()
  }

  @Test
  fun aThreadThatLeavesWhileItsPageIsOnTheWayStaysGone() = runTest {
    val (rig, host) = shown()
    host.slow = true
    rig.core.settledDemand(10)
    rig.pass(50)
    assertEquals(1, host.pageReads)
    host.remove("s-8")
    host.put(host.row("s-9", 9, "archivedAt" to at(0)))
    rig.pass(2_000)
    assertEquals(names(1..7) + names(10..30), rig.settled())
    assertEquals(63, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aLoadedOlderThreadFollowsEveryChangeTheHostMakes() = runTest {
    val (rig, host) = shown()
    rig.core.settledDemand(10)
    rig.pass(700)
    host.put(host.row("s-10", null))
    host.put(host.row("s-11", 11, "archivedAt" to at(0)))
    host.put(host.row("s-12", null, "pinnedAt" to at(0)))
    host.put(host.row("s-13", null, "snoozedUntil" to at(-60), "snoozedAt" to at(0)))
    host.put(host.row("s-14", 14, "title" to JsonPrimitive("Renamed")))
    host.put(host.row("s-15", 0))
    rig.pass(1_000)
    assertEquals(setOf("active", "s-10"), rig.ids(ThreadListSection.Active).toSet())
    assertEquals(listOf("s-12"), rig.ids(ThreadListSection.Pinned))
    assertEquals(listOf("s-13"), rig.ids(ThreadListSection.Snoozed))
    assertEquals(listOf("s-15") + names(1..9) + names(14..14) + names(16..30), rig.settled())
    assertEquals("Renamed", rig.list.section(ThreadListSection.Settled).single { it.ref.threadId.value == "s-14" }.title)
    assertEquals(61, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aThreadTheHostHeldBackComesInWhenItMoves() = runTest {
    val (rig, host) = shown()
    host.put(host.row("s-40", null))
    rig.pass(1_000)
    assertEquals(setOf("active", "s-40"), rig.ids(ThreadListSection.Active).toSet())
    assertEquals(64, rig.list.total)
    host.put(host.row("s-41", 41, "title" to JsonPrimitive("Renamed")))
    rig.pass(1_000)
    assertEquals(64, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aNewSnapshotStartsTheShelfAgain() = runTest {
    val (rig, host) = shown()
    rig.core.settledDemand(10)
    rig.pass(700)
    host.remove("s-20")
    host.snapshotAgain()
    rig.pass(700)
    assertEquals(names(1..19) + names(21..31), rig.settled())
    assertEquals(64, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aHiddenHomeReadsNothingAndCatchesUpAtOnce() = runTest {
    val rig = CoreRig(this)
    val host = SettledHost(rig.host)
    host.settle(1..65)
    rig.start()
    rig.pair()
    val home = home(rig)
    rig.core.settledDemand(10)
    rig.pass(700)
    val pages = host.pageReads
    val counts = host.countReads
    home.cancel()
    rig.pass()
    repeat(30) { host.put(host.row("active", null, "title" to JsonPrimitive("Hidden $it"))) }
    host.remove("s-2")
    host.snapshotAgain()
    rig.pass(5_000)
    assertEquals(pages, host.pageReads)
    assertEquals(counts, host.countReads)

    val seen = ArrayList<ThreadListModel>()
    home(rig, seen)
    assertEquals("Hidden 29", seen.first().section(ThreadListSection.Active).single().title)
    rig.pass(700)
    assertEquals(listOf("s-1") + names(3..31), rig.settled())
    rig.assertQuiet()
  }

  @Test
  fun aHostWithoutTheOptionListsEverySettledThread() = runTest {
    val (rig, host) = shown(omits = false)
    rig.core.settledDemand(10)
    host.remove("s-20")
    rig.pass(1_000)
    assertEquals(names(1..19) + names(21..65), rig.settled())
    assertEquals(64, rig.list.total)
    assertEquals(0, host.pageReads + host.countReads)
    rig.assertQuiet()
  }

  @Test
  fun aRestartShowsTheStoredListAndDropsWhatLeftMeanwhile() = runTest {
    val (rig, host) = shown()
    rig.core.settledDemand(10)
    rig.pass(700)
    rig.core.lifecycle(AppLifecycle.Background)
    rig.pass(2_000)
    rig.kill()
    host.remove("s-3")
    host.remove("s-20")
    host.put(host.row("s-4", null))
    rig.host.latencyMs = 200
    rig.start()
    home(rig)
    rig.pass(50)
    assertEquals(names(1..5), rig.settled())
    assertEquals(65, rig.list.total)
    rig.pass(5_000)
    assertEquals(listOf("s-1", "s-2", "s-5"), rig.settled())
    assertEquals(62, rig.list.total)
    rig.assertQuiet()
  }

  private suspend fun TestScope.twoHosts(first: Int = 60, second: Int = 65, recent: Int = 40): Triple<CoreRig, SettledHost, FakeHost> {
    val slow = FakeHost(backgroundScope)
    val world = FakeWorld(slow, backgroundScope, environment = "env-slow", origin = "http://slow.test:3773")
    val rig = CoreRig(this)
    val router = HostRouter(mapOf(FakeWorld.ORIGIN to rig.host, world.origin to slow))
    rig.sockets = router
    rig.http = router
    SettledHost(rig.host, recent = recent).settle(1..first)
    val behind = SettledHost(slow, recent = 5, prefix = "z")
    behind.slow = second == 0
    behind.settle(1..second)
    rig.start()
    rig.pair()
    assertIs<PairResult.Paired>(rig.core.pair(world.pairingLink))
    home(rig)
    rig.pass(700)
    return Triple(rig, behind, slow)
  }

  @Test
  fun rowsHeldBackBehindASlowerHostAreStillCounted() = runTest {
    val (rig, behind) = twoHosts()
    assertEquals(10, rig.settled().size)
    assertEquals(125, rig.list.total)
    rig.core.settledDemand(35)
    rig.pass(700)
    assertEquals(1, behind.pageReads)
    assertEquals(60, rig.settled().size)
    assertEquals(rig.list.section(ThreadListSection.Settled).sortedByDescending { it.settledAtEpochMs }, rig.list.section(ThreadListSection.Settled))
    assertEquals(125, rig.list.total)
    rig.assertQuiet()
  }

  @Test
  fun aHostWithNothingOlderHoldsNoOtherHostBackAndIsNeverAsked() = runTest {
    val (rig, empty) = twoHosts(first = 25, second = 0, recent = 25)
    rig.core.settledDemand(10)
    rig.pass(50)
    assertEquals(names(1..25), rig.settled())
    assertEquals(25, rig.list.total)
    rig.core.settledDemand(35)
    rig.pass(2_000)
    assertEquals(names(1..25), rig.settled())
    assertEquals(0, empty.pageReads)
    rig.assertQuiet()
  }

  @Test
  fun anOfflineHostHoldsNoOtherHostBack() = runTest {
    val (rig, _, slow) = twoHosts()
    slow.refuseUpgrades = 502
    slow.killAll()
    rig.core.settledDemand(35)
    rig.pass(3_000)
    val rows = rig.list.section(ThreadListSection.Settled)
    assertEquals(40, rows.count { it.ref.environmentId == EnvironmentId(FakeWorld.ENVIRONMENT) })
    assertEquals(5, rows.count { it.ref.environmentId == EnvironmentId("env-slow") })
    rig.assertQuiet()
  }
}
