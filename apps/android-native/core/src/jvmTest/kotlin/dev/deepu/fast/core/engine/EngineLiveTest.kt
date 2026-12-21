package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.HostWire.flag
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.persist.paint
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineLiveTest {
  private val lifecycle = Trace("lifecycle")

  private fun delta(sequence: Long, offset: Int, chunk: String): JsonObject =
    json("""{"kind":"text-delta","sequence":$sequence,"target":"message","id":"m2","mirrorItemId":"i2","offset":$offset,"chunk":"$chunk","occurredAt":"2026-12-15T08:00:00.000Z"}""")

  @Test
  fun tokensReachTheViewOneByOneWithNoSqlAndTheBaseIsStoredOnceWhenTheRunEnds() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertNull(rig.storage.cache.manifest(rig.owner, T1)?.seq)
    val writes = rig.driver.writes
    val revision = lease.view.value.revision
    var text = "Hi😀"
    repeat(300) { index ->
      val chunk = "tok$index "
      thread.happen(delta(71L + index, text.length, chunk))
      text += chunk
      rig.pass(15)
      assertEquals(text, lease.view.value.live().messages["m2"]?.text.toString())
    }
    assertEquals(300, lease.view.value.revision - revision)
    assertEquals(writes, rig.driver.writes)
    thread.happen(lifecycle.event(73).at(371))
    rig.pass(2_000)
    assertEquals(371, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    assertTrue(rig.driver.writes - writes <= 5, "storing the base took ${rig.driver.writes - writes} writes")
    assertSameThread(thread.expected(), lease.view.value.live())
    assertEquals(1, rig.host.connections.size)
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  private class Outcome(val serverFrames: Int, val clientFrames: Int, val connections: Int)

  private suspend fun TestScope.busyMinute(label: String, arrange: (FakeHost) -> Unit): Outcome {
    val rig = EngineRig(this)
    arrange(rig.host)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(20)
    for (sequence in 61L..65L) {
      thread.happen(lifecycle.event(sequence))
      rig.pass(7)
    }
    rig.shell.happen(Golden.values("shell/thread-updated").first())
    val sent = lease.submit(ThreadIntent.Send("hello", emptyList(), SendMode.Auto, 1))
    val operation = assertIs<SubmitResult.Submitted>(assertIs<IntentResult.Sent>(sent).result).operation.id
    rig.pass(7)
    for (sequence in 66L..70L) {
      thread.happen(lifecycle.event(sequence))
      rig.pass(7)
    }
    thread.happen(delta(71, 4, "!"), delta(72, 5, "?"))
    rig.shell.happen(Golden.values("shell/cursor").first())
    rig.pass(7)
    thread.happen(lifecycle.event(73).at(73))
    rig.pass(120_000)
    assertEquals(Freshness.Current, lease.view.value.freshness, label)
    assertSameThread(thread.expected(), lease.view.value.live(), label)
    assertEquals(rig.shell.expected(), rig.engine.shell.value.state, label)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness, label)
    assertEquals(listOf<String?>("hello"), rig.ledger.texts(), label)
    assertEquals(ReceiptStatus.Accepted, rig.engine.receipts.value[operation]?.status, label)
    assertEquals(73, rig.storage.cache.manifest(rig.owner, T1)?.seq, label)
    assertEquals(emptyList(), rig.errors.map { it.toString() }, label)
    val outcome = Outcome(rig.host.sent.size, rig.host.received, rig.host.connections.size)
    rig.engine.close()
    rig.storage.close()
    return outcome
  }

  @Test
  fun aSocketKilledAtAnyServerFrameConvergesToTheSameThreadAndSendsTheMessageOnce() = runTest {
    val calm = busyMinute("calm") {}
    assertEquals(1, calm.connections)
    for (frame in 0 until calm.serverFrames) {
      val outcome = busyMinute("killed at server frame $frame") { it.faults.killAtServerFrame = frame }
      assertTrue(outcome.connections >= 2, "server frame $frame was never reached")
    }
  }

  @Test
  fun aSocketKilledAfterAnyClientFrameConvergesToTheSameThreadAndSendsTheMessageOnce() = runTest {
    val calm = busyMinute("calm") {}
    for (frame in 0 until calm.clientFrames) {
      val outcome = busyMinute("killed after client frame $frame") { it.faults.killAfterClientFrame = frame }
      assertTrue(outcome.connections >= 2, "client frame $frame was never reached")
    }
  }

  @Test
  fun slowAndReorderedFramesConvergeToTheSameThread() = runTest {
    for (stride in 2..5) {
      busyMinute("every frame late, every ${stride}th later still") { host ->
        host.latencyMs = 35
        host.faults.delay(140) { it.index % stride == 1 }
      }
    }
  }

  @Test
  fun aSubscribeThatNeverCompletesIsAskedAgainOnTheSameSocketWhilePongsKeepComing() = runTest {
    val rig = EngineRig(this)
    rig.liveness = Liveness(idleBeforePingMs = 10_000)
    val thread = rig.thread(lifecycle, through = 60)
    thread.answers = false
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(29_000)
    assertTrue(rig.faultsOf(T1).isEmpty())
    assertEquals(Freshness.Syncing, lease.view.value.freshness)
    rig.pass(2_000)
    assertTrue(rig.host.sent.any { it.tag == "Pong" })
    assertEquals(listOf<StreamFault>(StreamFault.Stalled), rig.faultsOf(T1))
    assertEquals(2, thread.asks.size)
    thread.answers = true
    rig.pass(31_000)
    assertEquals(listOf<StreamFault>(StreamFault.Stalled, StreamFault.Stalled), rig.faultsOf(T1))
    rig.pass(1_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertEquals(1, rig.host.connections.size)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.assertQuiet()
  }

  @Test
  fun aFormThatFaultsTwiceIsNoLongerAskedForWhileEveryOtherFormStillIs() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 70)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.inject(delta(71, 99, "x"))
    rig.pass(1_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertTrue(thread.requests.last().flag("acceptTextDeltas"))
    thread.inject(delta(71, 99, "x"))
    rig.pass(2_000)
    assertEquals(3, thread.asks.size)
    assertEquals(listOf<Long?>(null, null, null), thread.asks)
    val last = thread.requests.last()
    assertFalse(last.flag("acceptTextDeltas"))
    assertTrue(last.flag("acceptDedupedBodies") && last.flag("acceptCompactIds") && last.flag("requestCompletionMarker"))
    assertEquals(1, rig.faultsOf(T1).count { it == StreamFault.FormDisabled(OptIn.TextDeltas) })
    assertEquals(2, rig.faultsOf(T1).count { it is StreamFault.Rejected && it.form == OptIn.TextDeltas })
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertNull(rig.storage.cache.manifest(rig.owner, T1), "nothing is stored while the run goes on")
    rig.assertQuiet()
  }

  @Test
  fun faultsAreCountedAcrossAReconnectUntilTheStreamGivesUpAndANewLeaseStartsItAgain() = runTest {
    val rig = EngineRig(this)
    rig.limits = StreamLimits(maxFaults = 3)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.endStreams()
    rig.pass(1_000)
    thread.endStreams()
    rig.pass(1_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    rig.host.killAll()
    rig.pass(3_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(2, rig.host.connections.size)
    thread.endStreams()
    rig.pass(1_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    thread.endStreams()
    rig.pass(1_000)
    assertIs<Freshness.Failed>(lease.view.value.freshness)
    assertEquals(4, rig.faultsOf(T1).count { it == StreamFault.PrematureEnd })
    assertIs<StreamFault.GaveUp>(rig.faultsOf(T1).last())
    val asks = thread.asks.size
    rig.pass(60_000)
    assertEquals(asks, thread.asks.size)
    assertSameThread(thread.expected(), lease.view.value.live())
    val again = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals(Freshness.Current, again.view.value.freshness)
    assertEquals(asks + 1, thread.asks.size)
    rig.assertQuiet()
  }

  @Test
  fun aShellResumeAppliesIdentitiesAtOnceHoldsReplayUntilTheHostIsKnownAndEndsWhereTheHostVouchedFor() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    rig.pass(1_000)
    val before = assertNotNull(rig.engine.shell.value.state)
    assertEquals(Seq(40), before.cursor)
    assertNull(before.projects["p1"]?.repositoryIdentity)
    val refresh = Golden.values("shell/refresh-only").first()
    val identified = json(refresh.toString().replace("\"workspaceRoot\":\"/work/app\"", "\"workspaceRoot\":\"/work/app\",\"repositoryIdentity\":{\"canonicalKey\":\"k1\"}"))
    rig.shell.enrichment = identified
    rig.shell.through = 47
    rig.host.faults.delay(60) { it.connection == 1 && (it.tag == "Chunk" || it.tag == "Exit") && (it.text.contains("serverVersion") || it.text.contains("snapshotUnchanged")) }
    rig.host.killAll()
    rig.shell.happened += Golden.values("shell/thread-updated").first()
    rig.shell.happened += Golden.values("shell/cursor").first()
    val seen = ArrayList<ShellView>()
    repeat(400) {
      rig.pass(2)
      seen += rig.engine.shell.value
    }
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    val codec = ShellStreamCodec()
    var expected = before
    for (value in listOf(identified) + rig.shell.happened) (ShellReducer.reduce(expected, codec.decode(value.toString())) as? ShellReduction.Applied)?.let { expected = it.state }
    val identitiesFirst = seen.firstOrNull { it.state?.projects?.get("p1")?.repositoryIdentity != null && it.state.cursor == Seq(40) }
    assertNotNull(identitiesFirst, "identities were never shown ahead of the replay")
    assertEquals(Freshness.Syncing, identitiesFirst.freshness)
    assertEquals(expected.copy(cursor = Seq(47)), rig.engine.shell.value.state)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun anArchivedThreadStaysOpenAndStoredAndADeletedOneIsGoneFromMemoryDiskAndEveryIntent() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    thread.happen(lifecycle.event(75))
    rig.shell.happen(Golden.values("shell/thread-archived-move").first())
    rig.pass(1_000)
    val archived = lease.view.value
    assertEquals(Freshness.Current, archived.freshness)
    assertTrue(archived.live().meta.archivedAt.isPresent)
    assertEquals(75, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    assertNull(rig.engine.shell.value.state?.threads?.get("t1"))
    assertEquals(1, thread.openStreams)
    assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("still here", emptyList(), SendMode.Auto, 1)))

    thread.happen(lifecycle.event(123))
    rig.shell.happen(Golden.values("shell/thread-removed").first().at(52))
    rig.pass(1_000)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    assertTrue(lease.view.value.live().isDeleted)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    assertNull(rig.storage.cache.paint(rig.owner, T1))
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
    assertEquals(0, thread.openStreams)
    assertEquals(Refusal.ThreadDeleted, assertIs<IntentResult.Refused>(lease.submit(ThreadIntent.Send("too late", emptyList(), SendMode.Auto, 2))).reason)
    val asks = thread.asks.size
    rig.host.killAll()
    rig.pass(5_000)
    assertEquals(asks, thread.asks.size)
    assertEquals(Freshness.Deleted, lease.view.value.freshness)
    rig.assertQuiet()
  }
}
