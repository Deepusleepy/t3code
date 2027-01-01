package dev.deepu.fast.app.labs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastGeometry
import dev.deepu.fast.app.theme.FastPress
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.PreferenceSwitch
import dev.deepu.fast.app.theme.fastClickable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.projects.AdminMachine

internal enum class HostExperiment(val title: String, val detail: String) {
  ThreadGroups("Thread groups", "Long-press a thread to group related threads."),
  DeleteOldToolCalls("Delete old tool calls", "Permanently delete outdated tool calls from old threads."),
  BackgroundCompaction("Background compaction", "Compact threads in the background on supported providers."),
}

internal data class HostSetting(val checked: Boolean, val onChange: ((Boolean) -> Unit)?)

internal data class LabsHost(val machine: AdminMachine, val settings: Map<HostExperiment, HostSetting>)

@Composable
internal fun LabsScreen(hosts: List<LabsHost>, onBack: () -> Unit) {
  BackHandler(onBack = onBack)
  val prefs = DevicePreferences.get(LocalContext.current)
  Column(Modifier.fillMaxSize().background(Fast.colors.groupedBackground).statusBarsPadding().navigationBarsPadding()) {
    Box(
      Modifier.fillMaxWidth().padding(horizontal = FastGeometry.rootInset).heightIn(min = FastGeometry.headerHeight),
      contentAlignment = Alignment.Center,
    ) {
      Box(
        Modifier.align(Alignment.CenterStart).size(Fast.size.touch)
          .fastClickable(FastPress.Circle, onClick = onBack)
          .semantics { contentDescription = "Back" }
          .padding((Fast.size.touch - FastGeometry.toolbarCircle) / 2)
          .background(Fast.colors.control, CircleShape),
        contentAlignment = Alignment.Center,
      ) { Icon(Glyphs.ArrowLeft, Fast.colors.foreground, Fast.size.icon) }
      Txt("Labs", Fast.type.secondaryHeader, Fast.colors.foreground, Modifier.semantics { heading() })
    }
    Column(
      Modifier.verticalScroll(rememberScrollState()).padding(horizontal = FastGeometry.rootInset).padding(top = 8.dp, bottom = 50.dp),
      verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
      FastLabsSection(prefs.appearance::updateLabs)
      ExperimentalSections(prefs.experiments, hosts.any { it.machine.online && it.machine.settingsWrite })
      HostSections(hosts)
    }
  }
}

@Composable
internal fun FastLabsSection(update: ((FastLabsState) -> FastLabsState) -> Unit) {
  val state = LocalFastLabs.current
  Section("Fast") {
    PreferenceSwitch("Inbox", state.inboxEnabled, "See requests together or in Chats.") { enabled ->
      update { it.copy(inboxEnabled = enabled) }
    }
    Divider()
    PreferenceSwitch("Quick compose", state.quickComposeEnabled, "Start with a quick prompt.") { enabled ->
      update { it.copy(quickComposeEnabled = enabled) }
    }
  }
}

@Composable
private fun ExperimentalSections(prefs: ExperimentalPrefs, canWrite: Boolean) {
  val state by prefs.state.collectAsStateWithLifecycle()
  if (!state.warningDismissed) {
    Row(
      Modifier.fillMaxWidth().clip(Fast.radius.cardShape).background(Fast.colors.card)
        .fastClickable(FastPress.Row) { prefs.update { it.copy(warningDismissed = true) } }
        .padding(horizontal = FastGeometry.rowPaddingHorizontal, vertical = FastGeometry.rowPaddingVertical),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Txt("Experimental features", Fast.type.body, Fast.colors.foreground)
        Txt("These settings may change or disappear.", Fast.type.label, Fast.colors.foregroundMuted)
      }
      Txt("Dismiss", Fast.type.footnote, Fast.colors.primaryText)
    }
  }
  if (state.earlyAccessUnlocked || state.foldBackgroundUpdates) {
    Section("Early access", "Collapse earlier agent and PR updates when a newer reply arrives.") {
      PreferenceSwitch("Fold background updates", state.foldBackgroundUpdates, enabled = canWrite) { enabled ->
        if (canWrite) prefs.update { it.copy(foldBackgroundUpdates = enabled) }
      }
      if (!state.foldBackgroundUpdates) {
        Divider()
        Action("Hide again") { prefs.update { it.copy(earlyAccessUnlocked = false) } }
      }
    }
  }
}

@Composable
internal fun HostSections(hosts: List<LabsHost>) {
  val online = hosts.filter { it.machine.online }
  if (online.isEmpty()) {
    Txt("Connect a computer to try its experimental features.", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(horizontal = 14.dp))
    return
  }
  for (experiment in HostExperiment.entries) {
    val supported = online.filter { experiment in it.settings }
    if (supported.isEmpty()) continue
    key(experiment) {
      Section(experiment.title, experiment.detail) {
        supported.forEachIndexed { index, host ->
          if (index > 0) Divider()
          key(host.machine.owner) {
            HostSwitch(host.machine, experiment, host.settings.getValue(experiment))
          }
        }
      }
    }
  }
}

@Composable
private fun HostSwitch(machine: AdminMachine, experiment: HostExperiment, setting: HostSetting) {
  val change = setting.onChange?.takeIf { machine.online && machine.settingsWrite }
  var confirming by remember(change != null, setting.checked) { mutableStateOf(false) }
  PreferenceSwitch(machine.label, setting.checked, enabled = change != null) { enabled ->
    if (enabled && experiment == HostExperiment.DeleteOldToolCalls) confirming = true
    else change?.invoke(enabled)
  }
  if (confirming && change != null) {
    Dialog(onDismissRequest = { confirming = false }) {
      Column(Modifier.clip(Fast.radius.cardShape).background(Fast.colors.card).verticalScroll(rememberScrollState()).padding(16.dp)) {
        Txt("Delete old tool calls on ${machine.label}?", Fast.type.secondaryHeader, Fast.colors.foreground)
        Txt("This permanently removes old tool calls. You can’t undo it.", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(vertical = 12.dp))
        Action("Cancel") { confirming = false }
        Action("Enable deletion", destructive = true) {
          confirming = false
          change(true)
        }
      }
    }
  }
}

@Composable
private fun Section(title: String, detail: String? = null, content: @Composable () -> Unit) {
  Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
    val inset = Modifier.padding(horizontal = FastGeometry.rowPaddingHorizontal)
    Txt(title, Fast.type.section, Fast.colors.foregroundMuted, inset.semantics { heading() })
    Column(Modifier.fillMaxWidth().clip(Fast.radius.cardShape).background(Fast.colors.card)) { content() }
    if (detail != null) Txt(detail, Fast.type.label, Fast.colors.foregroundMuted, inset)
  }
}

@Composable
private fun Action(label: String, destructive: Boolean = false, onClick: () -> Unit) {
  Box(
    Modifier.fillMaxWidth().heightIn(min = 50.dp)
      .fastClickable(FastPress.Row, onClick = onClick)
      .padding(horizontal = FastGeometry.rowPaddingHorizontal, vertical = FastGeometry.rowPaddingVertical),
    contentAlignment = Alignment.CenterStart,
  ) {
    Txt(label, Fast.type.body, if (destructive) Fast.colors.dangerForeground else Fast.colors.primaryText)
  }
}

@Composable
private fun Divider() {
  Spacer(Modifier.padding(start = FastGeometry.rowPaddingHorizontal).fillMaxWidth().height(0.65.dp).background(Fast.colors.border))
}
