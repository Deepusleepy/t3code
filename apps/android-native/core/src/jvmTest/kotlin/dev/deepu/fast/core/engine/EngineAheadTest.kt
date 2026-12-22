package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.persist.manifest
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineAheadTest {
  private val lifecycle = Trace("lifecycle")

  private fun TestScope.rig(limits: AheadLimits = AheadLimits(), metered: Boolean = false): EngineRig =
    EngineRig(this).also { rig ->
      rig.ahead = AheadLane({ testScheduler.currentTime }, limits).also { it.metered(metered) }
      rig.host.onClientWrite = { frame -> if ("thread.visit" in frame) visits++ }
    }

  private var visits = 0

  private val EngineRig.nextRow: Long
    get() = Golden.values("shell/snapshot").first().obj("snapshot")!!.long("snapshotSequence")!! + 1 + shell.happened.size

  private fun row(id: String, sequence: Long, minute: Int, status: String = "idle", asks: Boolean = false, settled: Boolean = false): JsonObject {
    val golden = Golden.values("shell/thread-updated").first()
    val thread = golden["thread"] as JsonObject
    val at = "2026-12-15T09:${minute.toString().padStart(2, '0')}:00.000Z"
    val changed =
      thread +
        mapOf(
          "id" to JsonPrimitive(id),
          "status" to JsonPrimitive(status),
          "updatedAt" to JsonPrimitive(at),
          "settledAt" to if (settled) JsonPrimitive(at) else JsonNull,
          "pendingRuntimeRequest" to if (asks) thread.getValue("pendingRuntimeRequest") else JsonNull,
        )
    return JsonObject(golden + ("thread" to JsonObject(changed))).at(sequence)
  }

  private fun EngineRig.listed(id: String, minute: Int, status: String = "idle", asks: Boolean = false, settled: Boolean = false): HostThread {
    shell.happened += row(id, nextRow, minute, status, asks, settled)
    return thread(lifecycle, 60, ThreadId(id))
  }

  private fun HostThread.moves(rig: EngineRig, sequence: Long, minute: Int, status: String = "idle", tellsThread: Boolean = true) {
    val event = json(lifecycle.event(sequence).toString().replace("\"t1\"", "\"${id.value}\""))
    if (tellsThread) happen(event) else happened += event
    rig.shell.happen(row(id.value, sequence, minute, status))
  }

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
    moved.happened += json(lifecycle.event(61).toString().replace("\"t1\"", "\"moved\""))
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
      rig.engine.touched()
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
}
