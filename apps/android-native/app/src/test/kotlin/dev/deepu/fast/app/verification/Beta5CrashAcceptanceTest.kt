package dev.deepu.fast.app.verification

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.diagnostics.CrashFile
import dev.deepu.fast.app.diagnostics.LocalDiagnostics
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = FastApp::class, qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Beta5CrashAcceptanceTest {
  @get:Rule val compose = createEmptyComposeRule()

  private fun prompt() = compose.onAllNodesWithText("closed unexpectedly", substring = true).fetchSemanticsNodes()

  @Test fun dismissAcknowledgesTheSavedCrashAcrossLaunches() = reopen()

  @Test @Config(qualifiers = "w390dp-h858dp-xhdpi")
  fun dismissAcknowledgesTheSavedCrashOnWidePhones() = reopen()

  private fun reopen() {
    assumeTrue(System.getProperty("fast.verifyBeta5Acceptance") == "true")
    val app = RuntimeEnvironment.getApplication() as FastApp
    val file = app.noBackupFilesDir.resolve("latest-crash.txt")
    val report = CrashFile(file)
    report.save(IllegalStateException("fixture"))
    val installed = LocalDiagnostics.javaClass.getDeclaredField("installed").apply { isAccessible = true }
    val first = Robolectric.buildActivity(MainActivity::class.java).setup()
    val original = Thread.getDefaultUncaughtExceptionHandler()
    try {
      app.firstFrame.complete(Unit)
      compose.waitUntil(5000) { prompt().isNotEmpty() }
      val branded = compose.onAllNodesWithText("Terce closed unexpectedly").fetchSemanticsNodes().size == 1
      compose.onNodeWithContentDescription("Close").performClick()
      compose.onNodeWithText("Delete report").assertDoesNotExist()
      first.pause().stop().destroy()
      val next = Robolectric.buildActivity(MainActivity::class.java).setup()
      try {
        installed.setBoolean(null, false)
        LocalDiagnostics.install(app)
        val repeated = try {
          compose.waitUntil(1500) { prompt().isNotEmpty() }
          true
        } catch (_: ComposeTimeoutException) {
          false
        }
        assertTrue(branded && !repeated, "Terce title=$branded, same crash shown on fresh launch=$repeated")
      } finally {
        next.pause().stop().destroy()
      }
    } finally {
      if (!first.get().isDestroyed) first.pause().stop().destroy()
      installed.setBoolean(null, false)
      Thread.setDefaultUncaughtExceptionHandler(original)
      report.delete()
    }
  }
}
