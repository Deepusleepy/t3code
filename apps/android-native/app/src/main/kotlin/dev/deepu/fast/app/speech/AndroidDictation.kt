package dev.deepu.fast.app.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.speech.DictationInput
import dev.deepu.fast.core.speech.MicrophoneDenied
import dev.deepu.fast.core.speech.SpeechService
import dev.deepu.fast.core.speech.SpeechWire.sampleRate
import dev.deepu.fast.core.speech.TranscriptionHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val microphoneLock = Mutex()

internal class AndroidDictation(context: Context, private val service: (EnvironmentId) -> SpeechService) : DictationInput {
  private val app = context.applicationContext

  fun device() = TranscriptionHost.device(
    Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(app),
  )

  override suspend fun record(host: TranscriptionHost, stop: Deferred<Unit>, transcribing: () -> Unit): String {
    if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) throw MicrophoneDenied()
    val id = host.id ?: return microphoneLock.withLock { local(stop, transcribing) }
    val target = service(id)
    require(target.id == id)
    val samples = microphoneLock.withLock { capture(stop) }
    transcribing()
    return if (samples.isEmpty()) "" else target.transcribe(host, samples)
  }

  private suspend fun local(stop: Deferred<Unit>, transcribing: () -> Unit) = withContext(Dispatchers.Main.immediate) {
    ensureActive()
    if (stop.isCompleted) return@withContext ""
    check(Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
    val result = CompletableDeferred<String>()
    try {
      recognizer.setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onEndOfSpeech() = transcribing()
        override fun onResults(results: Bundle?) {
          result.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
        }
        override fun onError(error: Int) {
          when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> result.complete("")
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> result.completeExceptionally(MicrophoneDenied())
            else -> result.completeExceptionally(IllegalStateException())
          }
        }
      })
      val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
      recognizer.startListening(intent)
      withTimeoutOrNull(120_000) {
        select<String> {
          result.onAwait { it }
          stop.onAwait {
            recognizer.stopListening()
            withTimeoutOrNull(15_000) { result.await() } ?: error("No recognition result")
          }
        }
      } ?: error("Recognition timed out")
    } finally {
      recognizer.cancel()
      recognizer.destroy()
    }
  }

  private suspend fun capture(stop: Deferred<Unit>) = withContext(Dispatchers.IO) {
    ensureActive()
    if (stop.isCompleted) return@withContext ShortArray(0)
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val min = AudioRecord.getMinBufferSize(sampleRate, channel, encoding)
    check(min > 0)
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, channel, encoding, maxOf(min, 8192))
    try {
      recorder.startRecording()
      check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
      val limit = sampleRate * 120
      var samples = ShortArray(sampleRate)
      var count = 0
      var emptyReads = 0
      while (!stop.isCompleted && count < limit) {
        currentCoroutineContext().ensureActive()
        if (count == samples.size) samples = samples.copyOf(minOf(count * 2, limit))
        val read = recorder.read(samples, count, minOf(1024, samples.size - count))
        check(read >= 0)
        if (read == 0) {
          check(++emptyReads < 50) { "Microphone returned no samples" }
          delay(10)
          continue
        }
        emptyReads = 0
        count += read
      }
      if (count == samples.size) samples else samples.copyOf(count)
    } finally {
      recorder.release()
    }
  }
}
