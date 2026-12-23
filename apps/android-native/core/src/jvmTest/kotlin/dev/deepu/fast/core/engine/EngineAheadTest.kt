package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.assertSameThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineAheadTest {
  private val lifecycle = Trace("lifecycle")

  private fun TestScope.rig(limits: AheadLimits = AheadLimits(), metered: Boolean = false): EngineRig =
    EngineRig(this).also { rig ->
      rig.ahead = AheadLane({ testScheduler.currentTime }, limits) { received }.also { it.metered(metered) }
      rig.host.onClientWrite = { frame -> if ("thread.visit" in frame) visits++ }
    }

  private var visits = 0
  private var received = 0L

  private val EngineRig.nextRow: Long
    get() = Golden.values("shell/snapshot").first().obj("snapshot")!!.long("snapshotSequence")!! + 1 + shell.happened.size

  private fun row(id: String, sequence: Long, minute: Int, status: String = "idle", asks: Boolean = false, settled: Boolean = false, items: Long = 0): JsonObject {
    val golden = Golden.values("shell/thread-updated").first()
    val thread = golden["thread"] as JsonObject
    val at = "2026-12-15T09:${minute.toString().padStart(2, '0')}:00.000Z"
    val changed =
      thread +
        mapOf(
          "id" to JsonPrimitive(id),
          "status" to JsonPrimitive(status),
          "updatedAt" to JsonPrimitive(at),
          "itemCount" to JsonPrimitive(items),
          "settledAt" to if (settled) JsonPrimitive(at) else JsonNull,
          "pendingRuntimeRequest" to if (asks) thread.getValue("pendingRuntimeRequest") else JsonNull,
        )
    return JsonObject(golden + ("thread" to JsonObject(changed))).at(sequence)
  }

  private fun EngineRig.listed(id: String, minute: Int, status: String = "idle", asks: Boolean = false, settled: Boolean = false): HostThread {
    shell.happened += row(id, nextRow, minute, status, asks, settled)
    return thread(lifecycle, 60, ThreadId(id))
  }

  private fun HostThread.moves(
    rig: EngineRig,
    sequence: Long,
    minute: Int,
    status: String = "idle",
    tellsThread: Boolean = true,
    asks: Boolean = false,
    items: Long = sequence,
  ) {
    val event = renamed(lifecycle.event(sequence), id.value)
    if (tellsThread) happen(event) else happened += event
    rig.shell.happen(row(id.value, sequence, minute, status, asks, items = items))
  }

  private fun renamed(value: JsonObject, id: String): JsonObject = json(value.toString().replace("\"t1\"", "\"$id\""))

  private fun HostThread.isHeldBack(): () -> Unit {
    answerSubscribe = { stream ->
      answerSubscribe = null
      stream.open
    }
    return { inject(renamed(lifecycle.snapshot, id.value), HostWire.threadSynchronized) }
  }

  private fun EngineRig.newestShown(lease: ThreadLease): Long = assertNotNull(lease.view.value.state).cursor.value

  private fun EngineRig.asked(): List<String> = threads.values.flatMap { thread -> thread.asks.map { thread.id.value } }

  @Test
  fun aThreadThatMovedSinceItWasStoredPaintsItsNewestStateOnTheFirstFrameOfATap() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val busy = rig.listed("a", minute = 5)
    rig.start()
    rig.pass(3_000)
    busy.moves(rig, 61, minute = 6)
    busy.moves(rig, 62, minute = 7)
    rig.pass(8_000)
    assertEquals(0, busy.openStreams, "nothing stays subscribed")
    assertEquals(0, visits)
    assertTrue(rig.engine.owners.isEmpty(), "nothing stays in memory")

    busy.answers = false
    rig.engine.prefetch(busy.id)
    rig.pass(1)
    val lease = rig.engine.lease(busy.id)
    assertEquals(62, assertNotNull(lease.view.value.state).cursor.value, "before any answer from the host")
    rig.assertQuiet()
  }

  @Test
  fun theThreadsWaitingForTheUserComeFirstThenTheMostRecentAndPutAwayOnesNever() = runTest {
    val rig = rig(AheadLimits(threads = 3))
    val order = ArrayList<String>()
    rig.thread(lifecycle, 60)
    rig.listed("old", minute = 1)
    rig.listed("asks", minute = 2, asks = true)
    rig.listed("settled", minute = 9, settled = true)
    rig.listed("recent", minute = 8)
    rig.listed("works", minute = 7, status = "running")
    for (thread in rig.threads.values) thread.answerSubscribe = { order += thread.id.value; false }
    rig.start()
    rig.pass(5_000)
    assertEquals(listOf("asks", "recent", "works"), order)
    rig.pass(120_000)
    assertEquals(listOf("asks", "recent", "works"), order, "nothing moved, so nothing is asked again")
    rig.assertQuiet()
  }

  @Test
  fun aThreadTheListSaysMovedIsReadBeforeOneItSaysNothingAbout() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val still = rig.listed("still", minute = 9)
    val moved = rig.listed("moved", minute = 2)
    rig.start()
    rig.pass(5_000)
    moved.happened += renamed(lifecycle.event(61), "moved")
    rig.shell.happened += row("moved", 61, minute = 3)
    for (thread in rig.threads.values) thread.asks.clear()
    val order = ArrayList<String>()
    for (thread in listOf(still, moved)) thread.answerSubscribe = { order += thread.id.value; false }
    rig.restart()
    rig.pass(5_000)
    assertEquals("moved", order.first(), "asked in the order $order")
    rig.assertQuiet()
  }

  @Test
  fun aThreadAtWorkIsAskedAtMostOnceAMinuteFromWhereItsCopyEndsAndAtOnceWhenItRests() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val busy = rig.listed("a", minute = 5, status = "running")
    rig.start()
    rig.pass(3_000)
    assertEquals(listOf<Long?>(null), busy.asks)
    for (sequence in 61L..66L) {
      busy.moves(rig, sequence, minute = 6, status = "running")
      rig.pass(8_000)
    }
    assertEquals(listOf<Long?>(null), busy.asks, "48 seconds of work")
    rig.pass(12_000)
    assertEquals(listOf<Long?>(null, 60), busy.asks)
    busy.moves(rig, 67, minute = 7)
    rig.pass(6_000)
    assertEquals(listOf<Long?>(null, 60, 66), busy.asks)
    rig.assertQuiet()
  }

  @Test
  fun aTouchStopsAReadUntilTheScreenIsQuietButATapOnThatThreadKeepsTheAnswerOnItsWay() = runTest {
    for (tapsIt in listOf(false, true)) {
      val rig = rig()
      rig.thread(lifecycle, 60)
      val slow = rig.listed("a", minute = 5)
      var held: (() -> Unit)? = null
      slow.answerSubscribe = { stream ->
        slow.answerSubscribe = null
        held = { slow.inject(lifecycle.snapshot.let { json(it.toString().replace("\"t1\"", "\"a\"")) }, HostWire.threadSynchronized) }
        stream.open
      }
      rig.start()
      rig.pass(1_000)
      assertEquals(1, slow.openStreams, "tapsIt=$tapsIt")
      checkNotNull(rig.ahead).touched()
      rig.engine.touched(isOnScreen = tapsIt)
      if (tapsIt) {
        rig.engine.prefetch(slow.id)
        rig.pass(100)
        val lease = rig.engine.lease(slow.id)
        held!!()
        rig.pass(100)
        assertEquals(Freshness.Current, lease.view.value.freshness)
        assertEquals(1, slow.asks.size, "the tap used the answer already on its way")
        assertEquals(1, slow.openStreams, "and its stream is now the thread's own")
      } else {
        rig.pass(100)
        assertEquals(0, slow.openStreams)
        rig.pass(700)
        assertEquals(1, slow.asks.size, "still quiet")
        rig.pass(4_000)
        assertEquals(2, slow.asks.size)
      }
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aHostThatDoesNotAnswerIsLeftAloneAndEveryReadIsFollowedByAsLongARest() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val silent = rig.listed("silent", minute = 9).also { it.answers = false }
    val next = rig.listed("next", minute = 8)
    rig.start()
    rig.pass(2_900)
    assertEquals(listOf("silent"), rig.asked(), "one at a time")
    rig.pass(3_000)
    assertEquals(listOf("silent"), rig.asked(), "three seconds of waiting buy three of rest")
    rig.pass(1_000)
    assertEquals(1, next.asks.size)
    rig.pass(30_000)
    assertEquals(1, silent.asks.size)
    rig.pass(30_000)
    assertEquals(2, silent.asks.size, "and the silent one gets another try after a minute")
    rig.assertQuiet()
  }

  @Test
  fun nothingIsReadAheadBehindTheAppOrBeforeTheOpenThreadIsCurrentOrForAMinuteAfterMemoryRanLow() = runTest {
    val rig = rig()
    val open = rig.thread(lifecycle, 60)
    val other = rig.listed("a", minute = 5)
    open.answers = false
    rig.start()
    val lease = rig.engine.lease(open.id)
    rig.pass(5_000)
    assertEquals(0, other.asks.size, "the open thread is still on its way")
    open.answers = true
    rig.engine.trimMemory(MemoryPressure.Low)
    rig.host.killAll()
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(0, other.asks.size)
    rig.background()
    rig.pass(70_000)
    assertEquals(0, other.asks.size)
    rig.foreground()
    rig.pass(5_000)
    assertEquals(1, other.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aMeteredNetworkReadsFewerThreadsAndLooksAtWorkingOnesLessOften() = runTest {
    val rig = rig(metered = true)
    rig.thread(lifecycle, 60)
    for (index in 1..5) rig.listed("a$index", minute = 10 - index, status = if (index == 1) "running" else "idle")
    rig.start()
    rig.pass(5_000)
    assertEquals(setOf("a1", "a2", "a3"), rig.asked().toSet())
    val busy = rig.threads.getValue("a1")
    busy.moves(rig, 61, minute = 11, status = "running")
    rig.pass(200_000)
    assertEquals(1, busy.asks.size)
    rig.pass(110_000)
    assertEquals(2, busy.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aThreadTheListIsAheadOfIsAskedForAgainOnceAndCatchesUp() = runTest {
    val rig = EngineRig(this)
    val open = rig.thread(lifecycle, 60)
    rig.start()
    val lease = rig.engine.lease(open.id)
    rig.pass(2_000)
    open.moves(rig, 61, minute = 1, tellsThread = false)
    rig.pass(1_500)
    assertEquals(1, open.asks.size, "the thread's own event may still be on its way")
    rig.pass(1_000)
    assertEquals(listOf<Long?>(null, 60), open.asks)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(open.expected(), lease.view.value.live())
    assertEquals(listOf<StreamFault>(StreamFault.FellBehind(61, 60)), rig.faultsOf(open.id))
    rig.pass(60_000)
    assertEquals(2, open.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aListPositionTheThreadNeverReachesIsAskedForOnceAndTheNextOneWaitsLonger() = runTest {
    val rig = EngineRig(this)
    val open = rig.thread(lifecycle, 60)
    rig.start()
    rig.engine.lease(open.id)
    rig.pass(2_000)
    rig.shell.happen(row(open.id.value, 61, minute = 1))
    rig.pass(60_000)
    assertEquals(2, open.asks.size)
    rig.shell.happen(row(open.id.value, 62, minute = 2))
    rig.pass(3_000)
    assertEquals(2, open.asks.size)
    rig.pass(2_000)
    assertEquals(3, open.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aThreadReadAheadOutlivesOlderCopiesWhenTheCacheIsFull() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val ahead = rig.listed("a", minute = 5)
    rig.start()
    rig.pass(3_000)
    assertNotNull(rig.storage.cache.manifest(rig.owner, ahead.id)?.lastOpenMs, "a copy never marked as wanted is the first to go")
    assertNull(rig.engine.owners.firstOrNull())
  }

  @Test
  fun aReadThatNeverFinishesWaitsLongerEachTimeAndMuchLongerOnMeteredDataButOpeningItGoesAtOnce() = runTest {
    for ((metered, most) in listOf(false to 6, true to 3)) {
      val rig = rig(metered = metered)
      rig.thread(lifecycle, 60)
      val silent = rig.listed("silent", minute = 9).also { it.answers = false }
      rig.start()
      rig.pass(3_600_000)
      assertEquals(most, silent.asks.size, "metered=$metered")
      silent.answers = true
      val lease = rig.engine.lease(silent.id)
      rig.pass(100)
      assertEquals(Freshness.Current, lease.view.value.freshness)
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aThreadThatTouchesKeepStoppingWaitsLongerEachTime() = runTest {
    for ((metered, most) in listOf(false to 9, true to 5)) {
      val rig = rig(metered = metered)
      rig.thread(lifecycle, 60)
      val slow = rig.listed("slow", minute = 9).also { it.answers = false }
      rig.start()
      repeat(200) {
        rig.pass(2_900)
        checkNotNull(rig.ahead).touched()
        rig.engine.touched()
      }
      assertTrue(slow.asks.size in 3..most, "metered=$metered asked ${slow.asks.size} times in ten minutes")
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aBigThreadThatIsStillArrivingIsReadToItsEndAndOneThatStoppedArrivingIsNot() = runTest {
    for ((arrivingMs, done) in listOf(12_000L to true, 4_000L to false)) {
      val rig = rig()
      rig.thread(lifecycle, 60)
      val big = rig.listed("big", minute = 9)
      val answer = big.isHeldBack()
      rig.start()
      repeat((arrivingMs / 100).toInt()) {
        rig.pass(100)
        received += 6_250
      }
      assertEquals(1, big.openStreams, "arriving for $arrivingMs ms")
      rig.pass(if (done) 100 else 7_000)
      if (done) answer()
      rig.pass(100)
      assertEquals(done, rig.storage.cache.manifest(rig.owner, big.id) != null)
      assertEquals(1, big.asks.size)
      assertEquals(0, big.openStreams)
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aTapBeforeTheNewCopyIsStoredShowsTheNewCopy() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val busy = rig.listed("a", minute = 5)
    val answer = busy.isHeldBack()
    rig.start()
    rig.pass(1_000)
    rig.disk.holding = true
    answer()
    rig.pass(200)
    val lease = rig.engine.lease(busy.id)
    assertEquals(lifecycle.snapshot.long("snapshotSequence"), rig.newestShown(lease), "nothing of it is on disk yet")
    assertEquals(1, busy.asks.size)
    rig.disk.release()
    rig.pass(100)
    rig.assertQuiet()
  }

  @Test
  fun aThreadThatCatchesUpUnderAFingerStaysUntilTheFingerOpensItOrLetsGo() = runTest {
    for (opens in listOf(true, false)) {
      val rig = rig()
      rig.thread(lifecycle, 60)
      val slow = rig.listed("a", minute = 5)
      val answer = slow.isHeldBack()
      rig.start()
      rig.pass(1_000)
      checkNotNull(rig.ahead).touched()
      rig.engine.touched()
      rig.engine.prefetch(slow.id)
      answer()
      rig.pass(5_000)
      if (opens) {
        slow.answers = false
        val lease = rig.engine.lease(slow.id)
        assertEquals(Freshness.Current, lease.view.value.freshness)
        assertEquals(1, slow.asks.size)
      } else {
        assertEquals(1, rig.engine.owners.size)
        rig.engine.cancelPrefetch(slow.id)
        rig.pass(100)
        assertTrue(rig.engine.owners.isEmpty())
      }
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aThreadAtWorkThatAlsoWaitsForTheUserIsStillAskedAtMostOnceAMinute() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val busy = rig.listed("a", minute = 5, status = "running", asks = true)
    rig.start()
    rig.pass(3_000)
    for (sequence in 61L..66L) {
      busy.moves(rig, sequence, minute = 6, status = "running", asks = true)
      rig.pass(8_000)
    }
    assertEquals(1, busy.asks.size)
    rig.pass(12_000)
    assertEquals(2, busy.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun openingAnotherThreadWithoutATouchStopsTheRead() = runTest {
    val rig = rig()
    val other = rig.thread(lifecycle, 60)
    val slow = rig.listed("a", minute = 5).also { it.isHeldBack() }
    rig.start()
    rig.pass(1_000)
    assertEquals(1, slow.openStreams)
    rig.engine.lease(other.id)
    rig.pass(1)
    assertEquals(0, slow.openStreams)
    rig.assertQuiet()
  }

  @Test
  fun aHostRestoredFromAnOlderCopyIsReadAndCheckedAgain() = runTest {
    val rig = rig()
    val open = rig.thread(lifecycle, 60)
    val other = rig.listed("a", minute = 5)
    rig.start()
    rig.pass(3_000)
    other.moves(rig, 66, minute = 6)
    open.asks.clear()
    rig.engine.lease(open.id)
    rig.shell.happen(row(open.id.value, 90, minute = 7))
    rig.pass(20_000)
    assertEquals(66, rig.storage.cache.manifest(rig.owner, other.id)?.seq)
    assertEquals(2, open.asks.size, "asked again for an event that never came")

    val before = rig.shell.snapshot.obj("snapshot")!!
    val threads = (before.getValue("threads") as JsonArray) + row("a", 60, minute = 4).getValue("thread")
    rig.shell.snapshot = JsonObject(rig.shell.snapshot + ("snapshot" to JsonObject(before + mapOf("snapshotSequence" to JsonPrimitive(60), "threads" to JsonArray(threads)))))
    rig.shell.happened.clear()
    other.happened.removeAll { it.long("sequence")!! > 60 }
    other.replays = false
    other.asks.clear()
    open.asks.clear()
    rig.host.killAll()
    rig.pass(10_000)
    assertEquals(1, other.asks.size)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, other.id)?.seq)
    open.moves(rig, 61, minute = 8, tellsThread = false)
    rig.pass(4_000)
    assertEquals(2, open.asks.size, "a lost event after the restore is still found")
    rig.pass(120_000)
    assertEquals(1, other.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aFingerThatMovesWhileAThreadIsReadStartsNoWorkOnEveryFrame() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val slow = rig.listed("a", minute = 5).also { it.answers = false }
    rig.start()
    rig.pass(1_000)
    rig.engine.prefetch(slow.id)
    rig.pass(1)
    val before = rig.pool.ran
    repeat(120) {
      checkNotNull(rig.ahead).touched()
      rig.engine.touched()
      rig.pass(8)
    }
    assertTrue(rig.pool.ran - before < 12, "${rig.pool.ran - before} pieces of work for 120 frames")
    rig.engine.cancelPrefetch(slow.id)
    rig.pass(1)
    assertTrue(rig.engine.owners.isEmpty(), "a finger that slid off the row stops the read")
    rig.assertQuiet()
  }

  @Test
  fun whatTheListKeptQuietAboutIsMissingFromTheStoredCopyAndOneAnswerAway() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val busy = rig.listed("a", minute = 5)
    rig.start()
    rig.pass(10_000)
    busy.moves(rig, 61, minute = 6)
    rig.pass(1_000)
    busy.moves(rig, 62, minute = 7, items = 61)
    rig.pass(20_000)
    val lease = rig.engine.lease(busy.id)
    rig.pass(1)
    assertEquals(61L, busy.asks.last(), "the tap asks from where the copy ends")
    rig.pass(100)
    assertEquals(62, rig.newestShown(lease))
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun aThreadTheUserPutAwayOrBroughtBackCountsAsSuchBeforeTheHostKnows() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val settled = rig.listed("settled", minute = 5)
    val hidden = rig.listed("hidden", minute = 4)
    val back = rig.listed("back", minute = 3, settled = true)
    rig.start()
    rig.pass(10_000)
    assertEquals(setOf("t1", "settled", "hidden"), rig.asked().toSet())
    fun override(to: SettledOverride) = RowEffect.Change { it.copy(settledOverride = to) }
    val mine =
      listOf(
        RowPatch(settled.id, override(SettledOverride.Settled), sequence = null),
        RowPatch(hidden.id, RowEffect.Hide, sequence = null),
        RowPatch(back.id, override(SettledOverride.Active), sequence = null),
      )
    rig.engine.rowPatches { mine }
    rig.pass(100)
    for (thread in rig.threads.values) thread.asks.clear()
    settled.moves(rig, 61, minute = 6)
    hidden.moves(rig, 62, minute = 7)
    rig.pass(10_000)
    assertEquals(listOf("back"), rig.asked())
    rig.assertQuiet()
  }
}
