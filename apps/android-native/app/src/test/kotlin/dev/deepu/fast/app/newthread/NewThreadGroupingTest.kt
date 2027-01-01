package dev.deepu.fast.app.newthread

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.runtime.mutableIntStateOf
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.FastThemeProvider
import kotlinx.coroutines.cancel
import androidx.compose.ui.unit.dp
import dev.deepu.fast.core.newthread.*
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.MutableStateFlow
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.home.PairedProjects
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.NetworkEvent
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h930dp-xhdpi")
class NewThreadGroupingTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)
  private val hosts = PairedProjects()

  private val scope = coreScope()
  private val restore by lazy { StateRestorationTester(compose) }

  @After fun close() {
    scope.cancel()
    hosts.close()
  }

  private class Delivery(core: T3Core, val handle: NewThreadHandle, scratch: Boolean) : T3Core by core {
    override val environments = MutableStateFlow(core.environments.value.map { it.copy(link = LinkStatus.Offline) })
    override val facts = MutableStateFlow(core.facts.value.mapValues { it.value.copy(scratchRoot = "/original") })
    override val unsent = MutableStateFlow(emptyList<UnsentThread>())
    private val choice = ProjectChoice(ProjectPick.Scratch, "Scratch", null, true)
    val model = MutableStateFlow(handle.model.value.run {
      copy(
        text = "Try again", phase = LaunchPhase.Failed(LaunchFailure.Offline, null),
        blockers = setOf(StartBlocker.HostOffline), factsLive = false,
        projects = if (scratch) listOf(choice) else projects,
        project = if (scratch) choice.pick else project,
      )
    })
    var starts = 0
    var opens = 0
    var closes = 0

    override fun newThread(draft: String?): NewThreadHandle {
      opens++
      return object : NewThreadHandle by handle {
        override val model = this@Delivery.model
        override fun start(seen: NewThreadModel, text: String) {
          starts++
          model.value = seen.copy(phase = LaunchPhase.Starting)
        }
        override fun leave() {
          unsent.value = listOf(UnsentThread(handle.draft, model.value.text, 0, model.value.host, null, null, null,
            UnsentState.Failed(LaunchFailure.Offline, null), false, 1))
        }
        override fun close() { closes++ }
      }
    }

    fun reconnect(restored: Boolean = false, loading: Boolean = false, root: String? = "/original") {
      if (restored) unsent.value = unsent.value.map { it.copy(state = UnsentState.Draft) }
      model.value = model.value.copy(
        factsLive = true, phase = if (restored) LaunchPhase.Editing else model.value.phase,
        blockers = if (loading) setOf(StartBlocker.ImagesLoading) else emptySet(),
      )
      facts.value = facts.value.mapValues { it.value.copy(scratchRoot = root) }
      environments.value = environments.value.map { it.copy(link = LinkStatus.Online) }
    }
  }

  private fun queueRetry(scratch: Boolean = false): Delivery {
    app.pair()
    app.waitForCore { app.core.facts.value.values.any { it.live } }
    val handle = app.core.newThread()
    handle.pickWorkspace(WorkspaceMode.Local)
    val delivery = Delivery(app.core, handle, scratch)
    val pairings = Pairings(delivery, scope)
    val shares = Shares(delivery, { null }, scope)
    restore.setContent {
      FastThemeProvider { FastAppRoot(delivery, pairings, shares, mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) }
    }
    compose.onNodeWithContentDescription("New thread").performClick()
    app.waitFor { compose.onAllNodesWithContentDescription("Queue").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithContentDescription("Queue").performClick()
    app.waitFor("Unqueue")
    app.waitFor { app.shows("Queued", substring = true) }
    return delivery
  }

  @Test
  fun unqueueWhileTheWorkerHasTheDraftOpenStopsDelivery() {
    val delivery = queueRetry()
    delivery.reconnect(restored = true, loading = true)
    app.waitFor { delivery.opens == 2 }
    compose.runOnUiThread { delivery.unsent.value = emptyList() }
    compose.waitForIdle()
    compose.onNodeWithText("Unqueue").performClick()
    compose.runOnUiThread { delivery.model.value = delivery.model.value.copy(blockers = emptySet()) }
    app.waitFor { delivery.closes > 0 }
    assertEquals(0, delivery.starts)
  }

  @Test
  fun hidingWhileImagesLoadPausesDeliveryUntilReenabled() {
    val delivery = queueRetry()
    delivery.reconnect(restored = true, loading = true)
    app.waitFor { delivery.opens == 2 }
    val store = compose.activity.getSharedPreferences("home", 0)
    compose.runOnUiThread {
      store.edit().putString("hidden", """["${delivery.model.value.host!!.value}"]""").apply()
      delivery.model.value = delivery.model.value.copy(blockers = emptySet())
    }
    app.waitFor("All computers are hidden")
    assertEquals(0, delivery.starts)
    compose.runOnUiThread { store.edit().remove("hidden").apply() }
    app.waitFor { delivery.starts > 0 }
    assertEquals(1, delivery.starts)
  }

  @Test
  fun corruptVisibilityOnRestoreKeepsAQueuedTaskPausedUntilExplicitlyEnabled() {
    val delivery = queueRetry()
    val store = compose.activity.getSharedPreferences("home", 0)
    compose.runOnUiThread { store.edit().putString("hidden", "[").apply() }
    restore.emulateSavedInstanceStateRestore()
    delivery.reconnect(restored = true)
    app.waitFor("All computers are hidden")
    assertEquals(0, delivery.starts)
    compose.onNodeWithText("Manage computers").performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNodeWithText(FakeWorld.LABEL).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription("Show on Home"))
    compose.onNodeWithContentDescription("Show on Home").assertIsOff().performClick()
    app.waitFor { delivery.starts > 0 }
    assertEquals(1, delivery.starts)
  }

  @Test
  fun missingScratchRootRequiresReview() {
    val delivery = queueRetry(scratch = true)
    delivery.reconnect(root = null)
    app.waitFor { app.shows("Review before starting", substring = true) }
    assertEquals(0, delivery.starts)
  }

  @Test
  fun changedScratchRootRequiresReview() {
    val delivery = queueRetry(scratch = true)
    delivery.reconnect(restored = true, root = "/different")
    app.waitFor { delivery.closes > 0 }
    assertEquals(0, delivery.starts)
    app.waitFor { app.shows("Review before starting", substring = true) }
  }

  @Test
  fun restoredRetryStartsOnceInTheOriginalScratchFolder() {
    val delivery = queueRetry(scratch = true)
    restore.emulateSavedInstanceStateRestore()
    app.waitFor("Unqueue")
    delivery.reconnect(restored = true)
    app.waitFor { delivery.closes > 0 }
    assertEquals(1, delivery.starts)
  }

  @Test
  fun unchangedOfflineFailureCanBeQueuedWithoutRestarting() {
    val delivery = queueRetry()
    delivery.reconnect()
    app.waitFor { !app.shows("Unqueue") }
    assertEquals(1, delivery.starts)
  }

  @Test
  fun unqueueBeforeReconnectKeepsTheOriginalFailure() {
    val delivery = queueRetry()
    compose.onNodeWithText("Unqueue").performClick()
    delivery.reconnect()
    app.waitFor("Retry")
    assertEquals(0, delivery.starts)
  }

  @Test
  fun switchingComputersChoosesTheSameSubfolderOverAnIdenticalTitle() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    app.show(core = core)
    compose.onNodeWithContentDescription("New thread").performTouchInput { longClick() }
    app.waitFor("What should we build")
    compose.onNodeWithContentDescription("Choose computer").performClick()
    compose.onNodeWithContentDescription("Desk").performClick()
    compose.onNodeWithContentDescription("Choose project").performClick()
    compose.onNodeWithContentDescription("Android app, /repo/ui").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Run here")
    compose.onNodeWithContentDescription("Choose computer").performClick()
    compose.onNodeWithContentDescription("Away").performClick()
    compose.onNodeWithContentDescription("Choose project").performClick()
    compose.onNodeWithContentDescription("Marketing site, /repo/ui").assertIsSelected()
    compose.onNodeWithContentDescription("Android app, /repo/api").assertIsNotSelected()
    compose.onNodeWithContentDescription("Marketing site, /repo/ui").performClick()
    compose.onNode(hasSetTextAction()).assert(hasText("Run here"))
  }

  @Test
  fun unqueueKeepsAnEditableDraftWhenTheComputerReturns() {
    app.pair()
    app.waitForCore { app.core.facts.value.values.any { it.live } }
    app.show(dark = true)
    app.host.refuseUpgrades = 503
    app.host.killAll()
    app.waitForCore { app.core.environments.value.single().link == LinkStatus.Offline }
    compose.onNodeWithContentDescription("New thread").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
    app.waitFor { compose.onAllNodesWithContentDescription("Queue").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithContentDescription("Queue").performClick()
    app.waitFor("Unqueue")
    compose.onNodeWithText("Unqueue").assertHeightIsAtLeast(48.dp).performClick()
    app.host.refuseUpgrades = null
    app.core.network(NetworkEvent.Available)
    app.waitForCore { app.core.environments.value.single().link == LinkStatus.Online && app.core.facts.value.values.single().live }
    app.waitFor { app.shows("Draft", substring = true) }
    compose.onNodeWithText("Keep this draft").performClick()
    compose.onNode(hasSetTextAction()).assert(hasText("Keep this draft"))
    assertTrue(app.host.requestsFor(FakeWorld.LAUNCH).isEmpty())
  }

  @Test
  fun offlineStartLeavesTheSheetAndLaunchesOnceAfterReconnect() {
    app.pair()
    app.waitForCore { app.core.facts.value.values.any { it.live } }
    app.show()
    app.host.refuseUpgrades = 503
    app.host.killAll()
    app.waitForCore { app.core.environments.value.single().link == LinkStatus.Offline }
    compose.onNodeWithContentDescription("New thread").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Run on return")
    app.waitFor { compose.onAllNodesWithContentDescription("Queue").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithContentDescription("Queue").performClick()
    app.waitFor { app.shows("Queued", substring = true) }
    compose.onNode(hasSetTextAction()).assertDoesNotExist()
    assertTrue(app.host.requestsFor(FakeWorld.LAUNCH).isEmpty())
    val project = app.core.unsent.value.single().project
    app.host.refuseUpgrades = null
    app.core.network(NetworkEvent.Available)
    app.waitFor { app.host.requestsFor(FakeWorld.LAUNCH).isNotEmpty() }
    app.waitFor { app.core.unsent.value.isEmpty() }
    val launch = app.host.requestsFor(FakeWorld.LAUNCH).single()
    val id = launch.payload.string("projectId")!!
    assertEquals(project, app.core.shell(app.core.environments.value.single().id)!!.value.state!!.projects[id]!!.title)
    assertTrue(launch.payload.toString().contains("Run on return"))
  }
}
