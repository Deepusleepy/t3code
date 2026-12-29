package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.UnsentState
import dev.deepu.fast.core.newthread.WorkspaceMode
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalCoroutinesApi::class)
class NewThreadTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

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

  private fun CoreRig.loseTheLaunch(handle: NewThreadHandle, text: String) {
    world.launchScript = { Reply.Silent }
    handle.edit(text)
    handle.start()
    pass(50)
    host.connections.last().kill()
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, null), until(handle) { it.phase is LaunchPhase.Failed }.phase)
    assertTrue(handle.model.value.locked)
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
    val model = rig.core.newThread(first.draft).model.value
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
    val after = rig.core.newThread().model.value
    assertEquals(LaunchPhase.Editing, after.phase)
    assertEquals("", after.text)
    assertFalse(after.locked)
    assertEquals(ProjectPick.Existing(ProjectId("project-site")), after.project)
    assertTrue(before.host == after.host)
    val thread = rig.core.thread(ref)
    rig.pass(500)
    assertTrue(thread.model.value.rows.any { it is UserMessageRow && it.text == "Sketch the   onboarding flow\nwith three steps" })
    assertTrue(rig.core.threads.value.rows.any { it.ref == ref })
    assertEquals(emptyList(), rig.core.unsent.value)
    rig.assertQuiet()
  }

  @Test
  fun aLaunchThatNeverArrivedIsSentAgainWithTheSameIdsAndMakesOneThread() = runTest {
    val rig = paired()
    val handle = rig.core.newThread()
    rig.loseTheLaunch(handle, "Profile the cold start")
    handle.edit("Something else")
    assertEquals("Profile the cold start", handle.model.value.text)
    rig.world.launchScript = null
    rig.until(handle) { it.canStart }
    handle.start()
    val ref = assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase).ref
    val sent = rig.launches().map { it.payload.toString() }
    assertEquals(2, sent.size)
    assertEquals(sent[0], sent[1])
    assertEquals(listOf(ref.threadId.value), rig.world.launched.values.toList())
  }

  @Test
  fun aLaunchWhoseReplyIsLostSettlesByItselfWhenItsHostListsTheThread() = runTest {
    for (restarted in listOf(false, true)) {
      val rig = paired()
      val lostOn = rig.host.connections.last().index
      rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"resumed\"") }
      val handle = rig.core.newThread()
      handle.edit("Profile the cold start")
      handle.start()
      rig.pass(50)
      assertEquals(1, rig.world.launched.size)
      handle.close()
      if (restarted) rig.restart() else rig.host.connections.last().kill()
      rig.pass(30_000)
      assertEquals(emptyList(), rig.core.unsent.value)
      assertEquals(1, rig.launches().size)
      rig.restart()
      rig.pass()
      assertEquals(emptyList(), rig.core.unsent.value)
    }
  }

  @Test
  fun aLaunchCutShortByTheAppStoppingIsTheSameLaunchAfterARestart() = runTest {
    val rig = paired()
    rig.world.launchScript = { Reply.Silent }
    val handle = rig.core.newThread()
    handle.edit("Ship the share sheet")
    handle.start()
    rig.pass(50)
    rig.kill()
    rig.world.launchScript = null
    rig.start()
    rig.pass()
    val row = rig.core.unsent.value.single()
    assertEquals(handle.draft, row.draft)
    assertEquals("Ship the share sheet", row.line)
    assertEquals(UnsentState.Failed(LaunchFailure.Unconfirmed, null), row.state)
    val reopened = rig.core.newThread(row.draft)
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
  fun aRefusedLaunchSaysWhyAndGoesThroughOnceTheHostIsFixedAsOneThread() = runTest {
    val rig = paired()
    rig.world.launchRefusal = "Provider codex is disabled."
    val handle = rig.core.newThread()
    handle.edit("Fix the flaky test")
    handle.start()
    val refused = rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertEquals(LaunchPhase.Failed(LaunchFailure.Refused, "Provider codex is disabled."), refused.phase)
    assertEquals("Fix the flaky test", refused.text)
    handle.close()
    rig.pass()
    val row = rig.core.unsent.value.single()
    assertEquals(UnsentState.Failed(LaunchFailure.Refused, "Provider codex is disabled."), row.state)
    rig.world.launchRefusal = null
    assertTrue(rig.core.startAgain(row.draft))
    rig.pass(500)
    assertEquals(emptyList(), rig.core.unsent.value)
    val (first, second) = rig.launches().map { it.payload }
    assertTrue(first.string("commandId") != second.string("commandId"))
    assertEquals(first.string("threadId"), second.string("threadId"))
    assertEquals(1, rig.world.launched.size)
  }

  @Test
  fun aRefusedLaunchThatIsChangedBecomesAnotherThread() = runTest {
    val rig = paired()
    rig.world.launchRefusal = "Provider codex is disabled."
    val handle = rig.core.newThread()
    handle.edit("Fix the flaky test")
    handle.start()
    rig.until(handle) { it.phase is LaunchPhase.Failed }
    handle.edit("Fix the flaky test, then rerun it")
    rig.world.launchRefusal = null
    handle.start()
    assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase)
    val (first, last) = rig.launches().map { it.payload }
    assertTrue(last.string("commandId") != first.string("commandId"))
    assertTrue(last.string("threadId") != first.string("threadId"))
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

    val left = rig.core.newThread(changed.draft)
    left.start()
    left.close()
    rig.pass(2_000)
    val back = rig.core.newThread(changed.draft)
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
    val handle = rig.core.newThread()
    rig.loseTheLaunch(handle, "Private text for this host")
    rig.core.forget(env)
    rig.kill()
    rig.start()
    rig.pass()
    val model = rig.core.newThread(handle.draft).model.value
    assertFalse(model.locked)
    assertEquals(null, model.host)
    assertEquals("Private text for this host", model.text)
  }

  @Test
  fun textSharedBeforeAnyHostIsPairedIsKeptThroughPairing() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pass()
    val shared = checkNotNull(rig.core.share("share-1", "Shared before pairing", emptyList()))
    assertTrue(shared.saved)
    rig.restart()
    rig.pass()
    rig.pair()
    rig.pass()
    val model = rig.core.newThread(shared.draft).model.value
    assertEquals("Shared before pairing", model.text)
    assertEquals(env, model.host)
  }

  @Test
  fun forgettingTheHostKeepsTheTextAndDropsAnyLaunchStillOutToIt() = runTest {
    val rig = paired()
    val handle = rig.core.newThread()
    rig.loseTheLaunch(handle, "Keep this text")
    rig.core.forget(env)
    rig.pass()
    val model = handle.model.value
    assertFalse(model.locked)
    assertEquals(null, model.host)
    assertEquals(setOf(StartBlocker.NoHost, StartBlocker.NoProject, StartBlocker.NoModel), model.blockers)
    rig.restart()
    rig.pass()
    assertEquals("Keep this text", rig.core.newThread(handle.draft).model.value.text)
  }

  /** The host's list says nothing of new threads, as before it caught up. */
  private fun CoreRig.keepNewsOfThreads() = host.faults.drop { it.tag == "Chunk" && "\"kind\":\"thread.updated\"" in it.text }

  @Test
  fun anErrorAfterTheHostMadeTheThreadKeepsTheDraftLockedAndRetryFindsThatThread() = runTest {
    val rig = paired()
    rig.keepNewsOfThreads()
    rig.world.launchFailsAfterMaking = true
    val handle = rig.core.newThread()
    handle.edit("Run this once")
    handle.start()
    val failed = rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertEquals(1, rig.world.launched.size)
    assertTrue(failed.locked)
    assertEquals(LaunchPhase.Failed(LaunchFailure.Unconfirmed, "Could not read the thread."), failed.phase)
    handle.edit("Run this once, please")
    handle.close()
    val initial = rig.host.sent.first { it.tag == "Chunk" && "\"projects\":" in it.text && "\"snapshotSequence\":" in it.text }
    lateinit var replay: HostStream
    rig.host.onStream("orchestration.subscribeShell") { replay = it }
    rig.restart()
    rig.pass()
    rig.world.launchFailsAfterMaking = false
    assertTrue(rig.core.startAgain(handle.draft))
    rig.pass(1_000)
    assertEquals(1, rig.launches().size)
    val cursor = replay.request.payload.long("afterSequence")
    if (cursor == null) replay.replay(JsonArray(listOf(WireJson.parseToJsonElement(initial.text))))
    else replay.emit(HostWire.shellSynchronized(cursor))
    rig.pass(1_000)
    assertEquals(1, rig.world.launched.size)
    val sent = rig.launches().map { it.payload }
    assertEquals(2, sent.size)
    assertEquals(sent[0], sent[1])
  }

  @Test
  fun aThreadDeletedElsewhereBeforeItsAnswerCameNeverUnlocksOrRunsAgainByItself() = runTest {
    val rig = paired()
    rig.keepNewsOfThreads()
    rig.world.launchFailsAfterMaking = true
    val handle = rig.core.newThread()
    handle.edit("Run this once")
    handle.start()
    rig.until(handle) { it.phase is LaunchPhase.Failed }
    val made = rig.world.launched.values.single()
    rig.world.deleteThread(made)
    repeat(2) {
      handle.start()
      rig.pass(1_000)
      assertTrue(handle.model.value.locked)
      assertEquals(LaunchFailure.Unconfirmed, assertIs<LaunchPhase.Failed>(handle.model.value.phase).reason)
    }
    assertEquals(1, rig.world.launched.size)
    rig.world.launchFailsAfterMaking = false
    handle.editAgain()
    handle.start()
    assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase)
    assertEquals(2, rig.world.launched.values.toSet().size)
  }

  @Test
  fun whatWasPickedBeforeTheFirstLetterSurvivesAKillAndARebuiltScreenAndGoesOnceTheUserLeaves() = runTest {
    val rig = paired()
    val first = rig.core.newThread()
    first.pickRuntime(RuntimeMode.ApprovalRequired)
    first.pickPlan(true)
    first.close()
    val rebuilt = rig.core.newThread(first.draft)
    assertEquals(RuntimeMode.ApprovalRequired to true, rebuilt.model.value.let { it.runtime to it.plan })
    rig.pass(1_000)
    rig.restart()
    rig.pass()
    assertEquals(emptyList(), rig.core.unsent.value)
    val again = rig.core.newThread(first.draft)
    rig.pass()
    assertEquals(RuntimeMode.ApprovalRequired to true, again.model.value.let { it.runtime to it.plan })
    again.leave()
    rig.pass(1_000)
    rig.restart()
    rig.pass()
    assertEquals(RuntimeMode.FullAccess to false, rig.core.newThread(first.draft).model.value.let { it.runtime to it.plan })
  }

  @Test
  fun aShareTheDiskHadNoRoomForIsStoredOnceWhenItIsHandedOverAgain() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pass()
    rig.driver.failEvery = { sql -> java.io.IOException("disk full").takeIf { "launch_drafts" in sql && sql.startsWith("INSERT") } }
    repeat(2) { assertFalse(checkNotNull(rig.core.share("share-1", "Keep me", emptyList())).saved) }
    rig.driver.failEvery = null
    assertTrue(checkNotNull(rig.core.share("share-1", "Keep me", emptyList())).saved)
    rig.restart()
    rig.pass()
    assertTrue(checkNotNull(rig.core.share("share-1", "Keep me", emptyList())).saved)
    rig.pass()
    assertEquals(listOf("Keep me"), rig.core.unsent.value.map { it.line })
  }

  private fun CoreRig.startedInWorktree(text: String): NewThreadHandle {
    val handle = core.newThread()
    handle.pickProject(APP)
    handle.edit(text)
    pass()
    until(handle) { StartBlocker.BranchesReading !in it.blockers }
    handle.start()
    until(handle) { it.phase != LaunchPhase.Starting }
    return handle
  }

  private fun ClientRequest.workspace(): JsonObject = payload["workspaceStrategy"] as JsonObject

  @Test
  fun eachKindOfProjectStartsWhereItsHostAcceptsIt() = runTest {
    val rig = paired()
    rig.world.startsInWorktree = true
    rig.host.killAll()
    rig.pass(5_000)
    rig.world.git.init("/work/project-app", listOf("fix/scroll", "main"), remote = listOf("main"))
    val git = rig.startedInWorktree("A repository")
    assertIs<LaunchPhase.Started>(git.model.value.phase)
    assertEquals(listOf("worktree", "main", "true"), rig.launches().last().workspace().let { listOf(it.string("type"), it.string("baseRef"), it["startFromOrigin"].toString()) })

    rig.world.git.init("/work/project-app/api", listOf("api-main"), default = "api-main")
    assertIs<LaunchPhase.Started>(rig.startedInWorktree("A repository that holds another").model.value.phase)
    assertEquals("main", rig.launches().last().workspace().string("baseRef"))

    rig.world.git.init("/work/project-app", branches = emptyList())
    val fresh = rig.startedInWorktree("A repository without a commit")
    assertEquals(LaunchPhase.Editing to setOf(StartBlocker.NoCommits), fresh.model.value.let { it.phase to it.blockers })

    rig.world.git.remove("/work/project-app")
    val before = rig.launches().size
    assertIs<LaunchPhase.Started>(rig.startedInWorktree("A folder with only another repository inside").model.value.phase)
    assertEquals(listOf("root"), rig.launches().drop(before).map { it.workspace().string("type") })
  }

  @Test
  fun aBranchThatIsGoneIsSaidAndTheDraftStartsOnceAnotherIsPicked() = runTest {
    val rig = paired()
    rig.world.git.init("/work/project-app", listOf("main", "old"))
    val handle = rig.core.newThread()
    handle.pickProject(APP)
    handle.edit("Continue the old work")
    handle.pickBase("old")
    rig.pass(1_000)
    rig.world.git.init("/work/project-app", listOf("main"))
    handle.start()
    val refused = rig.until(handle) { it.phase is LaunchPhase.Failed }
    assertEquals(LaunchPhase.Failed(LaunchFailure.BaseRefused, "old") to "Continue the old work", refused.phase to refused.text)
    assertFalse(refused.locked)
    handle.pickBase("main")
    handle.start()
    assertIs<LaunchPhase.Started>(rig.until(handle) { it.phase is LaunchPhase.Started }.phase)
    assertEquals(1, rig.world.launched.size)
  }

  @Test
  fun aPickedBranchIsStillPickedAfterTheAppWasKilled() = runTest {
    val rig = paired()
    rig.world.git.init("/work/project-app", listOf("main", "release/2"))
    val first = rig.core.newThread()
    first.pickProject(APP)
    first.pickBase("release/2")
    first.edit("Backport")
    rig.pass(1_000)
    rig.kill()
    rig.start()
    rig.settle()
    val again = rig.core.newThread(first.draft).model.value
    assertEquals(Triple("Backport", WorkspaceMode.NewWorktree, "release/2"), Triple(again.text, again.workspace, again.base))
  }

  private companion object {
    val APP = ProjectPick.Existing(ProjectId("project-app"))
  }
}
