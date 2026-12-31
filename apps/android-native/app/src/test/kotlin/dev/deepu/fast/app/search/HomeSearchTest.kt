package dev.deepu.fast.app.search

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.home.PairedProjects
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h1320dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeSearchTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)
  private val hosts = PairedProjects()

  @After fun close() = hosts.close()

  @Test
  fun checkoutPickerAndMessageSearchUseOnlyTheChosenCloneOnOneComputer() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    app.show(core = core)
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNode(hasText("Away") and hasAnyAncestor(isDialog())).performClick()
    compose.onNodeWithText("Repository").assertIsSelected()
    compose.onNodeWithText("Subfolder").performClick()
    compose.onNodeWithText("Android app · api").assertExists()
    compose.onNodeWithText("Marketing site · ui").assertExists()
    compose.onNodeWithText("Checkout").performClick()
    compose.onNodeWithText("Marketing site · /repo/ui").performClick()
    compose.onNodeWithContentDescription("Remove Marketing site · /repo/ui filter").assertExists()
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNodeWithText("Checkout").assertIsSelected()
    compose.onNode(hasText("Marketing site · /repo/ui") and hasAnyAncestor(isDialog())).assertIsSelected()
    compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("scroll fix")
    val rpc = "orchestration.searchThreads"
    app.waitFor { hosts.remote.requestsFor(rpc).isNotEmpty() }
    assertEquals("""["project-site"]""", hosts.remote.requestsFor(rpc).single().payload["projectIds"].toString())
    assertTrue(hosts.local.requestsFor(rpc).isEmpty())
  }

  @Test
  fun disabledComputerDoesNotReceiveSearchOrReturnLocalMatchesUntilReenabled() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    val away = core.environments.value.single { it.label == "Away" }.id
    val prefs = compose.activity.getSharedPreferences("home", 0)
    prefs.edit().putString("hidden", """["${away.value}"]""").apply()
    app.show(core = core, dark = true)
    app.waitFor("Fix scroll jump")
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("scroll fix")
    val rpc = "orchestration.searchThreads"
    app.waitFor { hosts.local.requestsFor(rpc).isNotEmpty() }
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    assertTrue(hosts.remote.requestsFor(rpc).isEmpty())
    compose.runOnUiThread { prefs.edit().remove("hidden").apply() }
    app.waitFor { hosts.remote.requestsFor(rpc).isNotEmpty() }
    app.waitFor { compose.onAllNodesWithText("Fix scroll jump").fetchSemanticsNodes().size == 2 }
  }
}
