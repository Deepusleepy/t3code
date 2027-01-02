package dev.deepu.fast.app.unsupported

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.settings.SettingsHeader
import dev.deepu.fast.app.settings.settingsCanvas
import dev.deepu.fast.app.ui.EmptyState

@Composable
@NonRestartableComposable
fun UnsupportedScreen(title: String, onBack: () -> Unit) {
  val theme = Fast.theme
  Column(Modifier.fillMaxSize().background(settingsCanvas)) {
    SettingsHeader(title = title, subtitle = null, onBack = onBack)
    Box(
      Modifier
        .weight(1f)
        .fillMaxWidth()
        .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
      EmptyState("Not in this app yet", "$title is not in this app yet. Use T3 Code on the host.", Modifier.align(Alignment.Center))
    }
  }
}
