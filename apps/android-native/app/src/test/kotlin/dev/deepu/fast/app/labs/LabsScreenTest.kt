package dev.deepu.fast.app.labs

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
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
        LabsScreen(emptyList()) {}
      }
    }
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
    compose.setContent {
      CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
        FastThemeProvider(dark = false) { LabsScreen(emptyList()) {} }
      }
    }
    compose.onNodeWithText("Inbox").performScrollTo().assertIsDisplayed()
    compose.onNodeWithText("Quick compose").performScrollTo().assertIsDisplayed()
    compose.onNodeWithText("Hide again").assertDoesNotExist()
    compose.onNodeWithText("Fold background updates").performScrollTo().assertIsOn().performClick()
    compose.onNodeWithText("Early access").assertDoesNotExist()
    compose.onNodeWithText("Dismiss").performScrollTo().performClick().assertDoesNotExist()
  }

  @Test
  fun onlySupportedOnlineHostsCanChangeSettingsAndDeletionRequiresFreshConsent() {
    val computer = AdminMachine(Owner(EnvironmentId("a"), 1), "Computer", true, true, true)
    val changes = mutableListOf<Boolean>()
    val settings = mapOf(HostExperiment.DeleteOldToolCalls to HostSetting(false) { changes.add(it) })
    val host = mutableStateOf(LabsHost(computer, settings))
    compose.setContent {
      FastThemeProvider {
        LabsScreen(listOf(host.value)) {}
      }
    }
    compose.onNodeWithText("Thread groups").assertDoesNotExist()
    compose.onNodeWithText("Background compaction").assertDoesNotExist()
    val row = compose.onNodeWithText("Computer")
    row.performScrollTo().performClick()
    compose.onNodeWithText("Cancel").performClick()
    row.performClick()
    compose.runOnIdle { host.value = LabsHost(computer.copy(settingsWrite = false), settings) }
    compose.onNodeWithText("Enable deletion").assertDoesNotExist()
    row.assertIsNotEnabled()
    assertEquals(emptyList<Boolean>(), changes)
    compose.runOnIdle { host.value = LabsHost(computer, settings) }
    row.performClick()
    compose.onNodeWithText("Enable deletion").performClick()
    assertEquals(listOf(true), changes)
    row.assertIsOff()
    compose.runOnIdle { host.value = LabsHost(computer.copy(online = false), settings) }
    row.assertDoesNotExist()
    compose.onNodeWithText("Connect a computer", substring = true).assertExists()
  }
}
