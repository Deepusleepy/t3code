package dev.deepu.fast.app.diagnostics

import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.settings.SettingRow
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.settings.SettingsCard
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.launch

@Composable
internal fun DiagnosticActions(core: T3Core) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  SettingsCard(
    Modifier.padding(horizontal = Fast.space.gutter),
    header = "Help",
    footer = "Includes versions, device details, connection states, error codes and startup times. No messages, addresses or sign-in details. You choose where to share it.",
  ) {
    SettingRow("Copy diagnostics", onClick = { copyToClipboard(context, DiagnosticExport.summary(core), sensitive = true) })
    SettingDivider()
    SettingRow("Report a bug", subtitle = "Share a redacted report", onClick = {
      scope.launch { shareText(context, DiagnosticExport.summary(core), "fast-diagnostics.txt") }
    })
  }
}
