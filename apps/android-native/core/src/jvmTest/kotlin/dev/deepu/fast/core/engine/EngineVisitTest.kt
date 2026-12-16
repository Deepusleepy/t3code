package dev.deepu.fast.core.engine

import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineVisitTest {
  private val lifecycle = Trace("lifecycle")
  private val first = "2026-12-15T08:00:00.000Z"
  private val later = "2026-12-15T09:30:00.000Z"

  private val written = HashMap<EngineRig, ArrayList<String>>()
  private val visitFrame = Regex("""\"type\":\"thread\.visit\",\"commandId\":\"[^\"]*\",\"threadId\":\"[^\"]*\",\"visitedAt\":\"([^\"]+)\"""")

  /** Every visit the client wrote to a socket, whether or not the host lived to read it. */
  private fun EngineRig.visits(): List<String> = written.getValue(this)

  private fun TestScope.visitingRig(): EngineRig =
    EngineRig(this).also { rig ->
      val visits = ArrayList<String>()
      written[rig] = visits
      rig.host.onClientWrite = { frame -> visitFrame.findAll(frame).forEach { visits += it.groupValues[1] } }
    }

  private fun EngineRig.visitIds(): List<String> = host.requestsFor(CommandLedger.DISPATCH).filter { it.payload.string("type") == "thread.visit" }.map { it.id }

  private fun ThreadLease.draw() = presented(model.value)

  private fun recorded(at: String, sequence: Long): JsonObject =
    lifecycle.event(99).replacing("event", "payload", "lastVisitedAt", value = at).replacing("event", "occurredAt", value = at).at(sequence)

  private fun completion(at: String): JsonObject = lifecycle.event(73).replacing("event", "occurredAt", value = at).replacing("event", "payload", "completedAt", value = at)

  private fun activity(at: String, sequence: Long): JsonObject = lifecycle.event(69).replacing("event", "occurredAt", value = at).at(sequence)

  @Test
  fun aVisitQueuedBeforeTheHandleClosedOrTheAppWentBehindNeverLeaves() = runTest {
    for (ending in listOf("stays", "closed", "behind", "paired again")) {
      val rig = visitingRig()
      rig.thread(lifecycle, through = 72)
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(1_000)
      assertNotNull(lease.model.value.proof, ending)
      rig.turns.holding = true
      lease.draw()
      rig.testRunCurrent()
      val paired =
        when (ending) {
          "closed" -> null.also { lease.release() }
          "behind" -> null.also { rig.background() }
          "paired again" -> async { rig.storage.pair("e1") }.also { rig.testRunCurrent() }
          else -> null
        }
      rig.turns.release()
      rig.pass(1_000)
      paired?.await()
      assertEquals(if (ending == "stays") listOf(first) else emptyList(), rig.visits(), ending)
      rig.engine.close()
    }
  }

  @Test
  fun aVisitHeldAcrossABackgroundAndAReturnDoesNotLeaveAndTheFirstFrameAfterTheReturnSendsOne() = runTest {
    val rig = visitingRig()
    rig.thread(lifecycle, through = 72)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    rig.turns.holding = true
    lease.draw()
    rig.testRunCurrent()
    rig.background()
    rig.foreground()
    rig.turns.release()
    rig.pass(1_000)
    assertEquals(emptyList(), rig.visits(), "asked in the interval that ended")
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first), rig.visits(), "the same model drawn again after the return")
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first), rig.visits())
    rig.assertQuiet()
  }

  @Test
  fun aFrameDrawnAfterAReturnBeforeTheEngineSawTheReturnSendsItsVisit() = runTest {
    val rig = visitingRig()
    rig.thread(lifecycle, through = 72)
    rig.host.faults.delay(5_000) { frame -> rig.visitIds().indexOf(frame.requestId) == 0 }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(100)
    assertEquals(listOf(first), rig.visits())
    rig.turns.holding = true
    rig.background()
    rig.foreground()
    lease.draw()
    rig.testRunCurrent()
    rig.turns.release()
    rig.pass(1_000)
    assertEquals(listOf(first, first), rig.visits(), "the return's frame asks even though the engine forwarded the return after it")
    rig.pass(5_000)
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first, first), rig.visits())
    rig.assertQuiet()
  }

  @Test
  fun aFrameOfANewLeaseDrawnBeforeTheEngineSawTheLeaseSendsItsVisit() = runTest {
    val rig = visitingRig()
    val thread = rig.thread(lifecycle, through = 72)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first), rig.visits())
    thread.happen(activity(later, 73))
    rig.pass(1_000)
    rig.turns.holding = true
    lease.release()
    val reopened = rig.engine.lease(T1)
    reopened.draw()
    rig.testRunCurrent()
    rig.turns.release()
    rig.pass(1_000)
    assertEquals(listOf(first, later), rig.visits(), "the new lease's first frame is not suppressed by the old lease's visit nor wiped by the late open")
    reopened.draw()
    rig.pass(1_000)
    assertEquals(listOf(first, later), rig.visits())
    rig.assertQuiet()
  }

  @Test
  fun aLateReplyFromAnIntervalThatEndedChangesNothing() = runTest {
    val rig = visitingRig()
    val thread = rig.thread(lifecycle, through = 72)
    rig.host.faults.delay(5_000) { frame -> rig.visitIds().indexOf(frame.requestId) == 0 }
    rig.host.faults.delay(20_000) { frame -> rig.visitIds().indexOf(frame.requestId) == 1 }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(100)
    rig.background()
    rig.foreground()
    rig.pass(100)
    lease.draw()
    rig.pass(100)
    assertEquals(listOf(first, first), rig.visits(), "the return to the front asks again without waiting for the old reply")
    thread.happen(completion(later))
    rig.pass(100)
    lease.draw()
    rig.pass(5_000)
    assertEquals(2, rig.visits().size, "the old interval's reply arrived while the return's visit is still out")
    rig.pass(20_000)
    assertEquals(3, rig.visits().size, "the completion goes once the return's visit is answered")
    rig.assertQuiet()
  }

  @Test
  fun aVisitTheHostTookIsNotSentAgainOnTheNextSocketBeforeItsRecordArrives() = runTest {
    val rig = visitingRig()
    rig.thread(lifecycle, through = 72)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first), rig.visits())
    rig.host.killAll()
    rig.pass(5_000)
    lease.draw()
    rig.pass(1_000)
    assertEquals(listOf(first), rig.visits(), "the host already has this visit")
    rig.assertQuiet()
    rig.engine.close()
  }

  @Test
  fun aThreadMarkedUnreadElsewhereAfterItsVisitIsVisitedAgainOnTheNextFrame() = runTest {
    for (socket in listOf("same socket", "next socket")) {
      val rig = visitingRig()
      val thread = rig.thread(lifecycle, through = 72)
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(1_000)
      lease.draw()
      rig.pass(1_000)
      if (socket == "next socket") {
        rig.host.killAll()
        rig.pass(5_000)
      }
      thread.happen(lifecycle.event(99).replacing("event", "payload", "lastVisitedAt", value = "2026-12-15T07:00:00.000Z").replacing("event", "occurredAt", value = first).at(73))
      rig.pass(100)
      lease.draw()
      rig.pass(1_000)
      assertEquals(listOf(first, first), rig.visits(), socket)
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun reopeningARetainedThreadWithNewActivitySendsOneVisit() = runTest {
    for (reopen in listOf("later", "before the engine saw the release")) {
      val rig = visitingRig()
      val thread = rig.thread(lifecycle, through = 72)
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(1_000)
      lease.draw()
      rig.pass(1_000)
      thread.happen(recorded(first, 73))
      rig.pass(100)
      val reopened =
        if (reopen == "later") {
          lease.release()
          rig.pass(1_000)
          thread.happen(activity(later, 74))
          rig.pass(1_000)
          rig.engine.lease(T1)
        } else {
          thread.happen(activity(later, 74))
          rig.pass(1_000)
          lease.release()
          rig.engine.lease(T1)
        }
      rig.pass(100)
      reopened.draw()
      rig.pass(1_000)
      assertEquals(listOf(first, later), rig.visits(), reopen)
      thread.happen(recorded(later, 75))
      rig.pass(100)
      reopened.release()
      rig.pass(1_000)
      val unchanged = rig.engine.lease(T1)
      rig.pass(100)
      unchanged.draw()
      rig.pass(1_000)
      assertEquals(listOf(first, later), rig.visits(), "$reopen: nothing newer than the host's last visit")
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aVisitThatCouldNotLeaveGoesWithTheNextReportOrTheNextReturnToTheFront() = runTest {
    for (next in listOf("report", "return")) {
      val rig = visitingRig()
      val thread = rig.thread(lifecycle, through = 70)
      var refuse = 1
      rig.commandScript = { request -> if (request.payload.string("type") == "thread.visit" && refuse-- > 0) CommandLedger.refusal(request) else null }
      rig.start()
      val lease = rig.engine.lease(T1)
      rig.pass(1_000)
      lease.draw()
      rig.pass(1_000)
      assertEquals(1, rig.visits().size, next)
      lease.draw()
      rig.pass(1_000)
      assertEquals(1, rig.visits().size, "$next: not again before a new frame")
      if (next == "report") {
        thread.happen(lifecycle.event(71))
        rig.pass(100)
      } else {
        rig.background()
        rig.foreground()
        rig.pass(100)
      }
      lease.draw()
      rig.pass(1_000)
      assertEquals(2, rig.visits().size, next)
      thread.happen(lifecycle.event(72))
      rig.pass(100)
      lease.draw()
      rig.pass(1_000)
      assertEquals(2, rig.visits().size, "$next: the one that left is recorded")
      rig.engine.close()
    }
  }

  @Test
  fun aCompletionDrawnBeforeTheFirstVisitWasAnsweredGetsItsOwnVisit() = runTest {
    val rig = visitingRig()
    val thread = rig.thread(lifecycle, through = 72)
    rig.host.faults.delay(5_000) { frame -> rig.visitIds().indexOf(frame.requestId) == 0 }
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(100)
    thread.happen(completion(later))
    rig.pass(100)
    assertNotNull(lease.model.value.proof?.completedRun)
    lease.draw()
    rig.pass(1_000)
    assertEquals(1, rig.visits().size, "one visit in flight at a time")
    rig.pass(5_000)
    assertEquals(listOf(first, later), rig.visits())
    lease.draw()
    rig.pass(1_000)
    assertEquals(2, rig.visits().size)
    rig.assertQuiet()
  }

  @Test
  fun aStreamingReplySendsOneVisitWhenDrawnAndOneWhenItCompletes() = runTest {
    val rig = visitingRig()
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    lease.draw()
    rig.pass(100)
    for (event in listOf(lifecycle.event(71), lifecycle.event(72), completion(later))) {
      thread.happen(event)
      rig.pass(100)
      lease.draw()
      rig.pass(100)
    }
    assertEquals(listOf(first, later), rig.visits())
    rig.assertQuiet()
  }
}
