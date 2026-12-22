package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.net.ExitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionTest {
  private data class Sum(val cursor: Seq, val total: Int, val gone: Boolean = false, val foreign: Boolean = false)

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

    override fun isFastDelta(value: Value): Boolean = false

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

    override fun owns(state: Sum): Boolean = !state.foreign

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

        override fun caughtUp() = Unit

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

    override fun elapsedMs(): Long = now
  }

  private val owner = Owner(EnvironmentId("e1"), 1)
  private val info = ServerInfo("1.0.0", 7, threadMarker = true, shellMarker = true, ackWindow = null)
  private val host = Host()
  private val forms = FormLedger()
  private val shipped = OptInSet.shipped(OptInStream.Thread)

  private fun machine(spec: Spec = Spec(), limits: StreamLimits = StreamLimits()) = Subscription(spec, host, owner, forms, AttemptIds(), limits)

  private fun basis(build: String = "1.0.0", representation: OptInSet = shipped, schema: Int = 1, receivedAtMs: Long = 500, of: Owner = owner) =
    CacheBasis(of, build, 7, representation, schema, receivedAtMs)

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
    assertFalse(machine.isStorable)
    machine.values(host.attempt, listOf(Value.Add(6, 1), Value.Marker()))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertTrue(machine.isStorable)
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
    assertTrue(machine.isStorable)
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
    assertFalse(machine.isStorable)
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
    assertTrue(machine.takeChanges().any(Changes.Restored))
    assertEquals(500, machine.basis()?.receivedAtMs)
  }

  @Test
  fun aColdThreadResumeKeepsAnEnrichmentThatArrivedBeforeProof() {
    val machine = machine()
    machine.durable(Seq(5))
    machine.attach(1, null)
    machine.values(host.attempt, listOf(Value.Detail, Value.Add(6, 1)))
    machine.baseLoaded(host.loads.single().first, host.loads.single().second, StoredBase(basis(), Sum(Seq(5), 10)), null)
    machine.serverInfo(1, info)
    assertEquals(Sum(Seq(5), 10), machine.state, "proven, and still holding what arrived")
    machine.values(host.attempt, listOf(Value.Detail, Value.Marker()))
    assertEquals(Sum(Seq(6), 2011), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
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
    assertFalse(changes.any(Changes.Content))
    assertTrue(changes.any(Changes.Completed))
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
        StoredBase(basis(), Sum(Seq(5), 10, foreign = true)) to BaseMismatch.Resource,
        StoredBase(basis(representation = OptInSet(shipped.bits and OptIn.TextDeltas.bit.inv())), Sum(Seq(5), 10)) to BaseMismatch.Representation,
        StoredBase(basis(schema = 2), Sum(Seq(5), 10)) to BaseMismatch.Schema,
        StoredBase(basis(of = Owner(owner.env, 2)), Sum(Seq(5), 10)) to BaseMismatch.Owner,
        StoredBase(basis(build = "0.9.0"), Sum(Seq(5), 10)) to BaseMismatch.ServerIdentity,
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
  fun anAgedOrClockSkewedBaseStillResumesBySequence() {
    val week = 7L * 24 * 60 * 60 * 1000
    for (now in listOf(500L + week, 100L)) {
      val host = Host().also { it.now = now }
      val machine = Subscription(Spec(), host, owner, FormLedger(), AttemptIds(), StreamLimits())
      machine.durable(Seq(5))
      machine.attach(1, info)
      machine.values(host.attempt, listOf(Value.Add(6, 3), Value.Marker()))
      machine.baseLoaded(host.loads.single().first, host.loads.single().second, StoredBase(basis(receivedAtMs = 500), Sum(Seq(5), 10)), null)
      assertEquals(Freshness.Current, machine.freshness)
      assertEquals(Sum(Seq(6), 13), machine.state)
      assertTrue(host.faults.isEmpty())
    }
  }

  @Test
  fun aSnapshotThatIsRejectedLeavesTheStateItWouldHaveReplacedAndTheWorkBegunOnIt() {
    val machine = live()
    val begunOn = machine.baseGen
    machine.values(host.attempt, listOf(Value.Snapshot(9, 99, valid = false)))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertIs<StreamFault.Rejected>(host.faults.single())
    assertTrue(machine.amend(begunOn, Sum(Seq(5), 11), Changes.Amended))
    machine.values(host.attempt, listOf(Value.Snapshot(9, 99)))
    assertEquals(Sum(Seq(9), 99), machine.state)
    assertFalse(machine.amend(begunOn, Sum(Seq(5), 12), Changes.Amended))
    assertEquals(Sum(Seq(9), 99), machine.state)
  }

  @Test
  fun anOwnersEditIsReportedAsItsOwnKindOfChange() {
    val machine = live()
    assertTrue(machine.amend(machine.baseGen, Sum(Seq(5), 11), Changes.Amended))
    assertTrue(machine.amend(machine.baseGen, Sum(Seq(5), 12), Changes.Marked))
    val changes = machine.takeChanges()
    assertTrue(changes.any(Changes.Amended) && changes.any(Changes.Marked))
    assertFalse(changes.any(Changes.Content))
    assertEquals(Sum(Seq(5), 12), machine.state)
    assertTrue(machine.takeChanges().isEmpty)
  }

  @Test
  fun theFirstUnreadableChunkAsksAgainFromTheCursorAndTheSecondAsksFresh() {
    val machine = live()
    machine.undecodable(host.attempt, "truncated", null)
    assertEquals("after=5 forms=${shipped.bits}", host.payloads.last())
    assertEquals(Freshness.Syncing, machine.freshness)
    assertTrue(machine.isStorable)
    machine.undecodable(host.attempt, "truncated", null)
    assertFalse(machine.isStorable)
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
    assertTrue(machine.isStorable)
  }

  @Test
  fun anUnreadableChunkOnATaintedBaseAsksFreshAtOnce() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Bad()))
    assertFalse(machine.isStorable)
    machine.undecodable(host.attempt, "truncated", null)
    assertTrue(host.payloads.last().startsWith("after=-1"))
  }

  @Test
  fun aRejectedValueNeverMovesTheCursorAndTaintsTheBaseUntilAFreshSnapshot() {
    val machine = live()
    machine.values(host.attempt, listOf(Value.Bad(), Value.Add(6, 1)))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertFalse(machine.isStorable)
    assertEquals(Freshness.Stale(StaleReason.Diverged), machine.freshness)
    assertEquals(Subscription.NO_SESSION, machine.currentOn)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    machine.values(host.attempt, listOf(Value.Snapshot(8, 20), Value.Marker()))
    assertTrue(machine.isStorable)
  }

  @Test
  fun aStateThatMissedARejectedValueIsNotCurrentUntilItWasAskedForWholeAgain() {
    val machine = live()
    assertFalse(machine.recoverIfDiverged(), "a current state is not asked for again")
    machine.values(host.attempt, listOf(Value.Bad()))
    val asked = host.payloads.size
    assertTrue(machine.recoverIfDiverged())
    assertEquals(asked + 1, host.payloads.size)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Freshness.Syncing, machine.freshness)
    assertFalse(machine.recoverIfDiverged(), "one request is enough")
    assertEquals(Sum(Seq(5), 10), machine.state)
    machine.values(host.attempt, listOf(Value.Snapshot(8, 20), Value.Marker()))
    assertEquals(Freshness.Current, machine.freshness)
    assertEquals(1, machine.currentOn)
  }

  @Test
  fun aRefusedReplacementIsNotMadeCurrentByTheMarkerBehindIt() {
    for (known in listOf(true, false)) {
      val machine = live()
      machine.sessionLost(1)
      machine.attach(2, if (known) info else null)
      assertTrue(host.payloads.last().startsWith("after=5"))
      val asked = host.payloads.size
      machine.values(host.attempt, listOf(Value.Snapshot(9, 99, valid = false), Value.Marker()))
      if (!known) machine.serverInfo(2, info)
      assertEquals(Sum(Seq(5), 10), machine.state)
      assertEquals(Subscription.NO_SESSION, machine.currentOn, "known=$known")
      assertTrue(machine.freshness != Freshness.Current, "known=$known")
      assertFalse(machine.isStorable)
      assertEquals(asked + 1, host.payloads.size, "known=$known")
      assertTrue(host.payloads.last().startsWith("after=-1"))
      machine.values(host.attempt, listOf(Value.Snapshot(9, 99), Value.Marker()))
      assertEquals(2, machine.currentOn)
    }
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
    assertEquals("after=-1 forms=${(OptInSet(shipped.bits and OptIn.TextDeltas.bit.inv())).bits}", host.payloads.last())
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
    refused.ended(host.attempt, StreamEnd.Refused(RefusalKind.Forbidden, "EnvironmentAuthorizationError", ExitResult.Failure(emptyList())))
    assertEquals(Freshness.Forbidden, refused.freshness)
    assertNull(refused.state)
    assertFalse(refused.isStorable)
    assertTrue(refused.takeChanges().any(Changes.Cleared))
    val asked = host.payloads.size
    refused.sessionLost(1)
    refused.attach(2, info)
    assertEquals(asked, host.payloads.size)
    assertEquals(Freshness.Forbidden, refused.freshness)

    val host = Host()
    val failing = Subscription(Spec(), host, owner, forms, AttemptIds(), StreamLimits(projectionErrors = 2))
    failing.attach(1, info)
    failing.ended(host.attempt, StreamEnd.Refused(RefusalKind.Projection, "OrchestrationV2GetThreadProjectionError", ExitResult.Failure(emptyList())))
    assertEquals(Freshness.Syncing, failing.freshness)
    failing.ended(host.attempt, StreamEnd.Refused(RefusalKind.Projection, "OrchestrationV2GetThreadProjectionError", ExitResult.Failure(emptyList())))
    assertIs<Freshness.Failed>(failing.freshness)
  }

  @Test
  fun aHostWithoutMarkersIsCurrentAfterItsFirstBatchAndIsAlwaysAskedFresh() {
    val machine = machine(Spec(marker = false))
    machine.attach(1, null)
    machine.serverInfo(1, info)
    assertEquals(Freshness.Syncing, machine.freshness)
    assertEquals(host.attempt, host.deadlineFor)
    assertEquals(1, host.payloads.size)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10)))
    assertEquals(Freshness.Current, machine.freshness)
    machine.sessionLost(1)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.values(host.attempt, listOf(Value.Snapshot(6, 11)))
    assertEquals(Sum(Seq(6), 11), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
  }

  @Test
  fun aFirstBatchThatArrivesBeforeTheHostSaidItSendsNoMarkersStillCompletesOnce() {
    val machine = machine(Spec(marker = false))
    machine.attach(1, null)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10)))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.serverInfo(1, info)
    assertEquals(Freshness.Current, machine.freshness)
    assertEquals(1, machine.completions)
  }

  @Test
  fun aResumeBegunBeforeTheHostSaidItSendsNoMarkersIsAskedAgainFresh() {
    val machine = live(Spec(marker = false))
    machine.sessionLost(1)
    machine.attach(2, null)
    assertTrue(host.payloads.last().startsWith("after=5"))
    machine.serverInfo(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Freshness.Syncing, machine.freshness)
    assertTrue(host.faults.isEmpty())
  }

  @Test
  fun aResumeAHostWithoutMarkersAnsweredBeforeItSaidSoIsAbandonedAndItsReplayIsNeverApplied() {
    val machine = live(Spec(marker = false))
    machine.sessionLost(1)
    machine.attach(2, null)
    assertTrue(host.payloads.last().startsWith("after=5"))
    machine.values(host.attempt, listOf(Value.Add(6, 1)))
    machine.serverInfo(2, info)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertEquals(Freshness.Syncing, machine.freshness)
    assertEquals(Subscription.NO_SESSION, machine.currentOn)
    machine.values(host.attempt, listOf(Value.Snapshot(7, 12)))
    assertEquals(Freshness.Current, machine.freshness)
    assertEquals(2, machine.currentOn)
    assertTrue(host.faults.isEmpty())
  }

  @Test
  fun aReplacementAHostWithoutMarkersSentBeforeItSaidSoStands() {
    val machine = live(Spec(marker = false))
    machine.sessionLost(1)
    machine.attach(2, null)
    val asked = host.payloads.size
    machine.values(host.attempt, listOf(Value.Snapshot(7, 12)))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.serverInfo(2, info)
    assertEquals(asked, host.payloads.size)
    assertEquals(Sum(Seq(7), 12), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
    assertEquals(2, machine.currentOn)
  }

  @Test
  fun aFreshAttemptTakesNoEventAndNoMarkerBeforeItsOwnSnapshot() {
    val machine = live()
    machine.rewindow()
    machine.takeChanges()
    machine.values(host.attempt, listOf(Value.Add(6, 1)))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertIs<StreamFault.Rejected>(host.faults.single())
    assertEquals(Freshness.Syncing, machine.freshness)
    val asked = host.payloads.size
    machine.values(host.attempt, listOf(Value.Marker()))
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertEquals(1L, machine.completions)
    assertEquals(asked + 1, host.payloads.size)
    assertTrue(host.payloads.last().startsWith("after=-1"))
    assertFalse(machine.isStorable)
  }

  @Test
  fun aSnapshotIsABaseOnlyOnceItsOwnSessionSaidWhichHostItCameFrom() {
    val machine = machine()
    machine.attach(1, null)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    assertEquals(Freshness.Current, machine.freshness)
    assertFalse(machine.isStorable)
    assertNull(machine.basis())
    machine.sessionLost(1)
    machine.attach(2, info.copy(build = "2.0.0"))
    assertFalse(machine.isStorable)
    assertNull(machine.basis())
    assertTrue(host.payloads.last().startsWith("after=-1"))

    val host = Host()
    val told = Subscription(Spec(), host, owner, forms, AttemptIds(), StreamLimits())
    told.attach(1, null)
    told.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    told.takeChanges()
    told.serverInfo(1, info)
    assertTrue(told.isStorable)
    assertEquals("1.0.0", told.basis()?.serverBuild)
    assertTrue(told.takeChanges().any(Changes.Basis))
  }

  @Test
  fun aSnapshotThatReplacesALiveStateIsAWholeBaseAtOnce() {
    val machine = machine()
    machine.attach(1, info)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    machine.takeChanges()
    machine.values(host.attempt, listOf(Value.Snapshot(8, 40)))
    assertEquals(Sum(Seq(8), 40), machine.state)
    assertEquals(Freshness.Current, machine.freshness)
    assertTrue(machine.isStorable)
    assertTrue(machine.takeChanges().any(Changes.Replaced))
    machine.sessionLost(1)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=8"))
  }

  @Test
  fun theSessionAStateIsCurrentOnIsNamedOnlyWhileItIsCurrent() {
    val machine = machine()
    machine.attach(4, info)
    assertEquals(Subscription.NO_SESSION, machine.currentOn)
    machine.values(host.attempt, listOf(Value.Snapshot(5, 10), Value.Marker()))
    assertEquals(4, machine.currentOn)
    machine.refresh()
    assertEquals(Subscription.NO_SESSION, machine.currentOn)
    machine.values(host.attempt, listOf(Value.Marker()))
    assertEquals(4, machine.currentOn)
    machine.sessionLost(4)
    assertEquals(Subscription.NO_SESSION, machine.currentOn)
  }

  @Test
  fun inputsFromAnEarlierAttemptGenerationOrSessionChangeNothing() {
    val machine = live()
    val old = host.attempt
    machine.refresh()
    machine.takeChanges()
    machine.values(old, listOf(Value.Add(6, 5)))
    machine.undecodable(old, "late", null)
    machine.ended(old, StreamEnd.Completed)
    machine.deadline(old)
    machine.retry(999)
    machine.sessionLost(7)
    machine.serverInfo(7, info.copy(build = "9"))
    machine.baseLoaded(host.attempt, machine.baseGen, null, BaseMismatch.Absent)
    assertTrue(machine.takeChanges().isEmpty)
    assertEquals(Sum(Seq(5), 10), machine.state)
    assertTrue(host.faults.isEmpty())
  }

  @Test
  fun aRefreshAsksAgainOnTheSameSessionAndCompletesWithoutContent() {
    val machine = live()
    val completions = machine.completions
    val first = host.attempt
    machine.refresh()
    assertEquals(listOf(first), host.cancelled)
    assertTrue(host.payloads.last().startsWith("after=5"))
    assertEquals(Freshness.Syncing, machine.freshness)
    machine.takeChanges()
    machine.values(host.attempt, listOf(Value.Marker()))
    assertEquals(completions + 1, machine.completions)
    assertFalse(machine.takeChanges().any(Changes.Content))
    machine.sessionLost(1)
    val asked = host.payloads.size
    machine.refresh()
    assertEquals(asked, host.payloads.size)
  }

  @Test
  fun aTerminalStateEndsTheStreamForGoodAndRefusesWorkBegunBeforeIt() {
    val machine = live()
    val begunOn = machine.baseGen
    machine.values(host.attempt, listOf(Value.Gone(6), Value.Add(7, 1)))
    assertFalse(machine.amend(begunOn, Sum(Seq(6), 99), Changes.Amended))
    assertFalse(machine.amend(machine.baseGen, Sum(Seq(6), 99), Changes.Amended))
    assertEquals(Freshness.Deleted, machine.freshness)
    assertEquals(Sum(Seq(6), 10, gone = true), machine.state)
    assertFalse(machine.isStorable)
    assertTrue(machine.takeChanges().any(Changes.Terminal))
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
    assertTrue(machine.isStorable)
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
    assertFalse(machine.isStorable)
  }

  @Test
  fun aResourceTheGrantWasRefusedEarlierIsNeverAskedFor() {
    val machine = machine()
    machine.durable(Seq(5))
    machine.forbidden()
    machine.attach(1, info)
    assertTrue(host.payloads.isEmpty())
    assertTrue(host.loads.isEmpty())
    assertEquals(Freshness.Forbidden, machine.freshness)
    machine.renew()
    assertTrue(host.payloads.isEmpty())
  }

  @Test
  fun aSessionThatWentAwayUnderTheStreamIsNotAFaultOfTheStream() {
    val machine = live()
    machine.ended(host.attempt, StreamEnd.Lost)
    assertTrue(host.faults.isEmpty())
    assertEquals(Freshness.Stale(StaleReason.Offline), machine.freshness)
    machine.attach(2, info)
    assertTrue(host.payloads.last().startsWith("after=5"))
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
    assertFalse(machine.isStorable)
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
