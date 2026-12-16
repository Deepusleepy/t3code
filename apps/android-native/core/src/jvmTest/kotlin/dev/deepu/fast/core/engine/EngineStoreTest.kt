package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineStoreTest {
  private val lifecycle = Trace("lifecycle")
  private val window = Trace("window")

  private fun rows(view: ThreadView): List<String> = view.live().timeline.refs().map { it.item.value }

  @Test
  fun aFillThatComesBackAfterItsBaseWasReplacedIsDroppedAndReportedAndTheNextOneMergesWithinFiveWrites() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(window, through = 90, shaped = true)
    rig.pages = { request ->
      assertTrue(request.url.contains("/api/orchestration/threads/t1/history?cursor=cursor-1&view=activity"), request.url)
      assertTrue(request.headers.any { it.first == SubscribeWire.PROTOCOL_HEADER })
      HttpResponse(200, window.page("cursor-1"))
    }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val before = lease.view.value.live()
    assertEquals("cursor-1", before.timeline.olderCursor)

    val gate = CompletableDeferred<Unit>()
    rig.fills.gate = gate
    lease.loadOlder()
    lease.loadOlder()
    rig.pass(100)
    assertEquals(LoadState.Loading, lease.view.value.live().timeline.olderLoad)
    assertEquals(1, rig.fills.asked)
    thread.replays = false
    rig.host.killAll()
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(listOf<Long?>(null, 90), thread.asks)
    thread.replays = true
    gate.complete(Unit)
    rig.fills.gate = null
    rig.pass(1_000)
    assertEquals(listOf<StreamFault>(StreamFault.StaleFill("cursor-1")), rig.faultsOf(T1))
    assertEquals(rows(lease.view.value), before.timeline.refs().map { it.item.value })
    assertEquals(LoadState.Idle, lease.view.value.live().timeline.olderLoad)
    assertEquals("cursor-1", lease.view.value.live().timeline.olderCursor)

    rig.background()
    rig.pass(1_000)
    rig.foreground()
    rig.pass(1_000)
    val writes = rig.driver.writes
    lease.loadOlder()
    rig.pass(2_000)
    rig.background()
    rig.pass(1_000)
    val merged = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(thread.expected(), decodePage(window.page("cursor-1")), "cursor-1")).state
    assertSameThread(merged, lease.view.value.live())
    assertEquals(listOf("i-parent", "i-old-user", "i-old-agent", "i-old-command"), rows(lease.view.value).take(4))
    assertNull(lease.view.value.live().timeline.olderCursor)
    assertEquals(2, rig.fills.asked)
    assertTrue(rig.driver.writes - writes in 1..5, "a fill took ${rig.driver.writes - writes} writes")
    rig.restart()
    val again = rig.engine.lease(T1)
    rig.pass(2_000)
    assertSameThread(merged, again.view.value.live())
    rig.assertQuiet()
  }

  @Test
  fun aFillTheHostCannotServeFailsVisiblyAndCanBeAskedForAgain() = runTest {
    val rig = EngineRig(this)
    rig.thread(window, through = 90, shaped = true)
    var broken = true
    rig.pages = { if (broken) HttpResponse(500, "") else HttpResponse(200, window.page("cursor-1")) }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    lease.loadOlder()
    rig.pass(1_000)
    assertIs<LoadState.Failed>(lease.view.value.live().timeline.olderLoad, "${rig.faults} ${rig.errors} ${rig.fills.asked}")
    assertIs<StreamFault.FillFailed>(rig.faultsOf(T1).single())
    broken = false
    lease.loadOlder()
    rig.pass(1_000)
    assertEquals(LoadState.Idle, lease.view.value.live().timeline.olderLoad)
    assertTrue("i-old-user" in rows(lease.view.value))
    rig.assertQuiet()
  }

  @Test
  fun aBaseEncodedBeforeADeletionAndWrittenAfterItCannotBringTheThreadBack() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.decode.holding = true
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    thread.happen(lifecycle.event(123))
    rig.pass(1_000)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    val writes = rig.driver.writes
    rig.decode.release()
    rig.pass(2_000)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    assertNull(rig.storage.cache.paint(rig.owner, T1))
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
    assertEquals(writes, rig.driver.writes)
    rig.restart()
    val again = rig.engine.lease(T1)
    val views = ArrayList<ThreadView>()
    repeat(40) {
      rig.pass(5)
      views += again.view.value
    }
    assertTrue(views.none { it.source == ViewSource.Paint })
    assertNull(thread.asks.last())
    assertEquals(Freshness.Deleted, again.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun aCloseWhileAThreadBaseIsStillEncodingWaitsForItToReachTheCache() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.decode.holding = true
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq, "the base is still encoding")
    val closed = backgroundScope.launch { rig.engine.close() }
    rig.pass(100)
    assertFalse(closed.isCompleted, "a clean close waits for the base on its way")
    rig.decode.release()
    rig.pass(100)
    assertTrue(closed.isCompleted)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
  }

  @Test
  fun aCloseQueuedBehindAChangeInTheSameTurnStoresThatChange() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.owners.holding = true
    thread.happen(lifecycle.event(75))
    rig.pass(50)
    val closed = backgroundScope.launch { rig.engine.close() }
    rig.testRunCurrent()
    rig.owners.release()
    rig.pass(1_000)
    assertTrue(closed.isCompleted)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq, "the change handled in the close's turn is stored")
  }

  @Test
  fun aFlushQueuedBehindAChangeInTheSameTurnStoresThatChange() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.owners.holding = true
    thread.happen(lifecycle.event(75))
    rig.pass(50)
    rig.background()
    rig.testRunCurrent()
    rig.owners.release()
    rig.testRunCurrent()
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq, "going behind stores the change handled in the flush's turn, without waiting for quiet")
  }

  @Test
  fun aSecondCloseWaitsForTheWritesOfTheFirst() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.decode.holding = true
    val first = backgroundScope.launch { rig.engine.close() }
    rig.pass(100)
    val second = backgroundScope.launch { rig.engine.close() }
    rig.pass(100)
    assertFalse(second.isCompleted, "the second close waits for the first one's base")
    rig.decode.release()
    rig.pass(100)
    assertTrue(first.isCompleted)
    assertTrue(second.isCompleted)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
  }

  @Test
  fun aFarPageDroppedUnderMemoryPressureComesBackWholeWhenItIsAskedForAgain() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(maxModelBytes = 1, minThreadBytes = 0)
    val thread = rig.thread(window, through = 90, shaped = true)
    rig.pages = { HttpResponse(200, window.page("cursor-1")) }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val views = rig.watch(lease) as ArrayList<ThreadView>
    fun fill() {
      lease.loadOlder()
      rig.pass(200)
    }
    fill()
    val first = assertNotNull(views.firstOrNull { it.live().timeline.pages.size == 2 }, "the page was never merged").live()
    val dropped = lease.view.value.live()
    assertEquals(1, dropped.timeline.pages.size)
    assertEquals("cursor-1", dropped.timeline.olderCursor)
    assertNull(dropped.items["i-old-user"])
    assertNull(dropped.messages["m-old"])
    assertNull(dropped.deps.inherited["i-parent"])
    assertNotNull(dropped.items["i-input"] ?: dropped.requests.toMap().values.firstOrNull())
    views.clear()
    fill()
    val second = assertNotNull(views.firstOrNull { it.live().timeline.pages.size == 2 }).live()
    assertSameThread(first, second)
    assertEquals(listOf<Long?>(null), thread.asks)
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aPageHoldingARowItsReplyNeverCarriedIsKeptAndTheWindowIsAskedForAfreshInsteadOfLosingTheRow() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(maxModelBytes = 1, minThreadBytes = 0)
    val thread = rig.thread(window, through = 90, shaped = true)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val held = lease.view.value.live().timeline.refs()
    assertEquals("i-parent", held[0].item.value)
    assertTrue(held[1].isLocal && held[1].source == T1)
    val plain = json(window.page("stale-cursor"))
    val entries = (plain.getValue("items") as JsonArray).drop(1)
    val shared = json(entries.last().toString().replace("i-old-command", held[1].item.value).replace("\"position\":3", "\"position\":4"))
    rig.pages = { HttpResponse(200, JsonObject(plain + ("items" to JsonArray(entries + shared))).toString()) }
    val views = rig.watch(lease)
    lease.loadOlder()
    rig.pass(400)
    val merged = assertNotNull(views.firstOrNull { it.live().timeline.pages.size == 2 }, "the page was never merged").live()
    assertEquals(listOf("i-parent", "i-old-user", "i-old-agent", "i-old-command"), merged.timeline.pages[0].refs.map { it.item.value })
    assertNull(merged.timeline.pages[0].cursor)
    assertNull(Residency.dropFarPage(merged))
    assertTrue(views.all { "i-parent" in rows(it) && it.live().deps.inherited["i-parent"] != null }, "the inherited parent was lost")
    assertEquals(listOf<Long?>(null, null), thread.asks)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun recentlyViewedThreadsStaySubscribedForAWhileAndLeaveLeastRecentFirstPastTheBound() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(maxResident = 2, retainedMs = 10_000)
    val a = rig.thread(lifecycle, through = 60, id = ThreadId("ta"))
    val b = rig.thread(lifecycle, through = 60, id = ThreadId("tb"))
    val c = rig.thread(lifecycle, through = 60, id = ThreadId("tc"))
    rig.start()
    val first = rig.engine.lease(a.id)
    rig.pass(1_000)
    first.release()
    rig.pass(1_000)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, a.id)?.seq)
    val second = rig.engine.lease(b.id)
    rig.pass(1_000)
    assertEquals(listOf(1, 1), listOf(a.openStreams, b.openStreams))
    second.release()
    rig.pass(1_000)
    val third = rig.engine.lease(c.id)
    rig.pass(1_000)
    assertEquals(listOf(0, 1, 1), listOf(a.openStreams, b.openStreams, c.openStreams))
    assertEquals(IntentRefusal.NotCurrent, assertIs<IntentResult.Refused>(first.submit(ThreadIntent.Stop(dev.deepu.fast.core.RunId("r1")))).reason)

    b.happen(json(lifecycle.event(61).toString().replace("\"t1\"", "\"tb\"")))
    rig.pass(100)
    val back = rig.engine.lease(b.id)
    rig.testRunCurrent()
    assertEquals(Freshness.Current, back.view.value.freshness)
    assertSameThread(b.expected(), back.view.value.live())
    assertEquals(1, b.asks.size)
    back.release()
    rig.pass(9_000)
    assertEquals(1, b.openStreams)
    rig.pass(2_000)
    assertEquals(0, b.openStreams)
    assertEquals(61, rig.storage.cache.manifest(rig.owner, b.id)?.seq)

    val reopened = rig.engine.lease(a.id)
    rig.pass(1_000)
    assertEquals(listOf<Long?>(null, 60), a.asks)
    assertEquals(Freshness.Current, reopened.view.value.freshness)
    val also = rig.engine.lease(b.id)
    rig.pass(1_000)
    assertEquals(listOf(1, 1, 1), listOf(a.openStreams, b.openStreams, c.openStreams))
    assertEquals(Freshness.Current, also.view.value.freshness)
    assertEquals(Freshness.Current, third.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun aThreadLetGoBeforeAnyFrameOfItWasDrawnLeavesMemoryAtOnceAndADrawnOneStays() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 10_000)
    val glanced = rig.thread(lifecycle, through = 60, id = ThreadId("ta"))
    val read = rig.thread(lifecycle, through = 60, id = ThreadId("tb"))
    rig.start()
    val pressed = assertNotNull(rig.engine.open(glanced.id))
    val opened = rig.engine.lease(read.id)
    rig.pass(1_000)
    assertEquals(listOf(1, 1), listOf(glanced.openStreams, read.openStreams))
    pressed.release()
    opened.release()
    rig.pass(100)
    assertEquals(listOf(0, 1), listOf(glanced.openStreams, read.openStreams))
    assertEquals(60, rig.storage.cache.manifest(rig.owner, glanced.id)?.seq)
    rig.assertQuiet()
  }

  @Test
  fun afterAGapInTheStoreEventsTheManifestsAreReadAgainBeforeAnythingIsResumedFromThem() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    rig.engine.lease(T1).also { rig.pass(1_000) }.release()
    rig.restart()
    rig.pass(1_000)
    withConnection(rig.temp.paths.cache) { connection -> connection.prepare("DELETE FROM thread_meta").use { it.step() } }
    rig.storage.cacheEvents.emit(CacheEvent.Lagged)
    rig.pass(100)
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(listOf<Long?>(null, null), thread.asks)
    assertTrue(rig.faults.isEmpty())
    assertSameThread(thread.expected(), lease.view.value.live())
    rig.assertQuiet()
  }

  @Test
  fun aWriteThatFailsLeavesTheThreadUnwrittenUntilTheNextMomentItIsStored() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.driver.failNextWrite = java.io.IOException("disk full")
    thread.happen(lifecycle.event(61))
    rig.pass(2_000)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    assertSameThread(thread.expected(), lease.view.value.live())
    rig.background()
    rig.pass(1_000)
    assertEquals(61, rig.storage.cache.manifest(rig.owner, T1)?.seq)
  }
}
