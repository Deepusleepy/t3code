package dev.deepu.fast.app.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.deepu.fast.core.speech.Speaker
import dev.deepu.fast.core.speech.SpeechService
import dev.deepu.fast.core.speech.SpeechWire
import dev.deepu.fast.core.speech.Voice
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class AndroidSpeaker private constructor(
  private val local: Context?,
  private val remote: SpeechService?,
  private val voice: Voice?,
) : Speaker {
  constructor(context: Context) : this(context.applicationContext, null, null)
  constructor(service: SpeechService, voice: Voice) : this(null, service, voice)

  override val chunkLimit get() = if (local == null) SpeechWire.maxText else TextToSpeech.getMaxSpeechInputLength()
  private var player: MediaPlayer? = null
  private var engine: TextToSpeech? = null

  override suspend fun play(text: String, started: () -> Unit) {
    if (remote != null) {
      val url = remote.stream(text, checkNotNull(voice))
      try {
        currentCoroutineContext().ensureActive()
        playSource(url, started)
      } catch (failure: Exception) {
        withContext(NonCancellable) {
          withTimeoutOrNull(3000) { runCatching { remote.stop(url) } }
        }
        throw failure
      }
    } else {
      val context = checkNotNull(local)
      var file: File? = null
      try {
        withContext(Dispatchers.IO) { file = File.createTempFile("speech-", ".wav", context.cacheDir) }
        val output = checkNotNull(file)
        synthesize(context, text, output)
        playSource(output.path, started)
      } finally {
        withContext(NonCancellable + Dispatchers.IO) { file?.delete() }
      }
    }
  }

  private suspend fun synthesize(context: Context, text: String, output: File) {
    val ready = CompletableDeferred<Int>()
    val tts = engine ?: TextToSpeech(context) { ready.complete(it) }.also {
      engine = it
      check(withTimeoutOrNull(10_000) { ready.await() } == TextToSpeech.SUCCESS)
    }
    val complete = CompletableDeferred<Boolean>()
    val id = output.name
    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String?) {}
      override fun onDone(utteranceId: String?) {
        if (utteranceId == id) complete.complete(true)
      }
      @Deprecated("Required by Android")
      override fun onError(utteranceId: String?) {
        if (utteranceId == id) complete.complete(false)
      }
    })
    check(tts.synthesizeToFile(text, null, output, id) == TextToSpeech.SUCCESS)
    check(withTimeoutOrNull(60_000) { complete.await() } == true)
  }

  private suspend fun playSource(source: String, started: () -> Unit) {
    val media = MediaPlayer()
    player = media
    val prepared = CompletableDeferred<Unit>()
    val done = CompletableDeferred<Unit>()
    try {
      media.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
      media.setOnPreparedListener { prepared.complete(Unit) }
      media.setOnCompletionListener { done.complete(Unit) }
      media.setOnErrorListener { _, _, _ ->
        prepared.completeExceptionally(IllegalStateException())
        done.completeExceptionally(IllegalStateException())
        true
      }
      media.setDataSource(source)
      media.prepareAsync()
      check(withTimeoutOrNull(30_000) { prepared.await() } != null)
      media.start()
      started()
      done.await()
    } finally {
      if (player === media) {
        player = null
        media.release()
      }
    }
  }

  override fun pause() = checkNotNull(player).pause()
  override fun resume() = checkNotNull(player).start()

  override fun stop() {
    player?.release()
    player = null
    engine?.shutdown()
    engine = null
  }
}
