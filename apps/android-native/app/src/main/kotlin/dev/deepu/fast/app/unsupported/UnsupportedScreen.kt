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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.EmptyState

@Composable
fun UnsupportedScreen(title: String, onBack: () -> Unit) {
  val theme = Fast.theme
  Column(Modifier.fillMaxSize().background(theme.colors.header)) {
    AppBar(title = title, subtitle = null, onBack = onBack)
    Box(
      Modifier
        .weight(1f)
        .fillMaxWidth()
        .background(theme.colors.screen)
        .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
      EmptyState("Not in this app yet", "$title is not built into the app yet. Use T3 Code on the host for now.", Modifier.align(Alignment.Center))
    }
  }
}
