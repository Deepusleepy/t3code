package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.SetupStage
import dev.deepu.fast.core.setup.SetupPhase
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.setup.SetupStep
import dev.deepu.fast.core.setup.StepKind
import dev.deepu.fast.core.setup.StepStatus
import dev.deepu.fast.core.setup.shown
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull

@OptIn(ExperimentalCoroutinesApi::class)
class WorktreeSetupTest {
  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun report(phase: String, script: String, percent: Int? = null, tail: String = "", error: String? = null, startedAt: Long = 0) =
    Json.parseToJsonElement(
      """{"threadId":"thread-1","phase":"$phase","startedAt":"${Instant.ofEpochMilli(startedAt)}","endedAt":null,"branch":"b","baseRef":"main","worktreePath":"/w",
      "setupScript":{"name":"Install","command":"pnpm i","terminalId":"t"},"stages":[
      {"id":"checkout","status":"running","startedAt":null,"endedAt":null,"percent":$percent,"detail":null,"tail":[]},
      {"id":"setup-script","status":"$script","startedAt":null,"endedAt":null,"percent":null,"detail":null,"tail":[$tail]},
      {"id":"agent","status":"pending","startedAt":null,"endedAt":null,"percent":null,"detail":null,"tail":[]}],
      "error":${error?.let { "\"$it\"" }},"sequence":1,"attemptId":"try-$startedAt"}""",
    )

  private fun setup(stage: SetupStage, endedAt: Long? = null, run: String = "r") = SetupModel(RunId(run), stage, worktree = true, endedAt)

