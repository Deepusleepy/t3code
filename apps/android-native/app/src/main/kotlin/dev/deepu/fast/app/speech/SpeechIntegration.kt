package dev.deepu.fast.app.speech

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.core.ThreadRef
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
  return listOf(local) + environments.filter { choose || it.id == settings.hostId }.map { host ->
    key(host.id) {
      val online = host.link == LinkStatus.Online
      val status = if (!choose) Availability.Ready else produceState(Availability.Checking, core, online) {
        value = if (!online) Availability.Offline else try {
          core.speechService(host.id)?.status() ?: Availability.Offline
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          Availability.Unsupported
        }
      }.value
      TranscriptionHost.remote(host.id, host.label, online, true, status = status)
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
internal fun reader(core: T3Core, ref: ThreadRef): ReadAloudController {
  val context = LocalContext.current
  val settings = speechPrefs()?.state?.collectAsState()?.value
  val host = settings?.takeIf { it.enabled && it.hostId == ref.environmentId }?.hostId
  val speaker = remember(host, context, core) {
    host?.let(core::speechService)?.let { AndroidSpeaker(it, Voice(SynthesisProvider.local)) } ?: AndroidSpeaker(context)
  }
  return rememberReadAloudController(ref, speaker)
}
