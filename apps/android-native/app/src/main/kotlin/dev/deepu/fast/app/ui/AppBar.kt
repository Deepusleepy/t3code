package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs

@Composable
fun AppBar(
  title: String,
  subtitle: String?,
  onBack: (() -> Unit)?,
  modifier: Modifier = Modifier,
  subtitleAccent: Boolean = false,
  actions: @Composable RowScope.() -> Unit = {},
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  Box(
    modifier
      .fillMaxWidth()
      .background(colors.header)
      .padding(top = maxOf(statusTop, theme.size.appBarMinTopPad), bottom = theme.size.appBarBottomPad)
  ) {
    Row(
      Modifier.fillMaxWidth().height(theme.size.appBarHeight).padding(end = theme.space.unit),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (onBack != null) {
        IconButton(Glyphs.ArrowLeft, "Back", onClick = onBack, modifier = Modifier.padding(start = theme.space.unit))
      }
      Column(Modifier.weight(1f).padding(start = if (onBack != null) theme.space.unit else theme.space.gutter)) {
        Txt(title, type.title, colors.headerForeground, maxLines = 1)
        if (!subtitle.isNullOrEmpty()) {
          Txt(subtitle, type.label, if (subtitleAccent) colors.primaryText else colors.foregroundMuted, maxLines = 1)
        }
      }
      actions()
    }
  }
}
