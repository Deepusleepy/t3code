package dev.deepu.fast.core.speech

import dev.deepu.fast.core.MessageId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class Playback { Idle, Loading, Playing, Paused, Error }

data class ReadAloudState(val message: MessageId? = null, val playback: Playback = Playback.Idle) {
  fun forMessage(id: MessageId) = if (message == id) playback else Playback.Idle
}

interface Speaker {
  val chunkLimit: Int get() = SpeechWire.maxText
  suspend fun play(text: String, started: () -> Unit)
  fun pause()
  fun resume()
  fun stop()
}

class ReadAloudController(private val scope: CoroutineScope, private val speaker: Speaker) {
  private val current = MutableStateFlow(ReadAloudState())
  val state = current.asStateFlow()
  private var job: Job? = null
  private var generation = 0L

  fun toggle(message: MessageId, text: String) {
    val state = current.value
    when (state.forMessage(message)) {
      Playback.Loading -> return
      Playback.Playing, Playback.Paused -> {
        val pause = state.playback == Playback.Playing
        try {
          if (pause) speaker.pause() else speaker.resume()
          current.value = state.copy(playback = if (pause) Playback.Paused else Playback.Playing)
        } catch (_: Exception) {
          stop()
          current.value = state.copy(playback = Playback.Error)
        }
      }
      Playback.Idle, Playback.Error -> {
        stop()
        if (text.isBlank()) return
        val run = generation
        current.value = ReadAloudState(message, Playback.Loading)
        job = scope.launch {
          try {
            for (chunk in SpeechWire.chunks(text, speaker.chunkLimit)) {
              ensureActive()
              if (run != generation) return@launch
              if (chunk.isBlank()) continue
              current.value = ReadAloudState(message, Playback.Loading)
              speaker.play(chunk) {
                if (run == generation && current.value.playback == Playback.Loading) {
                  current.value = ReadAloudState(message, Playback.Playing)
                }
              }
            }
            if (run == generation) current.value = ReadAloudState()
          } catch (cancelled: CancellationException) {
            if (run == generation) current.value = ReadAloudState()
            throw cancelled
          } catch (_: Exception) {
            if (run == generation) current.value = ReadAloudState(message, Playback.Error)
          } finally {
            if (run == generation) {
              generation++
              speaker.stop()
            }
          }
        }
      }
    }
  }

  fun stop() {
    generation++
    job?.cancel()
    job = null
    speaker.stop()
    current.value = ReadAloudState()
  }
}
