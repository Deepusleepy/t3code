package dev.deepu.fast.app.speech

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.speech.Availability
import dev.deepu.fast.core.speech.DictationInput
import dev.deepu.fast.core.speech.Speaker
import dev.deepu.fast.core.speech.SpeechSettings
import dev.deepu.fast.core.speech.TranscriptionHost
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h760dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeechUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val home = EnvironmentId("home")
  private val thread = mutableStateOf(ThreadRef(home, ThreadId("thread")))
  private val hosts = listOf(
    TranscriptionHost.device(true),
    TranscriptionHost.remote(home, "Desktop", true, true, status = Availability.Ready),
    TranscriptionHost.remote(EnvironmentId("studio"), "Studio", false, true),
    TranscriptionHost.remote(EnvironmentId("work"), "Work", true, false),
  )
  private val speaker = object : Speaker {
    var speaking = false
    override suspend fun play(text: String, started: () -> Unit) {
      speaking = true
      started()
      awaitCancellation()
    }
    override fun pause() { speaking = false }
    override fun resume() { speaking = true }
    override fun stop() { speaking = false }
  }

  @Test fun corruptPreferencesFailClosedAndSelectionPersists() {
    val app = compose.activity.applicationContext
    val store = app.getSharedPreferences("speech", Context.MODE_PRIVATE)
    store.edit().putBoolean("enabled", true).putInt("host", 2).commit()
    val job = Job()
    val scope = CoroutineScope(job + Dispatchers.Default)
    runBlocking {
      val prefs = SpeechPrefs(app, scope)
      assertEquals(SpeechSettings(), prefs.state.filterNotNull().first())
      val settings = SpeechSettings(true, home)
      prefs.set(settings)
      job.children.toList().joinAll()
      assertEquals(settings, SpeechPrefs(app, scope).state.filterNotNull().first())
      job.cancel()
    }
  }

  @Test fun settingsOnlyAllowAvailableHostsAndHideTheBarWhenDisabled() {
    show(false, enabled = false)
    val switch = compose.onNodeWithContentDescription("Dictation")
    switch.assertIsOff().performClick().assertIsOn()
    compose.onNodeWithText("Transcription host").performClick()
    compose.onNodeWithText("Studio").assertIsNotEnabled()
    compose.onNodeWithText("Work").assertIsNotEnabled()
    compose.onNodeWithText("Desktop").performClick()
    compose.onNodeWithText("Recordings are sent to Desktop for transcription.").assertIsDisplayed()
    switch.performClick()
    compose.onNodeWithText("Dictate").assertDoesNotExist()
  }

  private val result = CompletableDeferred<String>()
  private val draft = TextFieldState("A word here", TextRange(2, 6))
  private var fail = false

  @Test fun stopRetryAndCancelOnlyInsertAcceptedResults() {
    fail = true
    show(false)
    click("Dictate")
    click("Stop")
    compose.onNodeWithText("Dictation failed").assertIsDisplayed()
    fail = false
    click("Retry")
    click("Stop")
    compose.onNodeWithText("Transcribing…").assertIsDisplayed()
    click("Cancel")
    compose.runOnIdle { result.complete("Hello") }
    compose.runOnIdle { assertEquals("A word here", draft.text.toString()) }
    click("Dictate")
    click("Stop")
    compose.runOnIdle { assertEquals("A Hello here", draft.text.toString()) }
  }

  @Test fun switchingThreadsStopsBothSessionsAndPlaybackCanBePausedAndStopped() {
    show(false)
    click("Read aloud")
    click("Pause")
    compose.runOnIdle { assertFalse(speaker.speaking) }
    click("Resume")
    compose.runOnIdle { assertTrue(speaker.speaking) }
    click("Stop")
    click("Read aloud")
    click("Dictate")
    compose.runOnIdle { thread.value = ThreadRef(home, ThreadId("next")) }
    compose.onNodeWithText("Read aloud").assertIsDisplayed()
    compose.onNodeWithText("Dictate").assertIsDisplayed()
    compose.runOnIdle { assertFalse(speaker.speaking) }
  }

  @Test fun light() = render(false)
  @Test fun dark() = render(true)

  private fun click(label: String) {
    compose.onNodeWithText(label).performClick()
  }

  private fun show(dark: Boolean, enabled: Boolean = true) {
    compose.setContent {
      FastThemeProvider(dark) {
        var settings by remember { mutableStateOf(SpeechSettings(enabled)) }
        val input = remember {
          DictationInput { _, stop, _ ->
            stop.await()
            check(!fail)
            result.await()
          }
        }
        val dictation = rememberDictationController(thread.value, draft, input)
        val reading = rememberReadAloudController(thread.value, speaker)
        Column(Modifier.fillMaxSize().background(Fast.colors.screen).padding(16.dp), Arrangement.spacedBy(18.dp)) {
          SpeechSettingsSection(settings, hosts, { settings = it })
          Txt("Assistant", Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
          val reply = "The release is ready. All checks passed on the latest build."
          Txt(reply, Fast.type.body, Fast.colors.foreground)
          ReadAloudControl(MessageId("reply"), reply, reading)
          DictationBar(thread.value, settings, hosts, dictation)
        }
      }
    }
  }

  private fun render(dark: Boolean) {
    val folder = System.getenv("SPEECH_SHOTS") ?: return
    val theme = if (dark) "dark" else "light"
    fun shot(name: String, sheet: Boolean = false) {
      compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        if (sheet) ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
        File(folder, "$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
    show(dark)
    shot("idle")
    click("Transcription host")
    shot("hosts", true)
    click("Desktop")
    click("Read aloud")
    click("Pause")
    click("Dictate")
    shot("recording")
  }
}
