package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The machine's rules on a stream small enough to read: the state is a running sum at a cursor. */
class SubscriptionTest {
  private data class Sum(val cursor: Seq, val total: Int, val gone: Boolean = false)

  private sealed interface Value {
    data class Snapshot(val seq: Long, val total: Int, val valid: Boolean = true) : Value

    data class Add(val seq: Long, val amount: Int) : Value

    data class Marker(val through: Long = -1) : Value

    data class Bad(val form: OptIn? = null, val resync: Boolean = false) : Value

    data object Detail : Value

    data object StartAgain : Value

    data class Gone(val seq: Long) : Value
  }

  private class Spec(private val marker: Boolean = true, override val storesBase: Boolean = true) : StreamSpec<Sum, Value> {
    override val key = StreamKey.Shell
    override val stream = OptInStream.Thread
    override val tag = "sum"
    override val schema = 1

    override fun payload(after: Seq, optIns: OptInSet): String = "after=${after.value} forms=${optIns.bits}"

    override fun decoder(): ChunkDecoder<Value> = ChunkDecoder { _, _, _, _ -> }

    override fun classify(value: Value): ValueKind =
      when (value) {
        is Value.Snapshot -> ValueKind.Replacement
        is Value.Marker -> ValueKind.Marker
        Value.Detail -> ValueKind.Enrichment
        Value.StartAgain -> ValueKind.FreshRequired
        else -> ValueKind.Delta
      }

    override fun through(marker: Value): Seq = Seq((marker as Value.Marker).through)

    override fun reduce(state: Sum?, value: Value): Reduced<Sum> =
      when (value) {
        is Value.Snapshot -> if (value.valid) Reduced.Applied(Sum(Seq(value.seq), value.total)) else Reduced.Rejected("bad snapshot", null, resync = false)
        is Value.Add ->
          when {
            state == null -> Reduced.Rejected("no base", null, resync = false)
            value.seq <= state.cursor.value -> Reduced.Unchanged
            else -> Reduced.Applied(Sum(Seq(value.seq), state.total + value.amount))
          }
        is Value.Gone -> Reduced.Applied(Sum(Seq(value.seq), state?.total ?: 0, gone = true))
        is Value.Bad -> Reduced.Rejected("bad value", value.form, value.resync)
        Value.Detail -> if (state == null) Reduced.Unchanged else Reduced.Applied(state.copy(total = state.total + 1000))
        Value.StartAgain -> Reduced.FreshRequired
        is Value.Marker -> Reduced.Unchanged
      }

    override fun cursor(state: Sum): Seq = state.cursor

    override fun withCursor(state: Sum, cursor: Seq): Sum = state.copy(cursor = cursor)

    override fun terminal(state: Sum): Boolean = state.gone

    override fun markerExpected(info: ServerInfo): Boolean = marker && info.threadMarker
  }

  private class Host : SubscriptionHost {
    var now = 1_000L
    val payloads = ArrayList<String>()
    val attempts = ArrayList<Long>()
    val cancelled = ArrayList<Long>()
    val loads = ArrayList<Triple<Long, Long, Seq>>()
    val retries = ArrayList<Pair<Long, Long>>()
    val faults = ArrayList<StreamFault>()
    var deadlineFor: Long? = null

    val attempt: Long
      get() = attempts.last()

    override fun subscribe(attempt: Long, payload: String): StreamHandle {
      attempts += attempt
      payloads += payload
      return object : StreamHandle {
        override fun ack() = Unit

        override fun cancel() {
          cancelled += attempt
        }
      }
    }

    override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
      loads += Triple(attempt, baseGen, seq)
    }

    override fun armDeadline(attempt: Long, afterMs: Long) {
      deadlineFor = attempt
    }

    override fun disarmDeadline() {
      deadlineFor = null
    }

    override fun retryLater(token: Long, afterMs: Long) {
      retries += token to afterMs
    }

    override fun report(fault: StreamFault) {
      faults += fault
    }

