package dev.deepu.fast.app.diagnostics

import android.content.ClipboardManager
import android.content.DialogInterface
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.settings.SettingsScreen
import dev.deepu.fast.core.fakehost.FakeWorld
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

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
  fun crashPromptDoesNothingUntilTheUserChoosesAnAction() {
    val activity = compose.activity
    val crash = CrashFile(activity.noBackupFilesDir.resolve("test-crash"))
    crash.save(IllegalStateException("private chat"))
    val report = checkNotNull(crash.read())
    compose.runOnIdle { LocalDiagnostics.prompt(activity, crash, report) }
    val dialog = ShadowAlertDialog.getLatestAlertDialog()
    assertNull(shadowOf(activity).nextStartedActivity)
    assertNull(copied())
    assertEquals("Dismiss", dialog.getButton(DialogInterface.BUTTON_NEGATIVE).text)
    assertEquals("Export", dialog.getButton(DialogInterface.BUTTON_NEUTRAL).text)
    compose.runOnIdle { dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
    compose.waitForIdle()
    assertEquals(report, copied())
    assertFalse(report.contains("private chat"))
  }
}
