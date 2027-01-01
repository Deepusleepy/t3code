package dev.deepu.fast.app.labs

import dev.deepu.fast.app.FastAppTheme
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.projects.AdminMachine
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h858dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LabsScreenTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun bothSwitchesAreIndependentAndOnlyConsumersRecompose() {
    var compositions = 0
    compose.setContent {
      FastThemeProvider(dark = true) {
        SideEffect { compositions++ }
        FastAppTheme(systemDark = true) { LabsScreen(emptyList()) {} }
      }
    }
    compose.onNodeWithContentDescription("Back").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    compose.onAllNodes(isToggleable()).assertCountEquals(2)
    val inbox = compose.onNodeWithText("Inbox")
    val quick = compose.onNodeWithText("Quick compose")
    inbox.assertIsOn()
    quick.assertIsOn()
    val before = compositions
    inbox.performClick().assertIsOff()
    quick.assertIsOn().performClick().assertIsOff()
    inbox.assertIsOff().performClick().assertIsOn()
    quick.assertIsOff().performClick().assertIsOn()
    inbox.assertIsOn()
    assertEquals(before, compositions)
    compose.onNodeWithText("Connect a computer", substring = true).assertIsDisplayed()
  }

  @Test
  @Config(qualifiers = "w320dp-h580dp-xhdpi")
  fun largeTextKeepsBothActionsReachableAndActiveEarlyAccessVisible() {
    val experiments = DevicePreferences.get(compose.activity).experiments
    experiments.update { it.copy(foldBackgroundUpdates = true) }
    val computer = AdminMachine(Owner(EnvironmentId("a"), 1), "Computer", true, true, true)
    val hosts = mutableStateOf(emptyList<LabsHost>())
    compose.setContent {
      CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
        FastThemeProvider(dark = false) { LabsScreen(hosts.value) {} }
      }
    }
    compose.onNodeWithText("Inbox").performScrollTo().assertIsDisplayed()
    compose.onNodeWithText("Quick compose").performScrollTo().assertIsDisplayed()
    compose.onNodeWithText("Hide again").assertDoesNotExist()
    val fold = compose.onNodeWithText("Fold background updates")
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Fold background updates"))
    fold.performScrollTo().assertIsOn().assertIsNotEnabled()
    compose.runOnIdle {
      hosts.value = listOf(
        LabsHost(computer.copy(settingsWrite = false), emptyMap()),
        LabsHost(computer.copy(owner = Owner(EnvironmentId("b"), 1), online = false), emptyMap()),
      )
    }
    fold.performScrollTo().assertIsNotEnabled().performTouchInput { click() }.assertIsOn()
    compose.runOnIdle { hosts.value = listOf(LabsHost(computer, emptyMap())) }
    fold.performScrollTo().assertIsEnabled().performClick()
    compose.onNodeWithText("Early access").assertDoesNotExist()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Dismiss"))
    compose.onNodeWithText("Dismiss").performScrollTo().performClick().assertDoesNotExist()
  }

  @Test
  @Config(qualifiers = "w320dp-h360dp-xhdpi")
  fun onlySupportedOnlineHostsCanChangeSettingsAndDeletionRequiresFreshConsent() {
    val computer = AdminMachine(Owner(EnvironmentId("a"), 1), "Computer", true, true, true)
    val changes = mutableListOf<Boolean>()
    val settings = mapOf(HostExperiment.DeleteOldToolCalls to HostSetting(false) { changes.add(it) })
    val host = mutableStateOf(LabsHost(computer, settings))
    compose.setContent {
      CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
        FastThemeProvider { LabsScreen(listOf(host.value)) {} }
      }
    }
    compose.onNodeWithText("Thread groups").assertDoesNotExist()
    compose.onNodeWithText("Background compaction").assertDoesNotExist()
    val row = compose.onNodeWithText("Computer")
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Computer"))
    row.performScrollTo().performClick()
    compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
    row.performClick()
    compose.runOnIdle { host.value = LabsHost(computer.copy(settingsWrite = false), settings) }
    compose.onNodeWithText("Enable deletion").assertDoesNotExist()
    row.assertIsNotEnabled()
    assertEquals(emptyList<Boolean>(), changes)
    compose.runOnIdle { host.value = LabsHost(computer, settings) }
    row.performClick()
    compose.onNodeWithText("Enable deletion").performScrollTo().assertIsDisplayed().performClick()
    assertEquals(listOf(true), changes)
    row.assertIsOff()
    compose.runOnIdle { host.value = LabsHost(computer.copy(online = false), settings) }
    row.assertDoesNotExist()
    compose.onNodeWithText("Connect a computer", substring = true).assertExists()
  }
}
