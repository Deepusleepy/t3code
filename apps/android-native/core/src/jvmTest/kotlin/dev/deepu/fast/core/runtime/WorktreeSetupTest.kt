package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.SetupStage
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.setup.StepKind
import dev.deepu.fast.core.setup.StepStatus
import dev.deepu.fast.core.setup.shown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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

  private fun report(phase: String, script: String, percent: Int? = null, tail: String = "", error: String? = null) =
    Json.parseToJsonElement(
      """{"threadId":"thread-1","phase":"$phase","startedAt":"2026-12-15T08:00:00.000Z","endedAt":null,"branch":"b","baseRef":"main","worktreePath":"/w",
      "setupScript":{"name":"Install","command":"pnpm i","terminalId":"t"},"stages":[
      {"id":"checkout","status":"running","startedAt":null,"endedAt":null,"percent":$percent,"detail":null,"tail":[]},
      {"id":"setup-script","status":"$script","startedAt":null,"endedAt":null,"percent":null,"detail":null,"tail":[$tail]},
      {"id":"agent","status":"pending","startedAt":null,"endedAt":null,"percent":null,"detail":null,"tail":[]}],
      "error":${error?.let { "\"$it\"" }},"sequence":1,"attemptId":"a"}""",
    )

  private fun TestScope.watch(rig: CoreRig, seen: MutableList<SetupProgress?>): Job =
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.worktreeSetup(rig.ref(1)).collect { seen += it } }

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
    assertTrue(seen.any { it != null })
  }

  @Test
  fun aReportIsShownOnlyWhileItIsAboutThisTry() {
    fun setup(stage: SetupStage) = SetupModel(RunId("r"), stage, worktree = true)
    val running = SetupProgress(running = true, failed = false, emptyList(), null)
    val failed = SetupProgress(running = false, failed = true, emptyList(), "no")
    val done = SetupProgress(running = false, failed = false, emptyList(), null)
    assertEquals(listOf(running, null, null), listOf(running, failed, done).map(setup(SetupStage.Preparing)::shown))
    assertEquals(listOf(running, failed, null), listOf(running, failed, done).map(setup(SetupStage.Started)::shown))
    assertEquals(listOf(null, failed, done), listOf(running, failed, done).map(setup(SetupStage.Failed)::shown))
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
}