  private fun TestScope.watch(rig: CoreRig, seen: MutableList<SetupProgress?>, setups: Flow<SetupModel?> = flowOf(setup(SetupStage.Preparing))): Job =
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.worktreeSetup(rig.ref(1), setups).collect { seen += it } }

  @Test
  fun aWatchedSetupFollowsTheHostAcrossAReconnectAndLeavesWithItsScreen() = runTest {
    val rig = paired()
    val streams = ArrayList<HostStream>()
    rig.host.onStream("subscribeWorktreeSetup") { streams += it }
    assertTrue(rig.host.requestsFor("subscribeWorktreeSetup").isEmpty())
    val seen = ArrayList<SetupProgress?>()
    val watch = watch(rig, seen)
    rig.pass(50)
    streams.single().emit(report("running", "pending", percent = 40))
    streams.single().emit(report("running", "running", percent = 80, tail = "\"one\",\"two\""))
    rig.pass(50)
    val live = assertNotNull(seen.last())
    assertEquals(listOf(StepKind.Checkout to StepStatus.Running, StepKind.Script to StepStatus.Running), live.steps.map { it.kind to it.status })
    assertEquals(80, live.steps.first().percent)
    assertEquals("Install" to listOf("one", "two"), live.steps.last().let { it.name to it.tail })
    assertTrue(live.running)

    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(2, streams.size)
    streams.last().emit(report("failed", "failed", error = "Setup script failed"))
    rig.pass(50)
    streams.last().emit(JsonNull)
    rig.pass(50)
    val ended = assertNotNull(seen.last(), "the host forgets a finished setup, the screen keeps it")
    assertEquals("Setup script failed", ended.error)
    assertTrue(ended.failed && !ended.running)

    watch.cancel()
    rig.pass(50)
    assertTrue(!streams.last().open)
    assertTrue(rig.errors.isEmpty(), rig.errors.toString())
  }

  @Test
  fun aSetupStillGoingDoesNotHideADeadConnection() = runTest {
    val rig = paired()
    rig.host.onStream("subscribeWorktreeSetup") { it.emit(report("running", "pending")) }
    watch(rig, ArrayList())
    rig.screen(rig.ref(1))
    rig.pass(5_000)
    val before = rig.host.connections.size
    rig.host.faults.drop { it.connection < before }
    rig.core.touched()
    rig.pass(300)
    assertEquals(before + 1, rig.host.connections.size)
  }

  @Test
  fun aRunningSetupTheHostDroppedIsNotShownAsStillGoing() = runTest {
    val rig = paired()
    rig.host.onStream("subscribeWorktreeSetup") {
      it.emit(report("running", "pending"))
      it.emit(JsonNull)
    }
    val seen = ArrayList<SetupProgress?>()
    watch(rig, seen)
    rig.pass(50)
    assertNull(seen.last())
  }

  @Test
  fun anOldTrysFailureNeverShowsOnTheNextTry() = runTest {
    val rig = paired()
    val streams = ArrayList<HostStream>()
    rig.host.onStream("subscribeWorktreeSetup") {
      streams += it
      it.emit(report("failed", "failed", error = "first"))
    }
    val setups = MutableStateFlow(setup(SetupStage.Failed, endedAt = 1))
    val seen = ArrayList<SetupProgress?>()
    watch(rig, seen, setups)
    rig.pass(50)
    assertEquals("first", seen.last()?.error)
    setups.value = setup(SetupStage.Preparing)
    rig.pass(50)
    assertNull(seen.last())
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(2, streams.size)
    setups.value = setup(SetupStage.Failed, endedAt = 3)
    rig.pass(50)
    assertNull(seen.last(), "the host sent the first try's report again and has none about the second")
    streams.last().emit(report("failed", "failed", error = "second", startedAt = 2))
    rig.pass(50)
    assertEquals("second", seen.last()?.error)
    setups.value = setup(SetupStage.Failed, endedAt = 5)
    rig.pass(50)
    assertNull(seen.last(), "a try that ended before the screen heard it had begun")
  }

  @Test
  fun aRetryThatFailedWhileThePhoneWasAwayKeepsItsReasonWhicheverArrivesFirst() = runTest {
    for (reportFirst in listOf(true, false)) {
      val rig = paired()
      val streams = ArrayList<HostStream>()
      rig.host.onStream("subscribeWorktreeSetup") { streams += it }
      val setups = MutableStateFlow(setup(SetupStage.Failed, endedAt = 1))
      val seen = ArrayList<SetupProgress?>()
      val watching = watch(rig, seen, setups)
      rig.pass(50)
      streams.last().emit(report("failed", "failed", error = "first"))
      rig.pass(50)
      val arrivals = listOf({ streams.last().emit(report("failed", "failed", error = "second", startedAt = 2)) }, { setups.value = setup(SetupStage.Failed, endedAt = 3) })
      for (arrive in if (reportFirst) arrivals else arrivals.reversed()) {
        arrive()
        rig.pass(50)
      }
      assertEquals("second", seen.last()?.error, "report first: $reportFirst")
      streams.last().emit(report("failed", "failed", error = "first"))
      rig.pass(50)
      assertEquals("second", seen.last()?.error, "the first try's report came again")
      watching.cancel()
    }
  }

  @Test
  fun aSetupThatWorkedIsNoLongerAskedAboutUntilAnotherOneStarts() = runTest {
    val rig = paired()
    val streams = ArrayList<HostStream>()
    rig.host.onStream("subscribeWorktreeSetup") { streams += it }
    val setups = MutableStateFlow(setup(SetupStage.Preparing))
    val seen = ArrayList<SetupProgress?>()
    watch(rig, seen, setups)
    rig.pass(50)
    setups.value = setup(SetupStage.Started)
    streams.single().emit(report("running", "running"))
    rig.pass(50)
    assertTrue(streams.single().open, "the setup script still runs")
    streams.single().emit(report("done", "done"))
    rig.pass(50)
    assertTrue(!streams.single().open)
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(1, streams.size)
    setups.value = setup(SetupStage.Preparing, run = "r2")
    rig.pass(50)
    assertEquals(2, streams.size)
  }

  @Test
  fun aReportIsShownOnlyWhileItIsAboutThisTry() {
    val running = SetupProgress(SetupPhase.Running, emptyList(), null, Timestamp.None)
    val failed = SetupProgress(SetupPhase.Failed, emptyList(), "no", Timestamp.None)
    val done = SetupProgress(SetupPhase.Done, emptyList(), null, Timestamp.None)
    val scriptFailed = SetupProgress(SetupPhase.Done, listOf(SetupStep(StepKind.Script, StepStatus.Failed, null, null, null, emptyList())), null, Timestamp.None)
    assertEquals(listOf(running, null, null), listOf(running, failed, done).map { setup(SetupStage.Preparing).shown(it) })
    assertEquals(listOf(running, null, null, scriptFailed), listOf(running, failed, done, scriptFailed).map { setup(SetupStage.Started).shown(it) }, "the agent never starts after a setup that failed")
    assertEquals(listOf(null, failed, done), listOf(running, failed, done).map { setup(SetupStage.Failed).shown(it) })
  }

  @Test
  fun retryAsksTheHostToPrepareTheSameRunAgainAndAnotherRetryIsANewCommand() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val asked = ThreadCommand.RetrySetup(RunId("run-1"))
    val ledger = CommandLedger(rig.host) { CommandLedger.refusal(it) }
    val id = assertNotNull(rig.core.perform(ref, asked))
    rig.settle()
    assertEquals(ActionPhase.Sending, rig.core.actions.value.retrySetup(ref, asked.run)?.phase)
    rig.pass()
    assertEquals(ActionFailure.Refused, (rig.core.actions.value.retrySetup(ref, asked.run)?.phase as ActionPhase.Failed).reason)
    assertTrue(ledger.committed.isEmpty())
    val accepting = CommandLedger(rig.host) { null }
    rig.core.retryAction(id)
    rig.pass()
    assertNull(rig.core.actions.value.retrySetup(ref, asked.run))
    val sent = accepting.committed.values.single()
    assertEquals(listOf("prepared-run.retry", ref.threadId.value, "run-1"), listOf(sent.string("type"), sent.string("threadId"), sent.string("runId")))
    val ids = rig.host.requestsFor(CommandLedger.DISPATCH).filter { it.payload.string("type") == "prepared-run.retry" }.map { it.payload.string("commandId") }
    assertEquals(2, ids.size)
    assertNotEquals(ids[0], ids[1])
  }

  @Test
  fun aSetupRetryWhoseAnswerWasLostIsANewCommandSoTheHostNeverReplaysTheOldAnswer() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    rig.host.faults.drop { it.connection == lostOn && it.text.contains("thread.updated") }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.RetrySetup(RunId("run-1"))))
    rig.pass(50)
    rig.host.refuseUpgrades = 503
    rig.host.connections.last().kill()
    rig.pass(11_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Unconfirmed, null), rig.core.actions.value.of(id)?.phase)
    rig.host.refuseUpgrades = null
    rig.core.retryAction(id)
    rig.pass(30_000)
    assertNull(rig.core.actions.value.of(id))
    assertEquals(2, rig.world.ledger.committed.values.count { it.string("type") == "prepared-run.retry" })
  }

  @Test
  fun aSetupRetryTheThreadMovedPastLeavesTheActionBar() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val run = rig.world.failSetup(ref.threadId.value, "Couldn't fetch main")
    rig.pass()
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    rig.host.faults.drop { it.connection == lostOn && it.text.contains("thread.updated") }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.RetrySetup(RunId(run))))
    rig.pass(50)
    rig.host.refuseUpgrades = 503
    rig.host.connections.last().kill()
    rig.pass(11_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Unconfirmed, null), rig.core.actions.value.of(id)?.phase)
    rig.host.refuseUpgrades = null
    rig.pass(30_000)
    assertNull(rig.core.actions.value.of(id), "the host is setting it up")
  }

  @Test
  fun aRefusedSetupRetryNeverShowsTheRunsId() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val run = rig.world.failSetup(ref.threadId.value, "Couldn't fetch main")
    rig.pass()
    CommandLedger(rig.host) { CommandLedger.refusal(it, "Run $run has no workspace preparation to retry.") }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.RetrySetup(RunId(run))))
    rig.pass()
    assertEquals(ActionPhase.Failed(ActionFailure.Refused, null), rig.core.actions.value.of(id)?.phase)
  }
}