    override fun nowMs(): Long = now
  }

  private val owner = Owner(EnvironmentId("e1"), 1)
  private val info = ServerInfo("1.0.0", 7, threadMarker = true, shellMarker = true, ackWindow = null)
  private val host = Host()
  private val forms = FormLedger()
  private val shipped = OptInSet.shipped(OptInStream.Thread)

  private fun machine(spec: Spec = Spec(), limits: StreamLimits = StreamLimits()) = Subscription(spec, host, owner, forms, AttemptIds(), limits)

  private fun basis(build: String = "1.0.0", representation: OptInSet = shipped, schema: Int = 1, receivedAtMs: Long = 500, of: Owner = owner) =
    CacheBasis(of, build, 7, representation, schema, receivedAtMs)

  /** A machine that caught up on a fresh snapshot of 10 at sequence 5, on session 1. */
  private fun live(spec: Spec = Spec(), limits: StreamLimits = StreamLimits()): Subscription<Sum, Value> {
    val machine = machine(spec, limits)
    machine.attach(1, info)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    machine.takeChanges()
    return machine
  }

  @Test
  fun aFreshAttemptAdoptsTheSnapshotAndIsCurrentAtTheMarker() {
    val machine = machine()
    machine.attach(1, info)
    assertEquals("after=-1 forms=${shipped.bits}", host.payloads.single())
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10)))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertFalse(machine.baseValid)
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertTrue(machine.baseValid)
    assertEquals(Freshness.Current, machine.freshness)
    assertEquals(basis(receivedAtMs = 1_000), machine.basis())
    assertNull(host.deadlineFor)
  }

  @Test
  fun aResidentBaseResumesFromItsCursorAndHoldsReplayUntilTheHostIsKnown() {
    val machine = live()
    machine.sessionLost(1)
    assertEquals(Freshness.Stale(StaleReason.Offline), machine.freshness)
    machine.attach(2, null)
    assertEquals("after=5 forms=${shipped.bits}", host.payloads.last())
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.serverInfo(2, info)
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
    assertTrue(machine.baseValid)
    assertTrue(host.faults.isEmpty())
  }

  @Test
  fun aHostThatBecameAnotherBuildGetsAFreshRequestAndItsReplayIsNeverApplied() {
    val machine = live()
    machine.sessionLost(1)
    machine.attach(2, null)
    val resumed = host.attempt
    machine.values(resumed, listOf(Value.Add(6, 1), Value.Marker()))
    machine.serverInfo(2, info.copy(build = "2.0.0"))
    assertEquals(listOf<StreamFault>(StreamFault.BaseRefused(BaseMismatch.ServerIdentity)), host.faults)
    assertEquals(listOf(resumed), host.cancelled.takeLast(1))
    assertEquals("after=-1 forms=${shipped.bits}", host.payloads.last())
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertFalse(machine.baseValid)
    machine.values(host.attempt, listOf(Value.Snapshot(9, 40), Value.Marker()))
    assertEquals(Sum(Seq(9), 40), machine.state)
    assertEquals("2.0.0", machine.basis()?.serverBuild)
  }

  @Test
  fun aStoredBaseIsLoadedBesideTheRequestAndTakesTheHeldReplay() {
    val machine = machine()
    machine.durable(Seq(5))
    machine.attach(1, info)
    assertEquals("after=5 forms=${shipped.bits}", host.payloads.single())
    val load = host.loads.single()
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
    assertNull(machine.state)
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.baseLoaded(load.first, load.second, StoredBase(basis(), Sum(Seq(5), 10)), null)
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
    assertTrue(machine.takeChanges() and Change.RESTORED != 0)
    assertEquals(500, machine.basis()?.receivedAtMs)
  }

  @Test
  fun aMarkerAloneOverAStoredBaseCompletesWithoutContent() {
    val machine = machine()
    machine.durable(Seq(5))
    machine.attach(1, info)
    machine.values(host.attempt, listOf(Value.Marker()))
    machine.baseLoaded(host.loads.single().first, host.loads.single().second, StoredBase(basis(), Sum(Seq(5), 10)), null)
    assertEquals(Freshness.Current, machine.freshness)
    val changes = machine.takeChanges()
    assertEquals(0, changes and (Change.CONTENT or Change.REPLACED))
    assertTrue(changes and Change.COMPLETED != 0)
  }

  @Test
  fun aMarkerOverABaseThatIsNotThereAsksFreshAndNeverGoesLiveOnNothing() {
    for (failure in listOf(BaseMismatch.Absent, BaseMismatch.Unreadable)) {
      val host = Host()
      val machine = Subscription(Spec(), host, owner, forms, AttemptIds(), StreamLimits())
      machine.durable(Seq(5))
      machine.attach(1, info)
      machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
      machine.baseLoaded(host.loads.single().first, host.loads.single().second, null, failure)
      assertEquals(listOf<StreamFault>(StreamFault.BaseRefused(failure)), host.faults)
      assertNull(machine.state)
      assertEquals(Freshness.Syncing, machine.freshness)
      assertEquals("after=-1 forms=${shipped.bits}", host.payloads.last())
      assertEquals(1, host.loads.size)
    }
  }

  @Test
  fun aStoredBaseMustMatchTheRequestExactly() {
    val day = 24L * 60 * 60 * 1000
    val cases =
      listOf(
        StoredBase(basis(), Sum(Seq(4), 10)) to BaseMismatch.Sequence,
        StoredBase(basis(representation = shipped - OptIn.TextDeltas), Sum(Seq(5), 10)) to BaseMismatch.Representation,
        StoredBase(basis(schema = 2), Sum(Seq(5), 10)) to BaseMismatch.Schema,
        StoredBase(basis(of = Owner(owner.env, 2)), Sum(Seq(5), 10)) to BaseMismatch.Owner,
        StoredBase(basis(build = "0.9.0"), Sum(Seq(5), 10)) to BaseMismatch.ServerIdentity,
        StoredBase(basis(receivedAtMs = 1_000 - day), Sum(Seq(5), 10)) to BaseMismatch.Age,
        StoredBase(basis(receivedAtMs = 2_000), Sum(Seq(5), 10)) to BaseMismatch.Age,
      )
    for ((stored, expected) in cases) {
      val host = Host()
      val machine = Subscription(Spec(), host, owner, FormLedger(), AttemptIds(), StreamLimits())
      machine.durable(Seq(5))
      machine.attach(1, info)
      machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
      machine.baseLoaded(host.loads.single().first, host.loads.single().second, stored, null)
      assertEquals(listOf<StreamFault>(StreamFault.BaseRefused(expected)), host.faults, "$expected")
      assertNull(machine.state, "$expected")
      assertTrue(host.payloads.last().startsWith("after=-1"), "$expected")
    }
  }

  @Test
  fun aBaseHalfADayOldIsStillWithinTheCap() {
    val machine = machine()
    machine.durable(Seq(5))
    host.now = 500 + CacheBasis.RESUME_MAX_AGE_MS - 1
    machine.attach(1, info)
    machine.values(host.attempt, listOf(Value.Marker()))
    machine.baseLoaded(host.loads.single().first, host.loads.single().second, StoredBase(basis(), Sum(Seq(5), 10)), null)
    assertEquals(Freshness.Current, machine.freshness)
  }

  @Test
  fun aSnapshotThatIsRejectedLeavesTheStateItWouldHaveReplaced() {
    val machine = live()
    val gen = machine.baseGen
    machine.values(host.attempt, listOf(Value.Snapshot(9, 99, valid = false)))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertEquals(gen, machine.baseGen)
    assertIs<StreamFault.Rejected>(host.faults.single())
    machine.values(host.attempt, listOf(Value.Snapshot(9, 99)))
    assertEquals(Sum(Seq(9), 99), machine.state)
    assertEquals(gen + 1, machine.baseGen)
  }

  @Test
  fun theFirstUnreadableChunkAsksAgainFromTheCursorAndTheSecondAsksFresh() {
    val machine = live()
    machine.undecodable(host.attempt, "truncated", null)
    assertEquals("after=5 forms=${shipped.bits}", host.payloads.last())
    assertEquals(Freshness.Syncing, machine.freshness)
    assertTrue(machine.baseValid)
    machine.undecodable(host.attempt, "truncated", null)
    assertFalse(machine.baseValid)
    assertEquals(250L, host.retries.single().second)
    machine.retry(host.retries.single().first)
    assertEquals("after=-1 forms=${shipped.bits}", host.payloads.last())
    assertEquals(Sum(Seq(5), 10), machine.state)
  }

  @Test
  fun anUnreadableChunkAfterTheCursorMovedCountsAsAFirstFaultAgain() {
    val machine = live()
    machine.undecodable(host.attempt, "truncated", null)
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
    machine.values(host.attempt, listOf(Value.Add(7, 1)))
    machine.undecodable(host.attempt, "truncated", null)
    machine.retry(host.retries.single().first)
    assertTrue(host.payloads.last().startsWith("after=7"))
    assertTrue(machine.baseValid)
  }

  @Test
  fun anUnreadableChunkOnATaintedBaseAsksFreshAtOnce() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Bad()))
    assertFalse(machine.baseValid)
    machine.undecodable(host.attempt, "truncated", null)
    assertTrue(host.payloads.last().startsWith("after=-1"))
  }

  @Test
  fun aRejectedValueNeverMovesTheCursorAndTaintsTheBaseUntilAFreshSnapshot() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Bad(), Value.Add(6, 1)))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertFalse(machine.baseValid)
    assertEquals(Freshness.Current, machine.freshness)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    machine.values(host.attempt, listOf(Value.Snapshot(8, 20), Value.Marker()))
    assertTrue(machine.baseValid)
  }

  @Test
  fun rejectionsPastTheBoundResyncFreshOnceThenFailLoudlyUntilANewSession() {
    val machine = live(limits = StreamLimits(rejections = 2))
    repeat(3) { machine.values(host.attempt, listOf(Value.Bad())) }
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.values(host.attempt, listOf(Value.Snapshot(8, 20), Value.Marker()))
    repeat(3) { machine.values(host.attempt, listOf(Value.Bad())) }
    assertIs<Freshness.Failed>(machine.freshness)
    assertIs<StreamFault.GaveUp>(host.faults.last())
    val asked = host.payloads.size
    machine.attach(1, info)
    assertEquals(asked, host.payloads.size)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertEquals(asked + 1, host.payloads.size)
  }

  @Test
  fun aValueTheStateCannotFollowAsksFreshAtOnce() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Bad(OptIn.TextDeltas, resync = true)))
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(StreamFault.Rejected("bad value", OptIn.TextDeltas), host.faults.first())
  }

  @Test
  fun aFormThatFaultsTwiceIsOffForThisBuildAndBackOnTheNext() {
    val machine = live()
    forms.host("1.0.0")
    machine.values(host.attempt, listOf(Value.Bad(OptIn.TextDeltas)))
    assertTrue(OptIn.TextDeltas in forms.requested(OptInStream.Thread))
    machine.values(host.attempt, listOf(Value.Bad(OptIn.TextDeltas)))
    assertEquals(StreamFault.FormDisabled(OptIn.TextDeltas), host.faults.last())
    assertFalse(OptIn.TextDeltas in forms.requested(OptInStream.Thread))
    machine.sessionLost(1)
    machine.attach(2, info)
    assertEquals("after=-1 forms=${(shipped - OptIn.TextDeltas).bits}", host.payloads.last())
    forms.host("1.0.0")
    assertFalse(OptIn.TextDeltas in forms.requested(OptInStream.Thread))
    forms.host("1.1.0")
    assertTrue(OptIn.TextDeltas in forms.requested(OptInStream.Thread))
  }

  @Test
  fun aBaseInAnotherRepresentationThanTheNextRequestIsNotResumedFrom() {
    val machine = live()
    forms.fault(OptIn.TextDeltas)
    forms.fault(OptIn.TextDeltas)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
  }

  @Test
  fun anAttemptWithoutItsMarkerStallsRetriesWithBackoffAndGivesUp() {
    val machine = machine(limits = StreamLimits(maxFaults = 3))
    machine.attach(1, info)
    assertEquals(host.attempt, host.deadlineFor)
    machine.deadline(host.attempt)
    assertEquals(StreamFault.Stalled, host.faults.last())
    assertEquals(2, host.payloads.size)
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.deadline(host.attempt)
    assertEquals(Freshness.Stale(StaleReason.Retrying), machine.freshness)
    assertEquals(250L, host.retries.last().second)
    machine.retry(host.retries.last().first)
    machine.deadline(host.attempt)
    assertEquals(500L, host.retries.last().second)
    machine.retry(host.retries.last().first)
    machine.deadline(host.attempt)
    assertIs<Freshness.Failed>(machine.freshness)
    val asked = host.payloads.size
    machine.renew()
    assertEquals(asked + 1, host.payloads.size)
  }

  @Test
  fun aLiveStreamHasNoDeadlineAndAHealthyStretchForgivesOldFaults() {
    val machine = machine(limits = StreamLimits(maxFaults = 2, healthyMs = 60_000))
    machine.attach(1, info)
    machine.deadline(host.attempt)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    assertNull(host.deadlineFor)
    machine.deadline(host.attempt)
    assertEquals(1, host.faults.size)
    host.now += 60_000
    machine.ended(host.attempt, StreamEnd.Completed)
    assertEquals(StreamFault.PrematureEnd, host.faults.last())
    assertEquals(Freshness.Syncing, machine.freshness)
    assertTrue(host.payloads.last().startsWith("after=5"))
  }

  @Test
  fun aRefusedGrantIsTerminalAndProjectionErrorsAreBounded() {
    val refused = live()
    refused.ended(host.attempt, StreamEnd.Refused(RefusalKind.Forbidden, "EnvironmentAuthorizationError"))
    assertEquals(Freshness.Forbidden, refused.freshness)
    val asked = host.payloads.size
    refused.sessionLost(1)
    refused.attach(2, info)
    assertEquals(asked, host.payloads.size)
    assertEquals(Freshness.Forbidden, refused.freshness)

    val host = Host()
    val failing = Subscription(Spec(), host, owner, forms, AttemptIds(), StreamLimits(projectionErrors = 2))
    failing.attach(1, info)
    failing.ended(host.attempt, StreamEnd.Refused(RefusalKind.Projection, "OrchestrationV2GetThreadProjectionError"))
    assertEquals(Freshness.Syncing, failing.freshness)
    failing.ended(host.attempt, StreamEnd.Refused(RefusalKind.Projection, "OrchestrationV2GetThreadProjectionError"))
    assertIs<Freshness.Failed>(failing.freshness)
  }

  @Test
  fun aHostWithoutMarkersCompletesAfterTheFirstBatchOnceTheBaseIsProven() {
    val machine = machine(Spec(marker = false))
    machine.attach(1, null)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10)))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.serverInfo(1, info)
    assertEquals(Freshness.Current, machine.freshness)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.values(host.attempt, listOf(Value.Add(6, 1)))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
  }

  @Test
  fun inputsFromAnEarlierAttemptGenerationOrSessionAreCountedAndDropped() {
    val machine = live()
    val old = host.attempt
    machine.refresh()
    machine.values(old, listOf(Value.Add(6, 5)))
    machine.undecodable(old, "late", null)
    machine.ended(old, StreamEnd.Completed)
    machine.deadline(old)
    machine.retry(999)
    machine.sessionLost(7)
    machine.serverInfo(7, info.copy(build = "9"))
    machine.baseLoaded(host.attempt, machine.baseGen, null, BaseMismatch.Absent)
    assertEquals(8, machine.dropped)
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertTrue(host.faults.isEmpty())
  }

  @Test
  fun aRefreshAsksAgainOnTheSameSessionAndCompletesWithoutContent() {
    val machine = live()
    val completions = machine.completions
    val first = host.attempt
    assertTrue(machine.refresh())
    assertEquals(listOf(first), host.cancelled)
    assertTrue(host.payloads.last().startsWith("after=5"))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.takeChanges()
    machine.values(host.attempt, listOf(Value.Marker()))
    assertEquals(completions + 1, machine.completions)
    assertEquals(0, machine.takeChanges() and Change.CONTENT)
    machine.sessionLost(1)
    assertFalse(machine.refresh())
  }

  @Test
  fun aTerminalStateEndsTheStreamForGood() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Gone(6), Value.Add(7, 1)))
    assertEquals(Freshness.Deleted, machine.freshness)
    assertEquals(Sum(Seq(6), 10, gone = true), machine.state)
    assertFalse(machine.baseValid)
    assertTrue(machine.takeChanges() and Change.TERMINAL != 0)
    val asked = host.payloads.size
    machine.sessionLost(1)
    machine.attach(2, info)
    machine.detach()
    assertEquals(asked, host.payloads.size)
    assertEquals(Freshness.Deleted, machine.freshness)
  }

  @Test
  fun aVerifiedReplayMovesTheCursorToWhereTheHostVouchedFor() {
    val machine = live()
    machine.sessionLost(1)
    machine.attach(2, info)
    machine.values(host.attempt, listOf(Value.Detail, Value.Add(6, 1), Value.Marker(through = 9)))
    assertEquals(Sum(Seq(9), 1011), machine.state)
    assertTrue(machine.baseValid)
  }

  @Test
  fun enrichmentAppliesAtOnceWhileReplayIsStillHeld() {
    val machine = live()
    machine.sessionLost(1)
    machine.attach(2, null)
    machine.values(host.attempt, listOf(Value.Detail, Value.Add(6, 1)))
    assertEquals(Sum(Seq(5), 1010), machine.state)
  }

  @Test
  fun aHostThatCannotServeTheCursorGetsAFreshRequestAndOneThatSaysSoToAFreshOneIsAtFault() {
    val machine = live()
    machine.sessionLost(1)
    machine.attach(2, info)
    machine.values(host.attempt, listOf(Value.StartAgain))
    assertEquals(StreamFault.BaseRefused(BaseMismatch.Sequence), host.faults.single())
    assertTrue(host.payloads.last().startsWith("after=-1"))
    val asked = host.payloads.size
    machine.values(host.attempt, listOf(Value.StartAgain))
    assertIs<StreamFault.Rejected>(host.faults.last())
    assertEquals(asked, host.payloads.size)
  }

  @Test
  fun replayPastWhatOneAttemptMayHoldAsksFresh() {
    val machine = live(limits = StreamLimits(maxHeld = 2))
    machine.sessionLost(1)
    machine.attach(2, null)
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Add(7, 1), Value.Add(8, 1)))
    assertIs<StreamFault.Overflow>(host.faults.single())
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertFalse(machine.baseValid)
  }

  @Test
  fun aStreamNobodyWantsIsPausedAndStartsAgainWhenWanted() {
    val machine = live()
    machine.detach()
    assertEquals(Freshness.Stale(StaleReason.Paused), machine.freshness)
    assertEquals(1, host.cancelled.size)
    machine.attach(1, info)
    assertTrue(host.payloads.last().startsWith("after=5"))
  }

  @Test
  fun givingUpTheBaseAsksForAFreshWindowAndKeepsWhatIsShownUntilItArrives() {
    val machine = live()
    machine.rewindow()
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertFalse(machine.baseValid)
  }

  @Test
  fun aStreamThatStoresNoBaseNeverResumesFromDisk() {
    val machine = machine(Spec(storesBase = false))
    machine.durable(Seq(5))
    machine.attach(1, info)
    assertTrue(host.payloads.single().startsWith("after=-1"))
    assertTrue(host.loads.isEmpty())
  }
}
