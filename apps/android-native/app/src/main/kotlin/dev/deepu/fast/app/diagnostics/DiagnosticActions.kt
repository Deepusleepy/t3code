package dev.deepu.fast.app.diagnostics

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.settings.SettingRow
import dev.deepu.fast.app.settings.SettingsCard
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DiagnosticActions(core: T3Core) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val activity = LocalActivity.current as? ComponentActivity
  val crash = remember(context) { runCatching { CrashFile(context) }.getOrNull() }
  var saved by remember(crash) { mutableStateOf<CrashReport?>(null) }
  LaunchedEffect(crash) { saved = withContext(Dispatchers.IO) { runCatching { crash?.report() }.getOrNull() } }
  SettingsCard(
    Modifier.padding(horizontal = Fast.space.gutter),
    header = "Help",
    footer = "Includes versions, device details, connection states, error codes and startup times. No messages, addresses or sign-in details. You choose where to share it.",
  ) {
    SettingRow("Copy diagnostics", onClick = { copyToClipboard(context, DiagnosticExport.summary(context, core), sensitive = true) })
    SettingDivider()
    SettingRow("Report a bug", subtitle = "Share a redacted report", onClick = {
      scope.launch { shareText(context, DiagnosticExport.summary(context, core), "terce-diagnostics.txt") }
    })
    val report = saved
    if (report != null && activity != null && crash != null) {
      SettingDivider()
      SettingRow("Saved crash report", onClick = {
        val appearance = DevicePreferences.get(context).appearance.state.value
        LocalDiagnostics.prompt(activity, crash, report.copy(trace = DiagnosticExport.summary(context, core) + report.trace), appearance) {
          saved = null
        }
      })
    }
  }
}
