package dev.deepu.fast.app.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.NewThreadModel
import dev.deepu.fast.core.newthread.ProjectChoice
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.WorkspaceDefault
import dev.deepu.fast.core.newthread.WorkspaceMode
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class NewThreadNoteTest {
  private val offlineFailure = LaunchPhase.Failed(LaunchFailure.Offline, null)

  @Test
  fun anUnlockedDraftShowsWhatBlocksStartNowOverAnOldFailure() {
    val note = noteOf(model(offlineFailure, locked = false, blockers = setOf(StartBlocker.WorkspaceUnsupported)))
    assertEquals(Note("New worktree isn't available for this project now. Pick a workspace to start.", failed = false), note)
  }

  @Test
  fun aLockedLaunchKeepsSayingWhatHappenedToIt() {
    val unconfirmed = LaunchPhase.Failed(LaunchFailure.Unconfirmed, null)
    val note = noteOf(model(unconfirmed, locked = true, blockers = setOf(StartBlocker.HostOffline)))
    assertEquals(true, note?.failed)
    assertEquals("No answer came. The thread may already exist. Retry sends the same request, so it is never made twice.", note?.text)
  }

  @Test
  fun anUnlockedFailureWithNothingBlockingStartStillShows() {
    assertEquals(Note("The host could not be reached. Nothing was sent.", failed = true), noteOf(model(offlineFailure, locked = false, blockers = emptySet())))
  }

  @Test
  fun aDraftWhoseImagesAreBeingReadSaysNothing() {
    assertEquals(null, noteOf(model(LaunchPhase.Editing, locked = false, blockers = setOf(StartBlocker.ImagesLoading))))
  }

  @Test
  fun hiddenComputersDoNotPromptPairingAgain() {
    val draft = model(LaunchPhase.Editing, false, setOf(StartBlocker.NoHost)).copy(hosts = emptyList(), host = null)
    assertEquals("Pair a host to start threads.", noteOf(draft)?.text)
    assertEquals(HIDDEN_COMPUTERS, noteOf(draft, hiddenHosts = true)?.text)
  }

  private fun model(phase: LaunchPhase, locked: Boolean, blockers: Set<StartBlocker>): NewThreadModel {
    val host = EnvironmentId("env")
    val project = ProjectPick.Existing(ProjectId("p"))
    return NewThreadModel(
      hosts = listOf(EnvironmentModel(host, "Studio", "https://studio.test", LinkStatus.Online)), host = host,
      projects = listOf(ProjectChoice(project, "App", "/app")), project = project, providers = emptyList(), model = null,
      runtimes = listOf(RuntimeMode.FullAccess), runtime = RuntimeMode.FullAccess, canPlan = false, plan = false,
      workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.NewWorktree, workspaceDefault = WorkspaceDefault.Settled, base = null, baseFromRemote = false, branches = emptyList(), hasMoreBranches = false, text = "Fix the bug", arrived = "", images = emptyList(), preparing = 0, takesImages = true, imagesUnread = false, unsaved = false,
      locked = locked, phase = phase, blockers = blockers, factsLive = true, elsewhere = false,
    )
  }
}
