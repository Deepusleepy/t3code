package dev.deepu.fast.core.speech

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SpeechSettings(val enabled: Boolean = false, val hostId: EnvironmentId? = null) {
  fun selected(hosts: List<TranscriptionHost>) = hosts.singleOrNull { it.id == hostId }

  fun select(host: TranscriptionHost) = if (host.availability == Availability.Ready) copy(hostId = host.id) else this
}

enum class DictationState { Idle, Recording, Transcribing, NoSpeech, PermissionDenied, Error }

class MicrophoneDenied : Exception()

fun interface DictationInput {
  suspend fun record(host: TranscriptionHost, stop: Deferred<Unit>, transcribing: () -> Unit): String
}

class DictationController(
  private val scope: CoroutineScope,
  private val input: DictationInput,
  private val insert: (ThreadRef, String) -> Unit,
) {
  private val current = MutableStateFlow(DictationState.Idle)
  val state = current.asStateFlow()
  private var recording: Job? = null
  private var stopSignal: CompletableDeferred<Unit>? = null
  private var generation = 0L

  fun start(thread: ThreadRef, settings: SpeechSettings, hosts: List<TranscriptionHost>) {
    val host = settings.selected(hosts) ?: return
    if (!settings.enabled || host.availability != Availability.Ready || recording?.isActive == true) return
    val run = ++generation
    val stop = CompletableDeferred<Unit>()
    stopSignal = stop
    current.value = DictationState.Recording
    recording = scope.launch {
      try {
        val text = input.record(host, stop) {
          if (run == generation) current.value = DictationState.Transcribing
        }.trim()
        ensureActive()
        if (run != generation) return@launch
        if (text.isEmpty()) {
          current.value = DictationState.NoSpeech
        } else {
          current.value = DictationState.Idle
          insert(thread, text)
        }
      } catch (cancelled: CancellationException) {
        if (run == generation) current.value = DictationState.Idle
        throw cancelled
      } catch (_: MicrophoneDenied) {
        if (run == generation) current.value = DictationState.PermissionDenied
      } catch (_: Exception) {
        if (run == generation) current.value = DictationState.Error
      } finally {
        if (run == generation) {
          stopSignal = null
          generation++
        }
      }
    }
  }

  fun stop() {
    if (current.value != DictationState.Recording) return
    current.value = DictationState.Transcribing
    stopSignal?.complete(Unit)
  }

  fun cancel() {
    generation++
    recording?.cancel()
    recording = null
    stopSignal = null
    current.value = DictationState.Idle
  }
}
