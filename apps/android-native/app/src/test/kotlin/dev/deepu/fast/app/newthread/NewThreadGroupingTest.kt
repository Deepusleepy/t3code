package dev.deepu.fast.app.newthread

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
@Config(sdk = [34], qualifiers = "w393dp-h930dp-xhdpi")
class NewThreadGroupingTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)
  private val hosts = PairedProjects()

  @After fun close() = hosts.close()

  @Test
  fun switchingComputersChoosesTheSameSubfolderOverAnIdenticalTitle() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    app.show(core = core)
    compose.onNodeWithContentDescription("New thread").performTouchInput { longClick() }
    app.waitFor("Host")
    compose.onNodeWithContentDescription("Desk").performClick()
    compose.onNodeWithContentDescription("Android app, /repo/ui").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Run here")
    compose.onNodeWithContentDescription("Away").performClick()
    compose.onNodeWithContentDescription("Marketing site, /repo/ui").assertIsSelected()
    compose.onNodeWithContentDescription("Android app, /repo/api").assertIsNotSelected()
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
    app.waitFor("Queue")
    compose.onNodeWithText("Queue").performClick()
    app.waitFor("Unqueue")
    compose.onNodeWithText("Unqueue").performClick()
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
    app.waitFor("Queue")
    compose.onNodeWithText("Queue").performClick()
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
