package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.persist.paint
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.Residents
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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
    rig.foreground()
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
  fun aCloseOrAFlushQueuedBehindAChangeInTheSameTurnStoresThatChange() = runTest {
    for (closes in listOf(true, false)) {
      val rig = EngineRig(this)
      val thread = rig.thread(lifecycle, through = 74)
      rig.start()
      rig.engine.lease(T1)
      rig.pass(2_000)
      assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
      rig.owners.holding = true
      thread.happen(lifecycle.event(75))
      rig.pass(50)
      val closed = if (closes) backgroundScope.launch { rig.engine.close() } else null.also { rig.background() }
      rig.testRunCurrent()
      rig.owners.release()
      if (closes) rig.pass(1_000) else rig.testRunCurrent()
      assertTrue(closed?.isCompleted ?: true)
      assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq, if (closes) "the change handled in the close's turn is stored" else "going behind stores it without waiting for quiet")
      if (!closes) rig.engine.close()
    }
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
    assertNull(Residency.dropFarPages(merged, 0L))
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
    assertEquals(Refusal.NotCurrent, assertIs<IntentResult.Refused>(first.submit(ThreadIntent.Stop(dev.deepu.fast.core.RunId("r1")))).reason)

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

  @Test
  fun aLargeParseFinishingWhileRetainedDoesNotStallAParseAfterReopening() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 60_000)
    val threadId = ThreadId(HeavyThread.THREAD)
    val largeA = "# First\n\n" + "Alpha paragraph sentence for lane parse testing.\n\n".repeat(200)
    val largeB = "# Second\n\n" + "Beta paragraph sentence for lane parse testing.\n\n".repeat(200)
    val base = HeavyThread.conversation(30)
    val projection = base.getValue("projection") as JsonObject
    val asstIds =
      (projection.getValue("messages") as JsonArray)
        .map { it as JsonObject }
        .filter { (it["role"] as? JsonPrimitive)?.content == "assistant" }
        .map { (it["id"] as JsonPrimitive).content }
    val msgA = asstIds[1]
    val msgB = asstIds[27]
    fun replaceAssistant(list: JsonArray, targetMsg: String, text: String): JsonArray =
      JsonArray(
        list.map { element ->
          val obj = element as JsonObject
          if ((obj["messageId"] as? JsonPrimitive)?.content == targetMsg || (obj["id"] as? JsonPrimitive)?.content == targetMsg) {
            JsonObject(obj + ("text" to JsonPrimitive(text)))
          } else obj
        }
      )
    fun replaceVisible(list: JsonArray, targetMsg: String, text: String): JsonArray =
      JsonArray(
        list.map { element ->
          val obj = element as JsonObject
          val item = obj["item"] as? JsonObject
          if ((item?.get("messageId") as? JsonPrimitive)?.content == targetMsg) {
            JsonObject(obj + ("item" to JsonObject(item + ("text" to JsonPrimitive(text)))))
          } else obj
        }
      )
    val messages = replaceAssistant(replaceAssistant(projection.getValue("messages") as JsonArray, msgA, largeA), msgB, largeB)
    val items = replaceAssistant(replaceAssistant(projection.getValue("turnItems") as JsonArray, msgA, largeA), msgB, largeB)
    val visible = replaceVisible(replaceVisible(projection.getValue("visibleTurnItems") as JsonArray, msgA, largeA), msgB, largeB)
    val snapshot = JsonObject(base + ("projection" to JsonObject(projection + ("messages" to messages) + ("turnItems" to items) + ("visibleTurnItems" to visible))))
    rig.threads[threadId.value] = HostThread(threadId, snapshot)
    rig.start()
    val first = rig.engine.lease(threadId)
    rig.pass(2_000)
    assertEquals(Freshness.Current, first.view.value.freshness)
    val rows = first.model.value.rows
    val idxA = rows.indexOfFirst { it.key == msgA }
    val idxB = rows.indexOfFirst { it.key == msgB }
    assertTrue(idxA >= 0 && idxB >= 0)
    rig.decode.holding = true
    first.viewport(rows[idxA].key, rows[idxA + 1].key)
    rig.pass(100)
    assertNull((first.model.value.rows[idxA] as AssistantMessageRow).blocks, "large row A waits on the decode lane")
    first.presented(first.model.value)
    rig.pass(100)
    first.release()
    rig.pass(100)
    rig.decode.release()
    rig.pass(500)
    val reopened = rig.engine.lease(threadId)
    rig.pass(200)
    reopened.viewport(rows[idxB].key, rows[idxB + 1].key)
    rig.pass(500)
    val rowB = reopened.model.value.rows[idxB] as AssistantMessageRow
    assertNotNull(rowB.blocks, "reopening and scrolling to another large row must not stall on an abandoned lane slot")
    reopened.release()
    rig.assertQuiet()
  }

  @Test
  fun retainingAThreadTrimsPublishedBlocksReportsFewerBytesAndReopensUnchangedWithoutDeriving() = runTest {
    val rig = EngineRig(this)
    val bounds = EngineBounds(retainedMs = 60_000)
    val residents = Residents(bounds) {}
    rig.bounds = bounds
    rig.residents = residents
    val threadId = ThreadId(HeavyThread.THREAD)
    val snapshot = richConversation()
    val projection = snapshot.getValue("projection") as JsonObject
    val runs =
      JsonArray(
        (projection.getValue("runs") as JsonArray).map { element ->
          val obj = element as JsonObject
          JsonObject(obj + ("status" to JsonPrimitive("completed")))
        }
      )
    rig.threads[threadId.value] = HostThread(threadId, JsonObject(snapshot + ("projection" to JsonObject(projection + ("runs" to runs)))))
    rig.start()
    val first = rig.engine.lease(threadId)
    rig.pass(2_000)
    val rows = first.model.value.rows
    first.viewport(rows[0].key, rows[rows.lastIndex].key)
    rig.pass(500)
    val parsedBefore = first.model.value.rows.count { it is AssistantMessageRow && it.blocks != null }
    assertTrue(parsedBefore > 8, "foreground window must parse more than the retained 8-row cap, got $parsedBefore")
    first.presented(first.model.value)
    rig.pass(100)
    val derivesBefore = first.presenterWork.first
    val reportedBefore = residents.bytes
    first.release()
    rig.pass(500)
    val owner = rig.engine.owners.single()
    val parsedWhileRetained = owner.model.value.rows.count { it is AssistantMessageRow && it.blocks != null }
    assertTrue(parsedWhileRetained <= 8, "retained published model must trim blocks to <= 8 rows, still held $parsedWhileRetained")
    assertTrue(residents.bytes < reportedBefore, "retaining must report lower bytes to Residents: before=$reportedBefore after=${residents.bytes}")
    val reopened = rig.engine.lease(threadId)
    rig.pass(200)
    assertEquals(derivesBefore, reopened.presenterWork.first, "reopening an unchanged retained thread must do zero structural derives")
    reopened.release()
    rig.assertQuiet()
  }

  @Test
  fun retainingAfterCreditExhaustedDeltaPreservesStaleAndReopensWithNewestText() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 60_000)
    val threadId = ThreadId(HeavyThread.THREAD)
    val (snapshot, events) = longThread(rows = 20, thread = threadId)
    val host = HostThread(threadId, snapshot).also { it.happened += events }
    rig.threads[threadId.value] = host
    rig.start()
    val first = rig.engine.lease(threadId)
    rig.pass(2_000)
    assertEquals(Freshness.Current, first.view.value.freshness)
    val shown = first.model.value.rows
    val at = shown.indexOfFirst { it.key == "m2" }
    first.viewport(shown[maxOf(0, at - 1)].key, shown[minOf(shown.size - 1, at + 1)].key)
    rig.pass(100)
    first.presented(first.model.value)
    rig.pass(100)
    var sequence = first.view.value.live().cursor.value
    var text = first.view.value.live().messages["m2"]!!.text.toString()
    fun sendDelta(chunk: String) {
      host.happen(textDelta(++sequence, text.length, chunk))
      text += chunk
      rig.pass(100)
    }
    sendDelta("first ")
    sendDelta("second ")
    sendDelta("third-held")
    val beforeReleaseRow = first.model.value.rows.filterIsInstance<AssistantMessageRow>().single { it.messageId.value == "m2" }
    assertFalse(beforeReleaseRow.text.toString().endsWith("third-held"), "third delta waits behind exhausted patch credit")
    assertEquals(text, first.view.value.live().messages["m2"]!!.text.toString())
    rig.owners.holding = true
    first.release()
    rig.testRunCurrent()
    rig.owners.release()
    rig.pass(500)
    val reopened = rig.engine.lease(threadId)
    rig.pass(200)
    val reopenedRow = reopened.model.value.rows.filterIsInstance<AssistantMessageRow>().single { it.messageId.value == "m2" }
    assertEquals(text, reopenedRow.text.toString(), "reopening after retaining with pending dirty work must show the newest text")
    reopened.release()
    rig.assertQuiet()
  }

  @Test
  fun retainingAfterAnUnleasedCompletionDoesNotAttachTheNewCompletionProof() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 60_000)
    val visits = ArrayList<String>()
    val visitFrame = Regex("""\"type\":\"thread\.visit\",\"commandId\":\"[^\"]*\",\"threadId\":\"[^\"]*\",\"visitedAt\":\"([^\"]+)\"""")
    rig.host.onClientWrite = { frame -> visitFrame.findAll(frame).forEach { visits += it.groupValues[1] } }
    val threadId = ThreadId(HeavyThread.THREAD)
    val snapshot = richConversation()
    val host = HostThread(threadId, snapshot)
    rig.threads[threadId.value] = host
    rig.start()
    val first = rig.engine.lease(threadId)
    rig.pass(2_000)
    val rows = first.model.value.rows
    first.viewport(rows[0].key, rows[rows.lastIndex].key)
    rig.pass(500)
    assertTrue(first.model.value.rows.count { it is AssistantMessageRow && it.blocks != null } > 8)
    first.presented(first.model.value)
    rig.pass(500)
    assertEquals(1, visits.size, "initial view sends one visit")
    val initialProof = assertNotNull(first.model.value.proof)
    val later = "2026-12-15T09:30:00.000Z"
    val lastRun = ((snapshot.getValue("projection") as JsonObject).getValue("runs") as JsonArray).last() as JsonObject
    val nextSequence = snapshot.long("snapshotSequence")!! + 1
    val completion =
      lifecycle
        .event(73)
        .at(nextSequence)
        .replacing("event", "threadId", value = threadId.value)
        .replacing("event", "occurredAt", value = later)
        .replacing("event", "payload", "id", value = (lastRun["id"] as JsonPrimitive).content)
        .replacing("event", "payload", "threadId", value = threadId.value)
        .replacing("event", "payload", "ordinal", value = (lastRun["ordinal"] as JsonPrimitive).content.toLong())
        .replacing("event", "payload", "userMessageId", value = (lastRun["userMessageId"] as JsonPrimitive).content)
        .replacing("event", "payload", "completedAt", value = later)
    rig.turns.holding = true
    first.release()
    host.happen(completion)
    rig.pass(500)
    rig.turns.release()
    rig.pass(500)
    val owner = rig.engine.owners.single()
    assertTrue(owner.model.value.rows.count { it is AssistantMessageRow && it.blocks != null } <= 8, "retain trimmed blocks")
    val retainedProof = owner.model.value.proof
    val laterTs = Timestamp(java.time.Instant.parse(later).toEpochMilli())
    assertNotEquals(laterTs, retainedProof?.completedAt, "formatting-only retain must not attach the unseen completion proof")
    assertNotEquals(laterTs, retainedProof?.activityAt, "formatting-only retain must not attach the unseen activity proof")
    assertEquals(initialProof.completedRun, retainedProof?.completedRun)
    rig.owners.holding = true
    val reopened = rig.engine.lease(threadId)
    reopened.presented(reopened.model.value)
    rig.owners.release()
    rig.pass(1_000)
    assertFalse(later in visits, "drawing the stale retained model before Opened derives must not mark the unseen completion read: visits=$visits")
    reopened.presented(reopened.model.value)
    rig.pass(1_000)
    assertTrue(later in visits, "drawing the derived completion model marks the completion read: visits=$visits")
    reopened.release()
    rig.assertQuiet()
  }

  @Test
  fun aDeltaOnARetainedThreadSkipsLookupWorkAndDerivesOnReopen() = runTest {
    val rig = EngineRig(this)
    val bounds = EngineBounds(retainedMs = 60_000)
    val residents = Residents(bounds) {}
    rig.bounds = bounds
    rig.residents = residents
    val threadId = ThreadId(HeavyThread.THREAD)
    val snapshot = richConversation()
    val host = HostThread(threadId, snapshot)
    rig.threads[threadId.value] = host
    rig.start()
    val first = rig.engine.lease(threadId)
    rig.pass(2_000)
    val rows = first.model.value.rows
    first.viewport(rows[0].key, rows[rows.lastIndex].key)
    rig.pass(500)
    assertTrue(first.model.value.rows.count { it is AssistantMessageRow && it.blocks != null } > 8)
    first.presented(first.model.value)
    rig.pass(100)
    val derivesBefore = first.presenterWork.first
    val initialText = first.view.value.live().messages[HeavyThread.STREAMING_MESSAGE]!!.text.toString()
    var sequence = first.view.value.live().cursor.value
    first.release()
    rig.pass(500)
    val owner = rig.engine.owners.single()
    assertTrue(owner.model.value.rows.count { it is AssistantMessageRow && it.blocks != null } <= 8)
    assertEquals(0, owner.presenterLookupCount, "retaining drops foreground lookup maps")
    val chunk = " streamed-while-retained"
    host.happen(textDelta(++sequence, initialText.length, chunk, id = HeavyThread.STREAMING_MESSAGE, mirror = HeavyThread.STREAMING_ITEM))
    rig.pass(200)
    assertEquals(0, owner.presenterLookupCount, "a delta while retained must not rebuild foreground lookup maps")
    val reopened = rig.engine.lease(threadId)
    rig.pass(200)
    assertTrue(reopened.presenterWork.first > derivesBefore, "reopening after a retained delta must derive")
    val reopenedRow = reopened.model.value.rows.filterIsInstance<AssistantMessageRow>().single { it.messageId.value == HeavyThread.STREAMING_MESSAGE }
    assertEquals(initialText + chunk, reopenedRow.text.toString(), "reopened model must show the delta skipped while retained")
    reopened.release()
    rig.assertQuiet()
  }

  private fun richConversation(): JsonObject {
    val medium = "# Heading\n\n" + "Rich markdown paragraph with **bold** and `code()`. ".repeat(60)
    val base = HeavyThread.conversation(24)
    val projection = base.getValue("projection") as JsonObject
    fun fillText(list: JsonArray): JsonArray =
      JsonArray(
        list.map { element ->
          val obj = element as JsonObject
          val isAsst = (obj["role"] as? JsonPrimitive)?.content == "assistant" || (obj["type"] as? JsonPrimitive)?.content == "assistant_message"
          if (isAsst) JsonObject(obj + ("text" to JsonPrimitive(medium))) else obj
        }
      )
    val visible =
      JsonArray(
        (projection.getValue("visibleTurnItems") as JsonArray).map { element ->
          val obj = element as JsonObject
          val item = obj["item"] as? JsonObject
          if ((item?.get("type") as? JsonPrimitive)?.content == "assistant_message") {
            JsonObject(obj + ("item" to JsonObject(item + ("text" to JsonPrimitive(medium)))))
          } else obj
        }
      )
    return JsonObject(
      base +
        ("projection" to
          JsonObject(
            projection +
              ("messages" to fillText(projection.getValue("messages") as JsonArray)) +
              ("turnItems" to fillText(projection.getValue("turnItems") as JsonArray)) +
              ("visibleTurnItems" to visible)
          ))
    )
  }

  @Test
  fun onlyAPositiveNewShellDeletionPurgesEvenAClosedThread() = runTest {
    for (closed in listOf(false, true)) {
      val rig = EngineRig(this)
      rig.thread(lifecycle, through = 74)
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(2_000)
      if (closed) {
        lease.release()
        rig.pass(rig.bounds.retainedMs + 1_000)
      }
      val removal = Golden.values("shell/thread-removed").first()
      val deleted = JsonObject(removal + ("deleted" to JsonPrimitive(true)))
      rig.shell.happen(Golden.values("shell/thread-archived-move").first().at(51), removal.at(52), deleted.at(51))
      rig.pass(1_000)
      assertNotNull(rig.storage.cache.resumeBase(rig.owner, T1))
      rig.shell.happen(deleted.at(53))
      rig.pass(1_000)
      assertNull(rig.storage.cache.manifest(rig.owner, T1))
      assertNull(rig.storage.cache.paint(rig.owner, T1))
      assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
      if (!closed) {
        assertEquals(Freshness.Deleted, lease.view.value.freshness)
        assertNull(lease.view.value.state)
      }
      rig.assertQuiet()
    }
  }

  @Test
  fun aWriteAlreadyEncodingForTheOldLogCannotReplaceTheRestoredSnapshot() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    thread.current = lifecycle.snapshot.replacing("eventLogId", value = "old")
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.decode.holding = true
    rig.pass(2_000)
    thread.inject(lifecycle.snapshot.replacing("eventLogId", value = "restored"))
    rig.pass(100)
    assertEquals(40, lease.view.value.live().cursor.value)
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
    rig.decode.release()
    rig.pass(2_000)
    val manifest = assertNotNull(rig.storage.cache.manifests(rig.owner)[T1])
    assertEquals(40, manifest.seq)
    assertEquals("restored", manifest.eventLogId)
    rig.assertQuiet()
  }

  @Test
  fun aRestoredSnapshotKeepsTheBackgroundFlushInTheSameTurn() = checkRestoredLogFlush(scrolling = false)

  @Test
  fun aRestoredSnapshotKeepsTheBackgroundFlushWhileScrolling() = checkRestoredLogFlush(scrolling = true)

  private fun checkRestoredLogFlush(scrolling: Boolean) = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    thread.current = lifecycle.snapshot.replacing("eventLogId", value = "old")
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals("old", rig.storage.cache.manifest(rig.owner, T1)?.eventLogId)

    rig.host.latencyMs = 0
    rig.engine.setScrollActive(scrolling)
    rig.owners.holding = true
    thread.inject(lifecycle.snapshot.replacing("eventLogId", value = "restored"))
    rig.testRunCurrent()
    rig.background()
    rig.testRunCurrent()
    assertEquals(74, lease.view.value.live().cursor.value)
    rig.owners.release()
    rig.testRunCurrent()

    assertEquals(40, lease.view.value.live().cursor.value)
    val manifest = assertNotNull(rig.storage.cache.manifest(rig.owner, T1))
    assertEquals(40, manifest.seq)
    assertEquals("restored", manifest.eventLogId)
    rig.assertQuiet()
  }

  @Test
  fun historyCannotCrossAReconnectBeforeTheRestoredLogIsConfirmed() = runTest {
    for (inFlight in listOf(false, true)) {
      val rig = EngineRig(this)
      val thread = rig.thread(window, through = 90, shaped = true)
      thread.current = window.snapshot.replacing("eventLogId", value = "old")
      rig.pages = { HttpResponse(200, window.page("cursor-1")) }
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(2_000)
      val before = rows(lease.view.value)
      val gate = CompletableDeferred<Unit>()
      if (inFlight) {
        rig.fills.gate = gate
        lease.loadOlder()
        rig.pass(100)
        assertEquals(1, rig.fills.asked)
      }
      thread.answerSubscribe = { true }
      rig.host.killAll()
      rig.pass(1_000)
      if (inFlight) gate.complete(Unit) else lease.loadOlder()
      rig.pass(500)
      assertEquals(if (inFlight) 1 else 0, rig.fills.asked)
      assertEquals(before, rows(lease.view.value))
      assertEquals(LoadState.Idle, lease.view.value.live().timeline.olderLoad)
      thread.inject(window.snapshot.replacing("eventLogId", value = "restored"), HostWire.threadSynchronized)
      rig.pass(1_000)
      rig.fills.gate = null
      lease.loadOlder()
      rig.pass(1_000)
      assertTrue(rows(lease.view.value).size > before.size)
      rig.engine.close()
    }
  }

  private fun EngineRig.deleteFromShell() {
    shell.happen(JsonObject(Golden.values("shell/thread-removed").first() + ("deleted" to JsonPrimitive(true))).at(51))
  }

  @Test
  fun aDirtyRetiringReaderCannotRewriteHistoryAfterAShellDeletion() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.owners.holding = true
    rig.deleteFromShell()
    rig.pass(50)
    lease.release()
    rig.engine.trimMemory(MemoryPressure.Low)
    rig.pass(50)
    assertNull(rig.engine.threadView(T1))
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.owners.runNext()
    rig.pass(200)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    rig.owners.release()
    rig.pass(2_000)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    assertNull(rig.storage.cache.paint(rig.owner, T1))
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
  }

  @Test
  fun aShellDeletionClearsTheLastPictureEvenIfDetailAlreadyGaveUp() = runTest {
    val rig = EngineRig(this)
    rig.limits = StreamLimits(maxFaults = 2)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    thread.refusal = json("""{"_tag":"ThreadUnavailable"}""")
    thread.endStreams()
    rig.pass(60_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertNotNull(lease.view.value.state)
    rig.deleteFromShell()
    rig.pass(1_000)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    assertNull(lease.view.value.state)
    assertNull(rig.storage.cache.paint(rig.owner, T1))
  }

  @Test
  fun aHeavyThreadUsesTheCompressedBlobFormatOnJvm() {
    val heavy = decodeSnapshot(HeavyThread.plain().toString())
    assertEquals(0xB8, ModelBlobs.thread.encode(heavy).toByteArray().first().toInt() and 0xFF)
  }

  @Test
  fun scrollEndingDuringTheOwnersActiveReadDoesNotLoseTheOnlyIdleSignal() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)

    var active = true
    rig.scrollActive = {
      val sampled = active
      if (sampled) {
        active = false
        rig.turns.holding = true
        rig.engine.scrollIdle()
        rig.turns.runNext()
        rig.turns.release()
      }
      sampled
    }
    thread.happen(lifecycle.event(75))
    rig.pass(2_000)
    rig.assertQuiet()
    assertFalse(active)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
  }

  @Test
  fun queuedScrollIdleWaitsForTheNextIdleWhenScrollingRestarts() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    rig.engine.setScrollActive(true)
    thread.happen(lifecycle.event(75))
    rig.pass(2_000)
    assertTrue(rig.engine.owners.single().hasDeferredWrite)

    rig.owners.holding = true
    rig.engine.setScrollActive(false)
    rig.testRunCurrent()
    rig.engine.setScrollActive(true)
    rig.owners.release()
    rig.testRunCurrent()
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.engine.setScrollActive(false)
    rig.testRunCurrent()
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.assertQuiet()
  }

  @Test
  fun backgroundFlushDuringAnEncodeSavesTheNewerSequenceWithoutScrollIdle() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    thread.happen(lifecycle.event(75))
    rig.pass(100)
    rig.decode.holding = true
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)

    rig.engine.setScrollActive(true)
    thread.happen(lifecycle.event(76))
    rig.pass(100)
    assertEquals(76, lease.view.value.live().cursor.value)
    rig.background()
    rig.testRunCurrent()
    rig.decode.release()
    rig.testRunCurrent()
    assertEquals(76, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.assertQuiet()
  }

  @Test
  fun activeScrollDefersWriteBehindUntilScrollIdleWithoutDelayingDeleteEvictionOrBackgroundFlush() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 60_000)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)

    rig.engine.setScrollActive(true)
    thread.happen(lifecycle.event(75))
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq, "write-behind must defer while scroll is active")
    rig.engine.setScrollActive(false)
    rig.testRunCurrent()
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq, "deferred write-behind must flush immediately on scroll idle")

    rig.engine.setScrollActive(true)
    thread.happen(lifecycle.event(76))
    rig.pass(2_000)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.background()
    rig.testRunCurrent()
    assertEquals(76, rig.storage.cache.manifest(rig.owner, T1)?.seq, "leftFront flush must not wait for scroll idle")
    rig.foreground()
    rig.pass(500)

    lease.presented(lease.model.value)
    rig.pass(100)
    lease.release()
    rig.pass(200)
    rig.engine.setScrollActive(true)
    thread.happen(lifecycle.event(77))
    rig.pass(2_000)
    assertEquals(76, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.engine.trimMemory(MemoryPressure.Low)
    rig.pass(200)
    assertNull(rig.engine.threadView(T1))
    assertEquals(77, rig.storage.cache.manifest(rig.owner, T1)?.seq, "eviction final save must not wait for scroll idle")

    val reopened = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(lifecycle.event(78))
    rig.pass(2_000)
    assertEquals(77, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    thread.happen(lifecycle.event(123))
    rig.pass(200)
    assertEquals(Freshness.Deleted, reopened.view.value.freshness)
    assertNull(rig.storage.cache.manifest(rig.owner, T1), "deletion must not wait for scroll idle")
    rig.engine.setScrollActive(false)
    rig.pass(2_000)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    assertNull(rig.storage.cache.paint(rig.owner, T1))
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
    rig.assertQuiet()
  }
}
