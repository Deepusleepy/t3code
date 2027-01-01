package dev.deepu.fast.app.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.core.fakehost.FakeWorld
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HostScreenVisibilityTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)

  @Test
  fun hidingAndRestoringAHostLeavesItsCachedChatsAndPairingIntact() {
    val ref = app.pair("Fix scroll jump")
    app.show()
    app.waitFor("Fix scroll jump")
    for (hidden in listOf(true, false)) {
      compose.onNodeWithContentDescription("Settings").performClick()
      compose.onNodeWithText("Environments").performClick()
      app.waitFor(FakeWorld.LABEL)
      compose.onNodeWithText(FakeWorld.LABEL).performClick()
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription("Show on Home"))
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Suggest next prompt"))
      compose.onNodeWithText("Suggest next prompt").assertIsNotEnabled()
      val switch = hasContentDescription("Show on Home") and isEnabled()
      app.waitFor { compose.onAllNodes(switch).fetchSemanticsNodes().isNotEmpty() }
      val toggle = compose.onNode(switch).performScrollTo().assertIsDisplayed()
      if (hidden) toggle.assertIsOn() else toggle.assertIsOff()
      toggle.performClick()
      app.waitFor(if (hidden) "Hidden on Home" else "Enabled")
      repeat(2) { compose.onAllNodesWithContentDescription("Back")[0].performClick() }
      compose.onNodeWithContentDescription("Settings sections").performClick()
      compose.onNodeWithText("Back").performClick()
      app.waitFor(if (hidden) "All computers are hidden" else "Fix scroll jump")
      if (hidden) compose.onNodeWithText("Fix scroll jump").assertDoesNotExist()
      assertEquals(ref.environmentId, app.core.environments.value.single().id)
      assertEquals("Fix scroll jump", app.core.threads.value.rowOf(ref)?.title)
    }
  }
}
