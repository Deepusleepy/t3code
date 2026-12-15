package dev.deepu.fast.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.deepu.fast.app.theme.Fast

@Immutable
data class Choice(val key: String, val label: String, val detail: String?, val tone: Color?)

@Composable
fun ChoiceSheet(title: String, choices: List<Choice>, onPick: (Choice) -> Unit, onDismiss: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  BackHandler(onBack = onDismiss)
  Box(Modifier.fillMaxSize().background(colors.scrim).tap(onClick = onDismiss), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .fillMaxWidth()
        .background(colors.card, theme.radius.cardShape)
        .tap {}
        .windowInsetsPadding(WindowInsets.navigationBars)
        .padding(theme.space.cardPad),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit),
    ) {
      Txt(title, type.eyebrow, colors.foregroundMuted, Modifier.padding(bottom = theme.space.unit))
      for (choice in choices) {
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = theme.size.optionMinHeight)
            .tap { onPick(choice) },
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.iconTextGap),
        ) {
          if (choice.tone != null) Dot(choice.tone, theme.size.iconTiny / 2)
          Column(Modifier.weight(1f)) {
            Txt(choice.label, type.bodyMedium, colors.foreground, maxLines = 1)
            if (choice.detail != null) Txt(choice.detail, type.footnote, colors.foregroundMuted, maxLines = 1)
          }
        }
      }
    }
  }
}
