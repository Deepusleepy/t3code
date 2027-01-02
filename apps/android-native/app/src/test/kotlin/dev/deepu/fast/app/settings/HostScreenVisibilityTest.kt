package dev.deepu.fast.app.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.home.linkSubtitle
import dev.deepu.fast.app.ui.LocalConnectingHosts
import dev.deepu.fast.app.ui.connectingHosts
import dev.deepu.fast.app.ui.displayConnection
import dev.deepu.fast.core.runtime.LinkStatus
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.text.BasicText
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.fakehost.FakeWorld
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h900dp-xhdpi")
class HostScreenVisibilityTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)

  @Test
  @Config(qualifiers = "w360dp-h800dp-xhdpi")
  fun largeTextKeepsSaveInlineAndAddressesPrivateUntilOpened() {
    val ref = app.pair()
    compose.setContent {
      CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
        FastThemeProvider { HostScreen(app.core, ref.environmentId, {}, {}, {}) }
      }
    }
    compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    compose.onNodeWithText("Save").assertIsDisplayed().assertIsNotEnabled()
    compose.onNode(hasSetTextAction()).performTextInput("Desk")
    compose.onNodeWithText("Save").assertIsEnabled().performClick()
    app.waitFor { compose.onAllNodes(hasText("Desk") and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText("Save").assertIsNotEnabled()
    val active = hasText(" · Active", substring = true)
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(active)
    compose.onNodeWithText(FakeWorld.ORIGIN, substring = true, useUnmergedTree = true).assertDoesNotExist()
    compose.onNode(active).assertIsDisplayed().performClick()
    compose.onNodeWithText(FakeWorld.ORIGIN).assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText(FakeWorld.ORIGIN).assertDoesNotExist()
  }

  @Test
  fun onlySustainedDisconnectsReachTheChatsSubtitle() {
    app.pair()
    val host = app.core.environments.value.single()
    val link = mutableStateOf(LinkStatus.Offline)
    compose.mainClock.autoAdvance = false
    compose.setContent {
      val current = host.copy(link = link.value)
      CompositionLocalProvider(LocalConnectingHosts provides connectingHosts(listOf(current))) {
        BasicText(linkSubtitle(listOf(current.displayConnection())).orEmpty())
      }
    }
    compose.onNodeWithText("Connecting…").assertExists()
    link.value = LinkStatus.Connecting
    compose.mainClock.advanceTimeBy(2_000)
    compose.onNodeWithText("Connecting…").assertExists()
    link.value = LinkStatus.Offline
    compose.mainClock.advanceTimeBy(500)
    compose.onNodeWithText("Connecting…").assertExists()
    compose.mainClock.advanceTimeBy(1_500)
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeByFrame()
    compose.mainClock.autoAdvance = true
    compose.onNodeWithText("You are offline").assertExists()
    link.value = LinkStatus.Online
    compose.onNodeWithText("You are offline").assertDoesNotExist()
  }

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
