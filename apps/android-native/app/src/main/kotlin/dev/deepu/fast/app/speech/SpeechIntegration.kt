package dev.deepu.fast.app.speech

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.access.speechService
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.speech.*
import kotlinx.coroutines.*

@Composable
private fun speechPrefs(): SpeechPrefs? {
  val app = LocalContext.current.applicationContext
  val scope = rememberCoroutineScope()
  return produceState<SpeechPrefs?>(null, app) {
    if (app is FastApp) app.firstFrame.await()
    value = (app as? FastApp)?.speech ?: SpeechPrefs(app, scope)
  }.value
}

@Composable
private fun input(core: T3Core): AndroidDictation {
  val context = LocalContext.current
  return remember(core, context) { AndroidDictation(context) { checkNotNull(core.speechService(it)) } }
}

@Composable
private fun hosts(core: T3Core, input: AndroidDictation, settings: SpeechSettings, choose: Boolean): List<TranscriptionHost> {
  val environments by core.environments.collectAsState()
  val local = remember(input) { input.device() }
  if (!settings.enabled) return listOf(local)
  val facts by core.facts.collectAsState()
  return listOf(local) + environments.filter { choose || it.id == settings.hostId }.map { host ->
    key(host.id) {
      val config = facts[host.id]
      val online = host.link == LinkStatus.Online && config?.confirmedSession != null
      val supported = config?.abilities?.voiceTranscription == true
      val status = if (!choose || !supported) Availability.Ready else produceState(Availability.Checking, core, online, config?.confirmedSession) {
        value = if (!online) Availability.Offline else try {
          core.speechService(host.id)?.status() ?: Availability.Offline
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          Availability.Unsupported
        }
      }.value
      TranscriptionHost.remote(host.id, host.label, online, supported, status = status)
    }
  }
}

@Composable
internal fun SpeechPreferences(core: T3Core) {
  val prefs = speechPrefs() ?: return
  val settings = prefs.state.collectAsState().value ?: return
  SpeechSettingsSection(settings, hosts(core, input(core), settings, true), prefs::set, Modifier.padding(Fast.space.gutter))
}

@Composable
internal fun Dictation(core: T3Core, ref: ThreadRef, field: TextFieldState) {
  val settings = speechPrefs()?.state?.collectAsState()?.value ?: return
  if (!settings.enabled) return
  val input = input(core)
  DictationBar(ref, settings, hosts(core, input, settings, false), rememberDictationController(ref, field, input))
}

@Composable
internal fun reader(core: T3Core, ref: ThreadRef, session: SessionIdentity?): ReadAloudController {
  val settings = speechPrefs()?.state?.collectAsState()?.value
  val host = settings?.takeIf { it.enabled && it.hostId == ref.environmentId }?.hostId
  return rememberReader(ref, host) { if (session != null) core.speechService(it) else null }
}

@Composable
internal fun rememberReader(ref: ThreadRef, host: EnvironmentId?, service: (EnvironmentId) -> SpeechService?): ReadAloudController {
  val context = LocalContext.current
  val latest by rememberUpdatedState(service)
  val speaker = remember(host, context) {
    AndroidSpeaker(context) { host?.let(latest) }
  }
  return rememberReadAloudController(ref, speaker)
}
