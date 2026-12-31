package dev.deepu.fast.app.speech

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioAttributes
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.composerField
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.speech.Availability
import dev.deepu.fast.core.speech.DictationInput
import dev.deepu.fast.core.speech.MicrophoneDenied
import dev.deepu.fast.core.speech.Playback
import dev.deepu.fast.core.speech.ReadAloudController
import dev.deepu.fast.core.speech.Speaker
import dev.deepu.fast.core.speech.SpeechService
import dev.deepu.fast.core.speech.SpeechSettings
import dev.deepu.fast.core.speech.SynthesisProvider
import dev.deepu.fast.core.speech.TranscriptionHost
import dev.deepu.fast.core.speech.Voice
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.shadows.util.DataSource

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

  private fun service(http: HttpTransport) =
    SpeechService(home, Origin("https", "home", null), http) { _, _ -> error("Unexpected upload") }

  @Implements(MediaPlayer::class)
  class SpeedTrackingPlayer : ShadowMediaPlayer() {
    var rate = 1f
    @Implementation override fun setDataSource(path: String) {
      assertTrue(Looper.getMainLooper().isCurrentThread)
      super.setDataSource(path)
    }
    @Implementation override fun prepareAsync() = invokePreparedListener()
    @Implementation fun setPlaybackParams(params: PlaybackParams) { rate = params.speed }
  }

  @Config(shadows = [SpeedTrackingPlayer::class])
  @Test fun reconnectKeepsLocalPlaybackAndUsesTheNewHostForTheNextRead() {
    val requests = mutableListOf<String>()
    fun session(name: String) = service {
      requests += name
      HttpResponse(200, """{"token":"audio"}""")
    }
    var connected by mutableStateOf<SpeechService?>(session("old"))
    lateinit var reader: ReadAloudController
    ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(120_000, 0) }
    compose.setContent {
      val current = connected
      reader = rememberReader(thread.value, home) { current }
    }
    val original = reader
    fun read(id: String) = compose.runOnIdle { reader.toggle(MessageId(id), id) }
    read("first")
    compose.runOnIdle {
      assertEquals(Playback.Playing, reader.state.value.playback)
      reader.stop()
      connected = null
    }
    read("offline")
    compose.waitUntil(5_000) { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
    val tts = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
    compose.runOnIdle {
      tts.simulateSynthesizeToFileResult(TextToSpeech.SUCCESS)
      tts.onInitListener.onInit(TextToSpeech.SUCCESS)
    }
    compose.waitUntil(5_000) {
      shadowOf(Looper.getMainLooper()).idle()
      reader.state.value.playback != Playback.Loading
    }
    assertEquals(Playback.Playing, reader.state.value.playback)
    compose.runOnIdle { connected = session("new") }
    compose.runOnIdle {
      assertTrue(reader === original)
      assertEquals(Playback.Playing, reader.state.value.forMessage(MessageId("offline")))
      assertEquals("offline", tts.lastSynthesizeToFileText)
      assertFalse(tts.isShutdown)
    }
    read("next")
    compose.runOnIdle {
      assertEquals(listOf("old", "new"), requests)
      assertEquals(Playback.Playing, reader.state.value.forMessage(MessageId("next")))
      reader.stop()
    }
  }

  @Config(shadows = [SpeedTrackingPlayer::class])
  @Test fun playerAppliesSpeedWhenProviderDoesNot() = runBlocking {
    val service = service {
      val catalog = """{"defaultModel":"model","speedAppliedByProvider":false,"models":[]}"""
      HttpResponse(200, if (it.method == "GET") catalog else """{"token":"audio"}""")
    }
    val source = DataSource.toDataSource("https://home/api/voice/synthesis/audio?token=audio")
    ShadowMediaPlayer.addMediaInfo(source, ShadowMediaPlayer.MediaInfo())
    lateinit var media: SpeedTrackingPlayer
    ShadowMediaPlayer.setCreateListener { _, shadow -> media = shadow as SpeedTrackingPlayer }
    for (provider in listOf(SynthesisProvider.openrouter, SynthesisProvider.elevenlabs)) {
      val player = AndroidSpeaker(compose.activity, Voice(provider, speed = 1.25)) { service }
      val playing = launch { player.play("Hello") { player.stop() } }
      playing.join()
      assertTrue(playing.isCancelled)
      assertEquals(1.25f, media.rate)
      assertEquals(AudioAttributes.USAGE_MEDIA, media.audioAttributes.usage)
      assertEquals(ShadowMediaPlayer.State.END, media.state)
    }
  }

  @Test fun cancelledStreamNeverPostsToTheAudioUrl() = runBlocking {
    val requests = mutableListOf<HttpRequest>()
    val service = service {
      requests += it
      if (it.url.endsWith("/stream")) currentCoroutineContext().cancel()
      HttpResponse(200, """{"token":"audio"}""")
    }
    val player = AndroidSpeaker(compose.activity, Voice(SynthesisProvider.xai)) { service }
    launch { player.play("Hello") { error("Cancelled") } }.join()
    assertEquals(listOf("https://home/api/voice/synthesis/xai/stream"), requests.map { it.url })
  }

  @Test fun retryCannotStartRecognitionWhileCancelledAudioReadStillOwnsTheMic() = runBlocking {
    val app = compose.activity.application
    shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
    val reading = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    lateinit var recorder: AudioRecord
    val source = object : ShadowAudioRecord.AudioRecordSource {
      var reads = 0
      override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
        if (reads++ == 0) return 0
        reading.complete(Unit)
        release.await()
        return 1
      }
    }
    ShadowAudioRecord.setSourceProvider {
      recorder = it
      source
    }
    val service = service { error("Unexpected request") }
    val input = AndroidDictation(app) { service }
    try {
      val first = launch { input.record(hosts[1], CompletableDeferred()) {} }
      reading.await()
      first.cancel()
      val retry = launch(start = CoroutineStart.UNDISPATCHED) {
        input.record(hosts[0], CompletableDeferred()) {}
      }
      assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
      release.countDown()
      first.join()
      assertEquals(AudioRecord.STATE_UNINITIALIZED, recorder.state)
      val recognizer = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
      retry.cancelAndJoin()
      assertTrue(shadowOf(recognizer).isDestroyed)
    } finally {
      release.countDown()
      ShadowAudioRecord.clearSource()
    }
  }

  @Implements(AudioRecord::class)
  class UnexpectedRecorder {
    @Implementation fun startRecording(): Unit = error("Stopped retry opened the microphone")
  }

  @Config(shadows = [UnexpectedRecorder::class])
  @Test fun stoppedRetriesNeverReopenTheMicrophoneAfterWaitingForIt() = runBlocking {
    val app = compose.activity.application
    shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
    val input = AndroidDictation(app) { service { error("Unexpected request") } }
    val first = launch(start = CoroutineStart.UNDISPATCHED) { input.record(hosts[0], CompletableDeferred()) {} }
    val original = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    val stop = CompletableDeferred<Unit>()
    val retries = hosts.take(2).map { host ->
      async(start = CoroutineStart.UNDISPATCHED) { input.record(host, stop) {} }
    }
    stop.complete(Unit)
    first.cancelAndJoin()
    for (retry in retries) assertEquals("", retry.await())
    assertEquals(original, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
  }

  @Test fun consecutiveEmptyReadsFailAndReleaseTheRecorder() = runBlocking {
    val app = compose.activity.application
    shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    val input = AndroidDictation(app) { service { error("Unexpected request") } }
    lateinit var recorder: AudioRecord
    val source = object : ShadowAudioRecord.AudioRecordSource {
      var reads = 0
      override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
        reads++
        require(reads <= 52)
        return if (reads == 2) 1 else 0
      }
    }
    ShadowAudioRecord.setSourceProvider {
      recorder = it
      source
    }
    try {
      assertFailsWith<IllegalStateException> { input.record(hosts[1], CompletableDeferred()) {} }
      assertEquals(52, source.reads)
      assertEquals(AudioRecord.STATE_UNINITIALIZED, recorder.state)
    } finally {
      ShadowAudioRecord.clearSource()
    }
  }

  @Test fun microphonePermissionCanOnlyBeRequestedAgainAfterAResult() {
    val requests = mutableListOf<Int>()
    val owner = object : ActivityResultRegistryOwner {
      override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
          requests += requestCode
        }
      }
    }
    compose.setContent {
      CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
        FastThemeProvider(false) {
          val input = remember { DictationInput { _, _, _ -> throw MicrophoneDenied() } }
          val controller = rememberDictationController(thread.value, draft, input)
          DictationBar(thread.value, SpeechSettings(true), hosts, controller)
        }
      }
    }
    click("Dictate")
    click("Allow mic")
    click("Allow mic")
    compose.runOnIdle { owner.activityResultRegistry.dispatchResult(requests.single(), false) }
    click("Allow mic")
    compose.runOnIdle {
      assertEquals(2, requests.size)
      owner.activityResultRegistry.dispatchResult(requests.last(), true)
    }
    compose.onNodeWithText("Dictate").assertIsDisplayed()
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

  @Test fun dictationFollowsTheVisibleQueuedEditAndThenTheMainDraft() {
    val queued = TextFieldState("Queued")
    var editing by mutableStateOf<TextFieldState?>(queued)
    val input = DictationInput { _, stop, _ -> stop.await(); "words" }
    compose.setContent {
      FastThemeProvider {
        val field = composerField(draft, editing)
        DictationBar(thread.value, SpeechSettings(true), hosts, rememberDictationController(thread.value, field, input))
      }
    }
    click("Dictate")
    click("Stop")
    compose.runOnIdle {
      assertEquals("Queued words", queued.text.toString())
      assertEquals("A word here", draft.text.toString())
      editing = null
    }
    click("Dictate")
    click("Stop")
    compose.runOnIdle { assertEquals("A words here", draft.text.toString()) }
  }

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
