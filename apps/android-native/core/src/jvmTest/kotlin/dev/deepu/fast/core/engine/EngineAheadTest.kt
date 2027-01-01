package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.persist.CacheBudget
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.assertSameThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

  private suspend fun EngineRig.stored(thread: HostThread): Boolean = storage.cache.manifest(owner, thread.id) != null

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
  fun onlyTheTwelveLikeliestActiveThreadsAreReadOnce() = runTest {
    val rig = rig()
    val order = ArrayList<String>()
    rig.thread(lifecycle, 60)
    rig.listed("asks", minute = 2, asks = true)
    rig.listed("settled", minute = 9, settled = true)
    rig.listed("recent", minute = 59)
    for (index in 1..30) rig.listed("a$index", minute = 50 - index)
    for (thread in rig.threads.values) thread.answerSubscribe = { order += thread.id.value; false }
    rig.start()
    rig.pass(10_000)
    assertEquals(listOf("asks", "recent", "a1", "a2", "a3"), order.take(5))
    assertEquals(listOf("asks", "recent") + (1..10).map { "a$it" }, order)
    rig.pass(120_000)
    assertEquals(order.toSet().size, order.size, "nothing moved, so nothing is asked again")
    rig.assertQuiet()
  }

  @Test
  fun afterTheLikelyThreadsComeTheOnesThatCallForTheUserThenTheRest() = runTest {
    val rig = rig(AheadLimits(likely = 1))
    val order = ArrayList<String>()
    rig.thread(lifecycle, 60)
    rig.listed("recent", minute = 59)
    rig.listed("rest", minute = 58)
    rig.listed("works", minute = 56, status = "running")
    for (thread in rig.threads.values) thread.answerSubscribe = { order += thread.id.value; false }
    rig.start()
    rig.pass(5_000)
    assertEquals(listOf("recent", "works", "rest"), order.take(3))
    rig.assertQuiet()
  }

  @Test
  fun aFreshListChecksRecentCachedThreadsBeforeFillingOldGaps() = runTest {
    val rig = rig(AheadLimits(threads = 32))
    rig.thread(lifecycle, 60)
    val recent = List(3) { rig.listed("recent-$it", minute = 50 - it) }
    rig.start()
    rig.pass(5_000)
    for (thread in recent) {
      assertTrue(rig.stored(thread))
      thread.happened += renamed(lifecycle.event(61), thread.id.value)
    }

    val cold = List(24) { rig.thread(lifecycle, 60, ThreadId("cold-$it")) }
    val order = ArrayList<String>()
    for (thread in recent + cold) thread.answerSubscribe = { order += thread.id.value; false }
    val before = rig.shell.snapshot.obj("snapshot")!!
    val rows = (before.getValue("threads") as JsonArray) + (recent + cold).mapIndexed { index, thread -> row(thread.id.value, 61, minute = 59 - index).getValue("thread") }
    rig.shell.snapshot = JsonObject(rig.shell.snapshot + ("snapshot" to JsonObject(before + mapOf("snapshotSequence" to JsonPrimitive(61), "threads" to JsonArray(rows)))))
    rig.shell.happened.clear()
    rig.shell.resume = { stream, _ -> stream.emit(listOf(rig.shell.snapshot, rig.shell.marker())) }
    rig.restart()
    rig.pass(5_000)
    assertEquals(recent.map { it.id.value }, order.take(recent.size))
    assertEquals(cold.map { it.id.value }.toSet(), order.drop(recent.size).toSet())
    for (thread in recent) assertEquals(61, rig.storage.cache.manifest(rig.owner, thread.id)?.seq)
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
  fun touchesNeverStopAReadAndATapOnThatThreadTakesTheAnswerOnItsWay() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val slow = rig.listed("a", minute = 59)
    val answer = slow.isHeldBack()
    rig.start()
    rig.pass(1_000)
    repeat(10) {
      checkNotNull(rig.ahead).touched()
      rig.pass(16)
    }
    assertEquals(1, slow.openStreams)
    rig.engine.prefetch(slow.id)
    rig.pass(100)
    val lease = rig.engine.lease(slow.id)
    answer()
    rig.pass(100)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, slow.asks.size)
    assertEquals(1, slow.openStreams, "and its stream is now the thread's own")
    rig.assertQuiet()
  }

  @Test
  fun aHostThatDoesNotAnswerIsAskedForFewerAndFewerThreadsAndForAllOfThemOnceItDoes() = runTest {
    val rig = rig(AheadLimits(threads = 24))
    rig.thread(lifecycle, 60)
    for (index in 1..20) rig.listed("a$index", minute = 50 - index)
    for (thread in rig.threads.values) thread.answers = false
    rig.start()
    rig.pass(2_900)
    assertEquals(2, rig.asked().size, "two at a time")
    rig.pass(57_000)
    assertTrue(rig.asked().size <= 10, "${rig.asked().size} in the first minute")
    for (thread in rig.threads.values) thread.answers = true
    rig.pass(120_000)
    for (thread in rig.threads.values) assertNotNull(rig.storage.cache.manifest(rig.owner, thread.id)?.seq, thread.id.value)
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
  fun aCacheTooSmallForAllKeepsTheLikeliestAndTheQueueStopsUntilTheUserOpensOne() = runTest {
    val rig = rig()
    rig.budget = CacheBudget(maxThreads = 7)
    rig.thread(lifecycle, 60)
    val likely = List(5) { rig.listed("likely$it", minute = 59 - it) }
    val working = List(4) { rig.listed("works$it", minute = 40 - it, status = "running") }
    for (index in 1..20) rig.listed("rest$index", minute = 30 - index)
    rig.start()
    rig.pass(60_000)
    assertEquals(likely, likely.filter { rig.stored(it) })
    assertEquals(working.take(2), working.filter { rig.stored(it) }, "then the likeliest of the others")
    val before = rig.asked()
    assertTrue(before.size <= 11, "nothing is started once a copy was dropped: $before")
    val dropped = working.first { !rig.stored(it) && it.asks.isNotEmpty() }
    repeat(5) { minute ->
      dropped.moves(rig, 61L + minute, minute = 41 + minute, status = "running")
      rig.pass(65_000)
    }
    assertEquals(before, rig.asked(), "a copy the cache has no room for is not fetched again")
    for (sequence in 66L..69L) dropped.happened += renamed(lifecycle.event(sequence), dropped.id.value)
    dropped.moves(rig, 70, minute = 46, status = "running", asks = true)
    rig.pass(65_000)
    assertTrue(rig.stored(dropped), "one that starts waiting for the user has its room before the tap")
    dropped.moves(rig, 71, minute = 47, status = "running")
    rig.pass(65_000)
    assertEquals(71, rig.storage.cache.manifest(rig.owner, dropped.id)?.seq, "back at its old place its copy is kept as new as the list")
    val lost = working.first { !rig.stored(it) && it.asks.isNotEmpty() }
    rig.engine.lease(lost.id).also { rig.pass(3_000) }.release()
    rig.pass(3_000)
    assertTrue(rig.stored(lost), "one the user opened has its room")
    rig.assertQuiet()
  }

  @Test
  fun aNewCopyDoesNotPushOutAThreadTheUserOpenedThisWeek() = runTest {
    val rig = rig()
    rig.budget = CacheBudget(maxThreads = 3)
    rig.wallAheadMs = 30 * DAY_MS
    val opened = rig.thread(lifecycle, 60)
    rig.start()
    rig.engine.lease(opened.id).also { rig.pass(3_000) }.release()
    rig.wallAheadMs += 6 * DAY_MS
    for (index in 1..6) rig.shell.happen(row("a$index", rig.nextRow, minute = 50 - index)).also { rig.thread(lifecycle, 60, ThreadId("a$index")) }
    rig.pass(60_000)
    assertTrue(rig.stored(opened))
    rig.assertQuiet()
  }

  @Test
  fun aTapOnABackgroundReadShowsTheNewestAndThenAWholeAnswerSettlesASubagentNoEventSettled() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val parent = rig.listed("a", minute = 5)
    parent.startsSubagent()
    rig.start()
    rig.pass(8_000)
    parent.settlesUnseen()
    parent.asks.clear()
    parent.answerSubscribe = { stream ->
      parent.answerSubscribe = null
      stream.open
    }
    parent.happened += renamed(lifecycle.event(63), "a")
    rig.shell.happen(row("a", 63, minute = 6))
    rig.pass(1_000)
    assertEquals(listOf<Long?>(62), parent.asks, "read in the background from where its copy ends")
    val lease = rig.engine.lease(parent.id)
    val models = rig.models(lease)
    rig.pass(100)
    assertEquals(1, parent.asks.size)
    parent.inject(renamed(lifecycle.event(63), "a"), HostWire.threadSynchronized)
    rig.pass(1_000)
    models.assertSubagentSettlesInPlace()
    assertEquals(listOf<Long?>(62, null), parent.asks)
    assertSameThread(parent.expected(), lease.view.value.live())
    rig.assertQuiet()
  }

  @Test
  fun aBackgroundReadOfAThreadWithASubagentStaysACatchUp() = runTest {
    val rig = rig()
    rig.thread(lifecycle, 60)
    val parent = rig.listed("a", minute = 5)
    parent.startsSubagent()
    rig.start()
    rig.pass(8_000)
    parent.moves(rig, 63, minute = 6)
    rig.pass(8_000)
    assertEquals(listOf<Long?>(null, 62), parent.asks)
    assertEquals(63, rig.storage.cache.manifest(rig.owner, parent.id)?.seq)
    rig.assertQuiet()
  }

  @Test
  fun eachHostReadsTwoAtATimeAndATouchLeavesOneOnBoth() = runTest {
    val first = rig()
    val second = EngineRig(this, env = "e2").also { it.ahead = first.ahead }
    val both = listOf(first, second)
    for (rig in both) {
      rig.thread(lifecycle, 60)
      for (index in 1..5) rig.listed("a$index", minute = 50 - index)
      for (thread in rig.threads.values) thread.isHeldBack()
      rig.start()
    }
    first.pass(1_000)
    assertEquals(listOf(2, 2), both.map { rig -> rig.threads.values.sumOf { it.openStreams } })
    for (rig in both) rig.engine.close()

    checkNotNull(first.ahead).touched()
    for (rig in both) {
      for (thread in rig.threads.values) thread.isHeldBack()
      rig.open()
    }
    first.pass(200)
    assertEquals(listOf(1, 1), both.map { rig -> rig.threads.values.sumOf { it.openStreams } })
    for (rig in both) rig.assertQuiet()
  }

  @Test
  fun theQueueGoesOnByItselfOnceNothingIsInItsWay() = runTest {
    class Way(val name: String, val metered: Boolean = false, val blocks: EngineRig.() -> (() -> Unit))
    val ways =
      listOf(
        Way("Wi-Fi after metered data", metered = true) { { checkNotNull(ahead).metered(false).also { engine.networkKnown() } } },
        Way("the stored copies known late") { disk.holding = true; { disk.release() } },
        Way("the user left a thread that was still on its way") {
          threads.getValue("t1").answers = false
          val lease = engine.lease(ThreadId("t1"));
          { lease.release() }
        },
      )
    for (way in ways) {
      val rig = rig(metered = way.metered)
      rig.thread(lifecycle, 60)
      val others = List(6) { rig.listed("a$it", minute = 50 - it) }
      rig.start()
      val clear = way.blocks(rig)
      rig.pass(20_000)
      val before = others.count { it.asks.isNotEmpty() }
      assertTrue(before < 4, "${way.name}: $before asked while it is in the way")
      clear()
      rig.pass(5_000)
      assertEquals(6, others.count { it.asks.isNotEmpty() }, way.name)
      rig.assertQuiet()
      rig.engine.close()
    }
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
  fun aThreadThatOtherOpensKeepStoppingWaitsLongerEachTime() = runTest {
    for ((metered, most) in listOf(false to 10, true to 6)) {
      val rig = rig(metered = metered)
      val other = rig.thread(lifecycle, 60)
      val slow = rig.listed("slow", minute = 9).also { it.answers = false }
      rig.start()
      repeat(200) {
        rig.pass(2_800)
        val lease = rig.engine.lease(other.id)
        rig.pass(100)
        lease.release()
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
    val slow = rig.listed("a", minute = 5).also { it.isHeldBack() }
    rig.start()
    rig.pass(1_000)
    rig.engine.prefetch(slow.id)
    rig.pass(1)
    val before = rig.pool.ran
    repeat(120) {
      checkNotNull(rig.ahead).touched()
      rig.pass(8)
    }
    assertTrue(rig.pool.ran - before < 30, "${rig.pool.ran - before} pieces of work for 120 frames")
    rig.engine.cancelPrefetch(slow.id)
    rig.pass(1)
    assertEquals(1, slow.openStreams, "a finger that slid off the row leaves the read alone")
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

  private companion object {
    const val DAY_MS = 24 * 3_600_000L
  }
}
