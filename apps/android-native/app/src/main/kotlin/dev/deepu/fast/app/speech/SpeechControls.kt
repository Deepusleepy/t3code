package dev.deepu.fast.app.speech

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.speech.Availability
import dev.deepu.fast.core.speech.DictationController
import dev.deepu.fast.core.speech.DictationInput
import dev.deepu.fast.core.speech.DictationState
import dev.deepu.fast.core.speech.Playback
import dev.deepu.fast.core.speech.ReadAloudController
import dev.deepu.fast.core.speech.Speaker
import dev.deepu.fast.core.speech.SpeechSettings
import dev.deepu.fast.core.speech.TranscriptionHost
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val microphone = Glyph("M9 5a3 3 0 1 1 6 0v7a3 3 0 1 1 -6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3")
private val volume = Glyph("M3 9h4l5 -4v14l-5 -4h-4z M16 9a4 4 0 0 1 0 6 M19 6a8 8 0 0 1 0 12")
private val pause = Glyph("M9 5v14 M15 5v14")
private val play = Glyph("M6 4l13 8l-13 8z", filled = true)

@Composable
@NonRestartableComposable
private fun Action(text: String, glyph: Glyph? = null, onClick: () -> Unit) {
  Pressable(onClick, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape)) {
    Row(Modifier.padding(horizontal = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      if (glyph != null) Icon(glyph, Fast.colors.primaryText, 17.dp)
      Txt(text, Fast.type.footnoteMedium, Fast.colors.primaryText)
    }
  }
}

@Composable
internal fun rememberDictationController(
  thread: ThreadRef,
  draft: TextFieldState,
  input: DictationInput,
): DictationController {
  val scope = rememberCoroutineScope()
  return remember(thread, draft, input) {
    DictationController(scope, input) { target, transcript ->
      if (target == thread) draft.edit {
        val start = selection.min
        val end = selection.max
        val before = if (start > 0 && !draft.text[start - 1].isWhitespace() && transcript.first().isLetterOrDigit()) " " else ""
        val after = if (end < length && draft.text[end].isLetterOrDigit()) " " else ""
        replace(start, end, before + transcript + after)
        selection = TextRange(start + before.length + transcript.length)
      }
    }
  }
}

@Composable
internal fun DictationBar(
  thread: ThreadRef,
  settings: SpeechSettings,
  hosts: List<TranscriptionHost>,
  controller: DictationController,
  modifier: Modifier = Modifier,
) {
  val activity = LocalActivity.current
  var needsSettings by rememberSaveable { mutableStateOf(false) }
  var permissionInFlight by rememberSaveable { mutableStateOf(false) }
  val permission = rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestPermission() }) { granted ->
    permissionInFlight = false
    needsSettings = !granted && activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == false
    if (granted && controller.state.value == DictationState.PermissionDenied) controller.cancel()
  }
  if (!settings.enabled) return
  val host = settings.selected(hosts)
  val state by controller.state.collectAsState()
  val ready = host?.availability == Availability.Ready
  val available = ready || host?.availability == Availability.Busy
  LifecycleStartEffect(controller, thread, settings.hostId to available) { onStopOrDispose { controller.cancel() } }
  val status = when {
    host == null -> "Host unavailable"
    state == DictationState.Recording -> "Recording…"
    state == DictationState.Transcribing -> "Transcribing…"
    !ready -> host.statusLabel()
    state == DictationState.NoSpeech -> "No speech detected"
    state == DictationState.PermissionDenied -> "Microphone access required"
    state == DictationState.Error -> "Dictation failed"
    else -> host.name
  }
  Row(
    modifier.fillMaxWidth().clip(Fast.radius.cardShape).background(Fast.colors.groupedCard).padding(horizontal = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(status, Fast.type.footnote, if (state == DictationState.Recording) Fast.colors.dangerForeground else Fast.colors.foregroundMuted,
      Modifier.weight(1f).padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite })
    if (ready || state == DictationState.Transcribing || state == DictationState.Recording) {
      if (state == DictationState.Recording) Action("Stop", Glyphs.Stop, controller::stop)
      if (state != DictationState.Idle) Action("Cancel", onClick = controller::cancel)
      if (state == DictationState.PermissionDenied) {
        Action("Allow mic") {
          if (!permissionInFlight) {
            permissionInFlight = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
          }
        }
        if (needsSettings && activity != null) {
          Action("Settings") {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName))
            try {
              activity.startActivity(intent)
            } catch (_: android.content.ActivityNotFoundException) {
              needsSettings = false
            } catch (_: SecurityException) {
              needsSettings = false
            }
          }
        }
      } else if (state != DictationState.Recording && state != DictationState.Transcribing) {
        Action(if (state == DictationState.Idle) "Dictate" else "Retry", microphone) { controller.start(thread, settings, hosts) }
      }
    }
  }
}

@Composable
internal fun rememberReadAloudController(thread: ThreadRef, speaker: Speaker): ReadAloudController {
  val scope = rememberCoroutineScope()
  val controller = remember(scope, speaker) { ReadAloudController(scope, speaker) }
  LifecycleStartEffect(thread, controller) { onStopOrDispose { controller.stop() } }
  return controller
}

@Composable
internal fun ReadAloudControl(
  message: MessageId,
  text: String,
  controller: ReadAloudController,
  modifier: Modifier = Modifier,
) {
  if (text.isBlank()) return
  val states = remember(controller, message) {
    controller.state.map { it.forMessage(message) }.distinctUntilChanged()
  }
  val playback by states.collectAsState(controller.state.value.forMessage(message))
  val toggle = { controller.toggle(message, text) }
  Row(modifier.clip(CircleShape).background(Fast.colors.groupedCard), verticalAlignment = Alignment.CenterVertically) {
    when (playback) {
      Playback.Idle -> Action("Read aloud", volume, toggle)
      Playback.Loading -> Txt("Loading…", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(start = 14.dp))
      Playback.Playing -> Action("Pause", pause, toggle)
      Playback.Paused -> Action("Resume", play, toggle)
      Playback.Error -> Action("Retry audio", volume, toggle)
    }
    if (playback != Playback.Idle) Action("Stop", Glyphs.Stop, controller::stop)
  }
}
