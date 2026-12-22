package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class NewThreadTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun NewThreadHandle.start() = start(model.value, model.value.text)

  private fun CoreRig.launches(): List<ClientRequest> = host.requestsFor(FakeWorld.LAUNCH)

  private fun CoreRig.until(handle: NewThreadHandle, limitMs: Long = 60_000, done: (NewThreadModel) -> Boolean): NewThreadModel {
    var waited = 0L
    while (!done(handle.model.value) && waited < limitMs) {
      pass(100)
      waited += 100
    }
    return handle.model.value
  }

  private fun refusal(message: String): (ClientRequest) -> Reply = { request ->
    Reply.Fail(
      JsonObject(
        mapOf(
          "_tag" to JsonPrimitive("OrchestrationV2ThreadLaunchError"),
          "commandId" to JsonPrimitive(request.payload.string("commandId")),
          "projectId" to JsonPrimitive(request.payload.string("projectId")),
          "message" to JsonPrimitive(message),
        )
      )
    )
  }

  @Test
  fun theFirstModelIsDrawnFromThisDevicesDataBeforeAnySocketOpens() = runTest {
    val rig = paired()
    val first = rig.core.newThread()
    first.edit("Write the release notes")
    first.pickRuntime(RuntimeMode.ApprovalRequired)
    first.close()
    rig.pass(1_000)
    rig.kill()
    rig.host.refuseUpgrades = 503
    rig.start()
    rig.settle()
    assertIs<Startup.Ready>(rig.core.startup.value)
    val model = rig.core.newThread().model.value
    assertEquals(env, model.host)
    assertEquals(setOf("Android app", "Marketing site"), model.projects.map { it.title }.toSet())
    assertEquals(listOf("codex" to true, "claude" to false), model.providers.map { it.instanceId to it.usable })
    assertEquals(ModelPick("codex", "gpt-5.4"), model.model)
    assertEquals(RuntimeMode.ApprovalRequired, model.runtime)
    assertEquals("Write the release notes", model.text)
    assertFalse(model.factsLive)
    assertTrue(rig.host.connections.none { it.open })
    assertTrue(rig.launches().isEmpty())
  }

  @Test
  fun startShowsTheFirstMessageImmediatelyBeforeSubscribeThreadAnswers() = runTest {
    val rig = paired()
    rig.host.faults.delay(5_000) { it.tag == "Chunk" && it.text.contains("\"kind\":\"snapshot\"") && it.text.contains("Launch zero-rtt test") }
    val handle = rig.core.newThread()
    handle.edit("Launch zero-rtt test")
    handle.start()
    val started = rig.until(handle) { it.phase is LaunchPhase.Started }.phase
    val ref = assertIs<LaunchPhase.Started>(started).ref
    val thread = rig.core.thread(ref)
    val shown = { thread.model.value.rows.filterIsInstance<UserMessageRow>().map { it.messageId to it.text } }
    val seeded = shown()
    assertEquals(listOf("Launch zero-rtt test"), seeded.map { it.second })
    rig.pass(6_000)
    assertEquals(ThreadStatus.Current, thread.model.value.status)
    assertEquals(seeded, shown())
    thread.close()
    rig.assertQuiet()
  }

  @Test
  fun startMakesOneThreadWhoseFirstMessageShowsAndLeavesAFreshDraft() = runTest {
    val rig = paired()
    val handle = rig.core.newThread()
    val before = handle.model.value
    handle.pickProject(ProjectPick.Existing(ProjectId("project-site")))
    handle.edit("  Sketch the   onboarding flow\nwith three steps  ")
    handle.start()
    val started = rig.until(handle) { it.phase is LaunchPhase.Started }.phase
    val ref = assertIs<LaunchPhase.Started>(started).ref
    val sent = rig.launches().single().payload
    assertEquals(ref.threadId.value, sent.string("threadId"))
    assertEquals("project-site", sent.string("projectId"))
    assertEquals("Sketch the onboarding flow with three steps", sent.string("title"))
    assertEquals("mobile", sent.string("creationSource"))
    assertEquals(mapOf(sent.string("commandId")!! to ref.threadId.value), rig.world.launched)
    val after = handle.model.value
    assertEquals("", after.text)
    assertFalse(after.locked)
    assertEquals(ProjectPick.Existing(ProjectId("project-site")), after.project)
    assertTrue(before.host == after.host)
    val thread = rig.core.thread(ref)
    rig.pass(500)
    assertTrue(thread.model.value.rows.any { it is UserMessageRow && it.text == "Sketch the   onboarding flow\nwith three steps" })
    assertTrue(rig.core.threads.value.rows.any { it.ref == ref })
    assertEquals(LaunchPhase.Editing, rig.core.newThread().model.value.phase)
    rig.assertQuiet()
  }

  @Test
  fun aLaunchWhoseReplyIsLostIsSentAgainWithTheSameIdsAndMakesOneThread() = runTest {
    val rig = paired()
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"resumed\"") }
    val handle = rig.core.newThread()
    handle.edit("Profile the cold start")
    handle.start()
    rig.pass(50)
    rig.host.connections.last().kill()
    val lost = rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), lost.phase)
    assertTrue(lost.locked)
    handle.edit("Something else")
    assertEquals("Profile the cold start", handle.model.value.text)
    rig.pass(30_000)
    handle.start()
    val ref = assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase).ref
    val sent = rig.launches().map { it.payload.toString() }
    assertEquals(2, sent.size)
    assertEquals(sent[0], sent[1])
    assertEquals(1, rig.world.launched.size)
    assertEquals(ref.threadId.value, rig.world.launched.values.single())
  }

  @Test
  fun aLaunchCutShortByTheAppStoppingIsTheSameLaunchAfterARestart() = runTest {
    val rig = paired()
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"resumed\"") }
    val handle = rig.core.newThread()
    handle.edit("Ship the share sheet")
    handle.start()
    rig.pass(50)
    assertEquals(1, rig.world.launched.size)
    rig.kill()
    rig.start()
    rig.pass()
    val reopened = rig.core.newThread()
    val model = reopened.model.value
    assertTrue(model.locked)
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), model.phase)
    assertEquals("Ship the share sheet", model.text)
    reopened.start()
    val ref = assertIs<LaunchPhase.Started>(rig.until(reopened) { it.phase is LaunchPhase.Started }.phase).ref
    val sent = rig.launches()
    assertEquals(2, sent.size)
    assertEquals(sent[0].payload, sent[1].payload)
    assertEquals(listOf(ref.threadId.value), rig.world.launched.values.toList())
  }

  @Test
  fun aRefusedLaunchSaysWhyKeepsTheTextAndCanBeLeftForANewOne() = runTest {
    val rig = paired()
    rig.world.launchScript = refusal("Provider codex is disabled.")
    val handle = rig.core.newThread()
    handle.edit("Fix the flaky test")
    handle.start()
    val refused = rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertEquals(LaunchPhase.Failed(LaunchFailure.Refused, "Provider codex is disabled."), refused.phase)
    assertTrue(refused.locked)
    assertEquals("Fix the flaky test", refused.text)
    handle.start()
    rig.pass()
    rig.until(handle) { it.phase is LaunchPhase.Failed }
    val first = rig.launches().map { it.payload }
    assertEquals(first[0], first[1])
    handle.editAgain()
    rig.pass()
    assertFalse(handle.model.value.locked)
    assertEquals("Fix the flaky test", handle.model.value.text)
    handle.edit("Fix the flaky test, then rerun it")
    rig.world.launchScript = null
    handle.start()
    assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase)
    val last = rig.launches().last().payload
    assertTrue(last.string("commandId") != first[0].string("commandId"))
    assertTrue(last.string("threadId") != first[0].string("threadId"))
    assertEquals(1, rig.world.launched.size)
  }

  @Test
  fun aSecondTapWhileStartingSendsNothingMore() = runTest {
    val rig = paired()
    rig.world.launchScript = { Reply.Silent }
    val handle = rig.core.newThread()
    handle.edit("One thread only")
    handle.start()
    handle.start()
    rig.pass(50)
    handle.start()
    rig.pass(50)
    assertEquals(LaunchPhase.Starting, handle.model.value.phase)
    assertEquals(1, rig.launches().size)
  }

  @Test
  fun aTapWhileTheDraftsImagesAreReadStartsNothingOnceTheDraftChangesOrTheScreenCloses() = runTest {
    val rig = paired()
    val changed = rig.core.newThread()
    changed.edit("Ship it")
    changed.start()
    changed.edit("Ship it tomorrow")
    rig.pass(2_000)
    assertEquals(LaunchPhase.Failed(LaunchFailure.Changed, null), changed.model.value.phase)
    changed.close()
    rig.restart()
    rig.pass()

    val left = rig.core.newThread()
    left.start()
    left.close()
    rig.pass(2_000)
    val back = rig.core.newThread()
    assertEquals(LaunchPhase.Editing to "Ship it tomorrow", back.model.value.let { it.phase to it.text })
    assertTrue(rig.launches().isEmpty())
  }

  @Test
  fun whileTheHostIsOfflineStartIsBlockedAndNothingLeaves() = runTest {
    val rig = paired()
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    val handle = rig.core.newThread()
    handle.edit("Later")
    rig.until(handle) { StartBlocker.HostOffline in it.blockers }
    assertFalse(handle.model.value.canStart)
    handle.start()
    rig.pass(30_000)
    assertEquals(LaunchPhase.Editing, handle.model.value.phase)
    assertFalse(handle.model.value.locked)
    assertTrue(rig.launches().isEmpty())
  }

  @Test
  fun aForgottenHostsLockedLaunchStaysGoneEvenIfTheAppStopsRightAfterForget() = runTest {
    val rig = paired()
    rig.world.launchScript = refusal("No.")
    val handle = rig.core.newThread()
    handle.edit("Private text for this host")
    handle.start()
    rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertTrue(handle.model.value.locked)
    rig.core.forget(env)
    rig.kill()
    rig.start()
    rig.pass()
    val model = rig.core.newThread().model.value
    assertFalse(model.locked)
    assertEquals(null, model.host)
    assertEquals("Private text for this host", model.text)
  }

  @Test
  fun textSharedBeforeAnyHostIsPairedIsKeptThroughPairing() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pass()
    rig.core.newThread().apply {
      receive("Shared before pairing")
      close()
    }
    rig.pass(1_000)
    rig.restart()
    rig.pass()
    rig.pair()
    rig.pass()
    val model = rig.core.newThread().model.value
    assertEquals("Shared before pairing", model.text)
    assertEquals(env, model.host)
  }

  @Test
  fun forgettingTheHostKeepsTheTextAndDropsAnyLaunchStillOutToIt() = runTest {
    val rig = paired()
    rig.world.launchScript = refusal("No.")
    val handle = rig.core.newThread()
    handle.edit("Keep this text")
    handle.start()
    rig.until(handle) { it.phase is LaunchPhase.Failed }
    rig.core.forget(env)
    rig.pass()
    val model = handle.model.value
    assertFalse(model.locked)
    assertEquals(null, model.host)
    assertEquals(setOf(StartBlocker.NoHost, StartBlocker.NoProject, StartBlocker.NoModel), model.blockers)
    rig.restart()
    rig.pass()
    assertEquals("Keep this text", rig.core.newThread().model.value.text)
  }
}
