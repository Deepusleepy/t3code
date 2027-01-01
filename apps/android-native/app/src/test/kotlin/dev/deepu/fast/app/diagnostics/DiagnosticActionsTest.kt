package dev.deepu.fast.app.diagnostics

import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.AppearanceState
import dev.deepu.fast.app.settings.SettingsScreen
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.core.fakehost.FakeWorld
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticActionsTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)

  private fun copied() = compose.activity.getSystemService(ClipboardManager::class.java)!!.primaryClip?.getItemAt(0)?.text?.toString()

  @Test
  fun supportActionsOmitRealConnectionDetailsAndOnlyShareByRequest() {
    app.pair()
    compose.setContent { SettingsScreen(app.core, {}, {}, {}, {}) }
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("About"))
    compose.onNodeWithText("About").performClick()
    compose.onNodeWithText("Copy diagnostics").performClick()
    val summary = checkNotNull(copied())
    assertTrue(summary.startsWith("Terce Code "))
    assertTrue(summary.contains("Computers: 1"))
    for (secret in listOf(FakeWorld.ORIGIN, FakeWorld.LABEL, FakeWorld.CODE, FakeWorld.TITLES.first())) {
      assertFalse(summary, secret in summary)
    }
    assertNull(shadowOf(compose.activity).nextStartedActivity)
    compose.onNodeWithText("Report a bug").performClick()
    compose.waitForIdle()
    assertEquals(Intent.ACTION_CHOOSER, shadowOf(compose.activity).nextStartedActivity.action)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun crashPromptDoesNothingUntilTheUserChoosesAnAction() {
    val activity = compose.activity
    val crash = CrashFile(activity)
    crash.save(IllegalStateException("private chat"))
    val report = checkNotNull(crash.report())
    compose.runOnIdle { LocalDiagnostics.prompt(activity, crash, report, AppearanceState(mode = ThemeMode.Dark)) }
    compose.onNodeWithText("Terce closed unexpectedly").assertExists()
    assertNull(shadowOf(activity).nextStartedActivity)
    assertNull(copied())
    compose.onNodeWithText("Copy").performClick()
    compose.waitForIdle()
    assertEquals(report.trace, copied())
    assertFalse(report.trace.contains("private chat"))
    compose.onNodeWithText("Export").performClick()
    compose.waitForIdle()
    assertEquals(Intent.ACTION_CHOOSER, shadowOf(activity).nextStartedActivity.action)
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Delete report").assertDoesNotExist()
    assertEquals(report, crash.report())
    assertNull(crash.pending())
    app.pair()
    compose.setContent { DiagnosticActions(app.core) }
    app.waitFor("Saved crash report")
    compose.onNodeWithText("Saved crash report").performClick()
    compose.onNodeWithText("Delete report").performClick()
    app.waitFor { crash.read() == null && !app.shows("Saved crash report") }
  }
}
