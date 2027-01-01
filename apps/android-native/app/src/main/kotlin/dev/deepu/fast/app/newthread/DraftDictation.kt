package dev.deepu.fast.app.newthread

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.speech.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.access.speechService
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.speech.*

@Composable
internal fun DraftDictation(core: T3Core, ref: ThreadRef, field: TextFieldState): (() -> Unit)? {
  val app = LocalContext.current.applicationContext as? FastApp ?: return null
  val prefs by produceState<SpeechPrefs?>(null, app) {
    app.firstFrame.await()
    value = app.speech
  }
  val settings = prefs?.state?.collectAsStateWithLifecycle()?.value?.takeIf { it.enabled } ?: return null
  val input = remember(core) { AndroidDictation(app) { checkNotNull(core.speechService(it)) } }
  val host = if (settings.hostId == null) remember(input) { input.device() } else {
    val environments by core.environments.collectAsStateWithLifecycle()
    val facts by core.facts.collectAsStateWithLifecycle()
    val remote = environments.firstOrNull { it.id == settings.hostId } ?: return null
    val config = facts[remote.id]
    TranscriptionHost.remote(remote.id, remote.label, remote.link == LinkStatus.Online && config?.confirmedSession != null,
      config?.abilities?.voiceTranscription == true, status = Availability.Ready)
  }
  val controller = rememberDictationController(ref, field, input)
  val state by controller.state.collectAsStateWithLifecycle()
  LifecycleStartEffect(controller, host) { onStopOrDispose { controller.cancel() } }
  if (state != DictationState.Idle || host.availability != Availability.Ready) {
    DictationBar(ref, settings, listOf(host), controller)
    return null
  }
  return { controller.start(ref, settings, listOf(host)) }
}
