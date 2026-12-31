package dev.deepu.fast.app.speech

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.FastSwitch
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.speech.Availability
import dev.deepu.fast.core.speech.SpeechSettings
import dev.deepu.fast.core.speech.TranscriptionHost

internal fun TranscriptionHost.statusLabel() = when (availability) {
  Availability.Ready -> if (id == null) "On-device recognition" else "Connected · Ready"
  Availability.Offline -> "Offline"
  Availability.Unsupported -> if (id == null) "On-device recognition unavailable" else "Dictation unsupported"
  Availability.MissingModel -> "Install a speech model on this host"
  Availability.Busy -> "Already transcribing"
  Availability.Checking -> "Checking availability…"
}

@Composable
internal fun SpeechSettingsSection(
  settings: SpeechSettings,
  hosts: List<TranscriptionHost>,
  onChange: (SpeechSettings) -> Unit,
  modifier: Modifier = Modifier,
) {
  var choosing by remember(settings.enabled) { mutableStateOf(false) }
  val host = settings.selected(hosts)
  val footer = when {
    !settings.enabled -> null
    host == null -> "Selected host unavailable. Choose another host."
    host.availability != Availability.Ready -> host.statusLabel()
    host.id == null -> "Recordings stay on this device."
    else -> "Recordings are sent to ${host.name} for transcription."
  }
  GroupedCard(modifier, header = "Voice", footer = footer) {
    GroupedRow("Dictation", trailing = {
      FastSwitch(settings.enabled, { onChange(settings.copy(enabled = it)) }, Modifier.semantics { contentDescription = "Dictation" })
    })
    if (settings.enabled) {
      GroupedDivider()
      GroupedRow("Transcription host", subtitle = host?.name ?: "Unavailable", onClick = { choosing = true })
    }
  }
  TranscriptionHostSheet(choosing && settings.enabled, settings, hosts, { choosing = false }) {
    onChange(settings.select(it))
    choosing = false
  }
}

@Composable
internal fun TranscriptionHostSheet(
  visible: Boolean,
  settings: SpeechSettings,
  hosts: List<TranscriptionHost>,
  onDismiss: () -> Unit,
  onSelect: (TranscriptionHost) -> Unit,
) {
  FastSheet(visible, onDismiss) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
      Txt("Transcription host", Fast.type.bodyMedium, Fast.colors.foreground, Modifier.padding(bottom = 12.dp))
      GroupedCard(footer = "Only the selected host receives your recording. There is no automatic fallback.") {
        hosts.forEachIndexed { index, host ->
          if (index > 0) GroupedDivider()
          val active = host.id == settings.hostId
          val ready = host.availability == Availability.Ready
          GroupedRow(
            host.name,
            Modifier.semantics(mergeDescendants = true) {
              selected = active
              if (!ready) disabled()
            },
            subtitle = host.statusLabel(),
            trailing = { if (active) Icon(Glyphs.Check, Fast.colors.primaryText, 20.dp) },
            onClick = if (ready) ({ onSelect(host) }) else null,
          )
        }
      }
    }
  }
}
