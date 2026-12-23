package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineProofTest {
  private val lifecycle = Trace("lifecycle")
  private val window = Trace("window")
  private val t2 = ThreadId("t2")
  private val rq1 = RuntimeRequestId("rq1")

  private fun delta(sequence: Long, offset: Int, chunk: String): JsonObject =
    json("""{"kind":"text-delta","sequence":$sequence,"target":"message","id":"m2","mirrorItemId":"i2","offset":$offset,"chunk":"$chunk","occurredAt":"2026-12-15T08:00:00.000Z"}""")

  @Test
  fun aSnapshotFromASessionThatNeverSaidWhichHostItWasIsNeitherShownNorStoredUnderTheNextSessionsHost() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.host.faults.delay(5_000) { it.connection == 0 && (it.tag == "Chunk" || it.tag == "Exit") && (it.text.contains("serverVersion") || it.text.contains("snapshotUnchanged")) }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(500)
    assertEquals(1, thread.asks.size)
    assertNull(lease.view.value.state, "nothing is shown before the host said who it is")
    rig.host.killAll()
    rig.build = "0.9.1"
    thread.answers = false
    rig.pass(10_000)
    lease.release()
    rig.pass(1_000)
    thread.answers = true
    rig.restart()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertNull(thread.asks.last(), "${thread.asks}")
    rig.assertQuiet()
  }

  @Test
  fun aFreshAskIsNotCompleteAndTakesNoEventsUntilItsOwnSnapshotArrived() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    thread.poison = delta(61, 99, "x")
    thread.answerSubscribe = { stream ->
      val fresh = stream.request.payload.long("afterSequence") == null
      if (fresh) {
        stream.emit(HostWire.threadSynchronized)
        stream.emit(lifecycle.event(61))
      }
      fresh
    }
    rig.host.killAll()
    rig.pass(5_000)
    assertTrue(thread.asks.size >= 3 && thread.asks[1] == 60L && thread.asks[2] == null, "${thread.asks}")
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(Seq(60), lease.view.value.state?.cursor)
    rig.background()
    rig.pass(1_000)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, T1)?.seq)
  }

  @Test
  fun aStoredThreadIsNotCurrentOnAHostWithoutMarkersUntilTheHostSaidSomething() = runTest {
    val rig = EngineRig(this)
    rig.markers = false
    val thread = rig.thread(lifecycle, through = 113)
    thread.sendsCompletionMarker = false
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(113, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    thread.answers = false
    rig.restart()
    val lease = rig.engine.lease(T1)
    rig.pass(5_000)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    val shown = lease.view.value.state?.let { RequestShown.of(it, rq1) }
    if (shown != null) {
      assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Respond(rq1, shown, ApprovalDecision.Accept, null)))
    }
    assertTrue(rig.host.requestsFor("orchestration.dispatchCommand").isEmpty())
  }

  @Test
  fun aSlowFirstSnapshotOnAHostWithoutMarkersIsWaitedForAndAskedForOnce() = runTest {
    val rig = EngineRig(this)
    rig.markers = false
    val thread = rig.thread(lifecycle, through = 60)
    thread.sendsCompletionMarker = false
    rig.host.faults.delay(100) { it.tag == "Chunk" }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null), thread.asks)
    assertTrue(rig.faultsOf(T1).isEmpty(), "${rig.faultsOf(T1)}")
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.assertQuiet()
  }

  @Test
  fun storedBytesOfAnotherThreadAreNeverShownOrResumedFrom() = runTest {
    val rig = EngineRig(this)
    val first = rig.thread(lifecycle, through = 60)
    rig.thread(lifecycle, through = 60, id = t2)
    rig.start()
    val one = rig.engine.lease(T1)
    val two = rig.engine.lease(t2)
    rig.pass(2_000)
    one.release()
    two.release()
    rig.pass(1_000)
    rig.engine.close()
    rig.storage.close()
    withConnection(rig.temp.paths.cache) { connection ->
      for (statement in listOf(
        "UPDATE thread_resume SET resume = (SELECT resume FROM thread_resume WHERE thread = 't2') WHERE thread = 't1'",
        "UPDATE thread_paint SET paint = (SELECT paint FROM thread_paint WHERE thread = 't2') WHERE thread = 't1'",
      )) connection.prepare(statement).use { it.step() }
    }
    first.answers = false
    rig.start()
    val lease = rig.engine.lease(T1)
    val seen = rig.watch(lease)
    rig.pass(2_000)
    assertTrue(seen.none { it.state?.meta?.id == t2 }, "another thread's rows were shown")
    assertNull(first.asks.last(), "${first.asks}")
  }

  @Test
  fun aPageThatComesBackAfterTheThreadWasDeletedIsDropped() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(window, through = 90, shaped = true)
    rig.pages = { HttpResponse(200, window.page("cursor-1")) }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val gate = CompletableDeferred<Unit>()
    rig.fills.gate = gate
    lease.loadOlder()
    rig.pass(100)
    thread.happen(json(lifecycle.event(123).toString()).at(123))
    rig.pass(1_000)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    val rows = lease.view.value.state?.timeline?.refs()?.size
    gate.complete(Unit)
    rig.pass(1_000)
    assertEquals(rows, lease.view.value.state?.timeline?.refs()?.size)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
  }

  @Test
  fun aPageStillOnItsWayWhenItsThreadLeavesMemoryIsGivenUp() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(retainedMs = 1_000)
    rig.thread(window, through = 90, shaped = true)
    rig.pages = { HttpResponse(200, window.page("cursor-1")) }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.fills.gate = CompletableDeferred()
    lease.loadOlder()
    rig.pass(100)
    assertEquals(listOf(1, 0), listOf(rig.fills.asked, rig.fills.abandoned))
    lease.release()
    rig.pass(5_000)
    assertEquals(1, rig.fills.abandoned)
    rig.assertQuiet()
  }

  @Test
  fun aThreadTheGrantMayNotReadShowsNothingAndIsNotAskedForAgainUnderThatGrant() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    rig.engine.lease(T1).also { rig.pass(1_000) }.release()
    rig.pass(1_000)
    rig.restart()
    thread.refusal = json("""{"_tag":"EnvironmentAuthorizationError"}""")
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(Freshness.Forbidden, lease.view.value.freshness)
    assertNull(lease.view.value.state)
    lease.release()
    rig.pass(200_000)
    val asks = thread.asks.size
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(Freshness.Forbidden, again.view.value.freshness)
    assertNull(again.view.value.state)
    assertEquals(asks, thread.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun comingToTheFrontTwiceInAMomentSharesOneProbeAndKeepsTheHealthySocket() = runTest {
    val rig = EngineRig(this)
    rig.host.latencyMs = 100
    rig.thread(lifecycle, through = 60)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(5_000)
    rig.background()
    rig.pass(20)
    rig.foreground()
    rig.pass(20)
    rig.background()
    rig.pass(20)
    rig.foreground()
    rig.pass(10_000)
    assertEquals(1, rig.host.connections.size)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.assertQuiet()
  }

  @Test
  fun comingToTheFrontCutsAReconnectWaitShort() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(1_000)
    rig.background()
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(16_000)
    rig.host.refuseUpgrades = null
    rig.foreground()
    rig.pass(2_000)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.assertQuiet()
  }

  @Test
  fun aSecondUnreadableChunkAtTheSameCursorAsksFreshEvenAfterAQuietResumeBetween() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    val unreadable = json("""{"kind":"event","sequence":61,"event":7}""")
    thread.inject(unreadable)
    rig.pass(1_000)
    assertEquals(listOf<Long?>(null, 60), thread.asks)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    thread.inject(unreadable)
    rig.pass(1_000)
    assertEquals(2, rig.faultsOf(T1).count { it is StreamFault.Undecodable })
    assertEquals(listOf<Long?>(null, 60, null), thread.asks)
    rig.assertQuiet()
  }

  @Test
  fun aThreadThatGrowsWhileItStreamsMakesRoomByLettingARecentlyViewedOneGo() = runTest {
    val rig = EngineRig(this)
    rig.bounds = EngineBounds(maxModelBytes = 500_000, minThreadBytes = 0)
    val streaming = rig.thread(lifecycle, through = 70)
    val retained = rig.thread(lifecycle, through = 60, id = t2)
    rig.start()
    rig.engine.lease(t2).also { rig.pass(1_000) }.release()
    rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(1, retained.openStreams)
    val chunk = "x".repeat(5_000)
    repeat(120) { index ->
      streaming.happen(delta(71L + index, 4 + index * 5_000, chunk))
      rig.pass(10)
    }
    assertEquals(0, retained.openStreams)
    rig.assertQuiet()
  }

  private fun changedCard(): JsonObject = lifecycle.event(52).replacing("event", "payload", "prompt", value = "Delete the branch?").at(125)

  private fun ThreadLease.approval(): ThreadIntent.Respond = ThreadIntent.Respond(rq1, assertNotNull(RequestShown.of(view.value.live(), rq1)), ApprovalDecision.Accept, null)

  @Test
  fun aResumeAHostWithoutMarkersAnsweredBeforeItSaidSoIsAbandonedAndNeverMakesTheThreadCurrent() = runTest {
    val rig = EngineRig(this)
    rig.markers = false
    val thread = rig.thread(lifecycle, through = 113)
    thread.sendsCompletionMarker = false
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val seen = lease.approval()
    assertEquals(113, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.host.killAll()
    rig.host.faults.delay(500) { it.connection == 1 && (it.tag == "Chunk" || it.tag == "Exit") && (it.text.contains("serverVersion") || it.text.contains("snapshotUnchanged")) }
    rig.host.faults.delay(3_500) { it.connection == 1 && it.text.contains("Delete the branch?") }
    thread.happened += lifecycle.event(114)
    thread.happened += changedCard()
    thread.answerSubscribe = { stream ->
      val resumed = stream.request.payload.long("afterSequence") == 113L
      if (resumed) {
        stream.emit(lifecycle.event(114))
        stream.emit(changedCard())
      }
      resumed
    }
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 113, null), thread.asks)
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    assertIs<IntentResult.Refused>(lease.submit(seen))
    rig.pass(5_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertNotEquals(seen, lease.approval())
    assertTrue(rig.ledger.committed.isEmpty(), "${rig.ledger.kinds()}")
    rig.assertQuiet()
  }

  @Test
  fun aReplacementThisAppRefusedIsNotMadeCurrentByTheMarkerBehindIt() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val seen = lease.approval()
    val refused = JsonObject(lifecycle.snapshot + ("historyGapCursor" to JsonPrimitive("gap")) + ("snapshotSequence" to JsonPrimitive(125)))
    rig.host.killAll()
    thread.answerSubscribe = { stream ->
      stream.emit(refused, HostWire.threadSynchronized)
      true
    }
    rig.pass(2_000)
    assertTrue(rig.faultsOf(T1).any { it is StreamFault.Rejected }, "${rig.faultsOf(T1)}")
    assertNotEquals(Freshness.Current, lease.view.value.freshness)
    assertIs<IntentResult.Refused>(lease.submit(seen))
    rig.pass(120_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertTrue(thread.asks.size <= 2 + StreamLimits().maxFaults, "${thread.asks}")
    assertTrue(rig.ledger.committed.isEmpty(), "${rig.ledger.kinds()}")
    rig.assertQuiet()
  }

  @Test
  fun aThreadThatMissedSomethingThisAppCouldNotApplyBacksNoDecisionUntilTheTapThatFoundItSoFetchedItWholeAgain() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    val seen = lease.approval()
    thread.inject(JsonObject(lifecycle.snapshot + ("historyGapCursor" to JsonPrimitive("gap")) + ("snapshotSequence" to JsonPrimitive(125))))
    rig.pass(100)
    assertEquals(Freshness.Stale(StaleReason.Diverged), lease.view.value.freshness)
    val asked = thread.asks.size
    assertEquals(Refusal.NotCurrent, assertIs<IntentResult.Refused>(lease.submit(seen)).reason)
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null), thread.asks.drop(asked), "the tap asked for the thread whole, once")
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertIs<IntentResult.Issued>(lease.submit(lease.approval()))
    rig.pass(500)
    assertEquals(listOf<String?>("runtime-request.respond"), rig.ledger.kinds())
    rig.assertQuiet()
  }

  @Test
  fun aRetryOfARefusedDecisionOnAThreadThatMissedSomethingFetchesItWholeOnceAndSendsOnlyOnTheNextTap() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 113)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    rig.commandScript = { CommandLedger.refusal(it) }
    val refused = assertIs<IntentResult.Issued>(lease.submit(lease.approval())).operation
    rig.pass(1_000)
    rig.commandScript = { null }
    thread.inject(JsonObject(lifecycle.snapshot + ("historyGapCursor" to JsonPrimitive("gap")) + ("snapshotSequence" to JsonPrimitive(125))))
    rig.pass(500)
    assertEquals(Freshness.Stale(StaleReason.Diverged), lease.view.value.freshness)
    val asked = thread.asks.size
    assertEquals(IntentResult.Refused(Refusal.NotCurrent), lease.submit(ThreadIntent.Retry(refused)))
    rig.pass(60_000)
    assertEquals(listOf<Long?>(null), thread.asks.drop(asked), "the tap asked for the thread whole, once")
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(rig.ledger.committed.isEmpty(), "${rig.ledger.kinds()}")
    assertEquals(IntentResult.Retried(Reopened.Going), lease.submit(ThreadIntent.Retry(refused)))
    rig.pass(500)
    assertEquals(listOf<String?>("runtime-request.respond"), rig.ledger.kinds())
    rig.assertQuiet()
  }

  @Test
  fun aSteerSavedOnAThreadThatMissedSomethingFetchesItWholeOnceAndLeavesWithoutAReconnect() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    thread.inject(JsonObject(lifecycle.snapshot + ("historyGapCursor" to JsonPrimitive("gap")) + ("snapshotSequence" to JsonPrimitive(125))))
    rig.pass(500)
    assertEquals(Freshness.Stale(StaleReason.Diverged), lease.view.value.freshness)
    val asked = thread.asks.size
    val connections = rig.host.connections.size
    val steer = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("for r1", emptyList(), SendMode.Steer(RunId("r1")), 1))).result).operation.id
    rig.pass(60_000)
    assertEquals(listOf<Long?>(null), thread.asks.drop(asked), "the steer asked for the thread whole, once")
    assertEquals(connections, rig.host.connections.size)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[steer]?.status)
    assertEquals(listOf<String?>("for r1"), rig.ledger.texts())
    rig.assertQuiet()
  }
}
