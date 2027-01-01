package dev.deepu.fast.app.labs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.R
import dev.deepu.fast.app.design.PressInput
import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.settings.SettingRow
import dev.deepu.fast.app.settings.SettingsGroupCard
import dev.deepu.fast.app.settings.SettingsPage
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastGeometry
import dev.deepu.fast.app.theme.FastPress
import dev.deepu.fast.app.theme.SwitchTrack
import dev.deepu.fast.app.theme.fastClickable
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.projects.AdminMachine

internal enum class HostExperiment(val title: String, val detail: String) {
  ThreadGroups("Thread groups", "Group related threads together by long-pressing any thread."),
  DeleteOldToolCalls("Delete old tool calls", "Permanently delete outdated tool calls from old threads."),
  BackgroundCompaction("Background compaction", "Compact threads in the background to avoid pauses (Codex, Claude, Pi, OpenCode)."),
}

internal data class HostSetting(val checked: Boolean, val onChange: ((Boolean) -> Unit)?)

internal data class LabsHost(val machine: AdminMachine, val settings: Map<HostExperiment, HostSetting>,
  val notice: String? = null, val retry: (() -> Unit)? = null,
)

@Composable
internal fun LabsScreen(hosts: List<LabsHost>, onBack: () -> Unit) {
  val prefs = DevicePreferences.get(LocalContext.current)
  val state by prefs.experiments.state.collectAsStateWithLifecycle()
  val app = LocalContext.current.applicationContext as? FastApp
  val live = if (app != null && hosts.any { it.machine.online && it.settings.isEmpty() }) {
    connectedExperiments(app.core, hosts)
  } else hosts
  LabsContent(live, state, prefs.appearance::updateLabs, prefs.experiments::update, onBack)
}

@Composable
internal fun LabsContent(
  hosts: List<LabsHost>, state: ExperimentalState, update: ((FastLabsState) -> FastLabsState) -> Unit,
  experiments: ((ExperimentalState) -> ExperimentalState) -> Unit, onBack: () -> Unit,
) {
  val inset = Modifier.padding(horizontal = 16.dp).padding(bottom = 20.dp)
  val online = hosts.filter { it.machine.online }
  SettingsPage("Labs", null, onBack) {
    item("fast", "fast") { Box(inset) { FastLabsSection(update) } }
    if (!state.warningDismissed) item("warning", "warning") {
      SettingsGroupCard(inset) {
        SettingRow("Experimental features", subtitle = "These settings may change or disappear.", value = "Dismiss",
          trailing = {}, onClick = { experiments { it.copy(warningDismissed = true) } })
      }
    }
    if (state.earlyAccessUnlocked || state.foldBackgroundUpdates) item("early", "early") {
      SettingsGroupCard(inset, "Early access") {
        val canWrite = online.any { it.machine.settingsWrite }
        LabsSwitch("Fold background updates", state.foldBackgroundUpdates,
          "Collapse earlier agent and PR updates when a newer reply arrives.", enabled = canWrite) { enabled ->
          if (canWrite) experiments { it.copy(foldBackgroundUpdates = enabled) }
        }
        if (!state.foldBackgroundUpdates) {
          SettingDivider()
          Action("Hide again") { experiments { it.copy(earlyAccessUnlocked = false) } }
        }
      }
    }
    if (online.isEmpty()) item("offline", "notice") {
      Txt("Connect a computer to try its experimental features.", Fast.type.footnote, Fast.colors.foregroundMuted, inset.padding(horizontal = 14.dp))
    }
    for (host in online) host.notice?.let { notice ->
      item("notice:${host.machine.owner.env.value}", "notice") {
        SettingsGroupCard(inset) { SettingRow(host.machine.label, subtitle = notice, onClick = host.retry) }
      }
    }
    for (experiment in HostExperiment.entries) {
      val supported = online.filter { experiment in it.settings }
      if (supported.isEmpty()) continue
      item(experiment, "experiment") {
        SettingsGroupCard(inset, experiment.title) {
          if (supported.size > 1) LabsDescription(experiment.detail, Modifier.padding(horizontal = FastGeometry.rowPaddingHorizontal).padding(top = 12.dp))
          supported.forEachIndexed { index, host ->
            if (index > 0) SettingDivider()
            key(host.machine.owner) {
              HostSwitch(host.machine, experiment, host.settings.getValue(experiment), supported.size == 1)
            }
          }
        }
      }
    }
  }
}

@Composable
internal fun FastLabsSection(update: ((FastLabsState) -> FastLabsState) -> Unit) {
  val state = LocalFastLabs.current
  SettingsGroupCard(header = stringResource(R.string.product_name)) {
    LabsSwitch("Inbox", state.inboxEnabled, "Collect requests in one place. They stay available in Chats.") { enabled ->
      update { it.copy(inboxEnabled = enabled) }
    }
    SettingDivider()
    LabsSwitch("Quick compose", state.quickComposeEnabled, "Start with a quick prompt. Turn off to open the full page straight away.") { enabled ->
      update { it.copy(quickComposeEnabled = enabled) }
    }
  }
}

@Composable
private fun LabsDescription(text: String, modifier: Modifier = Modifier) {
  Txt(text, Fast.type.label.copy(lineHeight = 18.sp), Fast.colors.foregroundMuted, modifier)
}

@Composable
private fun LabsSwitch(title: String, checked: Boolean, detail: String?, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
  Row(
    Modifier.fillMaxWidth().heightIn(min = 50.dp)
      .alpha(if (enabled) 1f else Fast.motion.disabledAlpha)
      .then(PressInput)
      .toggleable(checked, interactionSource = null, indication = FastPress.Row, enabled = enabled, role = Role.Switch, onValueChange = onChange)
      .padding(horizontal = FastGeometry.rowPaddingHorizontal, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Txt(title, Fast.type.body, Fast.colors.foreground)
      if (detail != null) LabsDescription(detail)
    }
    SwitchTrack(checked)
  }
}

@Composable
private fun HostSwitch(machine: AdminMachine, experiment: HostExperiment, setting: HostSetting, showDetail: Boolean) {
  val change = setting.onChange?.takeIf { machine.online && machine.settingsWrite }
  var confirming by remember(change != null, setting.checked) { mutableStateOf(false) }
  LabsSwitch(machine.label, setting.checked, experiment.detail.takeIf { showDetail }, enabled = change != null) { enabled ->
    if (enabled && experiment == HostExperiment.DeleteOldToolCalls) confirming = true
    else change?.invoke(enabled)
  }
  if (confirming && change != null) {
    FastSheet(true, { confirming = false }) {
      Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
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
