package dev.deepu.fast.app.ui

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
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs

@Composable
internal fun appBarTop() = maxOf(WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), Fast.theme.size.appBarMinTopPad)

@Composable
fun AppBar(
  title: String,
  subtitle: String?,
  onBack: (() -> Unit)?,
  modifier: Modifier = Modifier,
  subtitleAccent: Boolean = false,
  onTitle: (() -> Unit)? = null,
  actions: @Composable RowScope.() -> Unit = {},
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Row(
    modifier
      .fillMaxWidth()
      .padding(top = appBarTop(), bottom = theme.size.appBarBottomPad, end = theme.space.unit)
      .height(theme.size.appBarHeight),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (onBack != null) {
      IconButton(Glyphs.ArrowLeft, "Back", onClick = onBack, modifier = Modifier.padding(start = theme.space.unit))
    }
    Column(
      Modifier.weight(1f).padding(start = if (onBack != null) theme.space.unit else theme.space.gutter, end = if (onTitle != null) theme.space.unit else 0.dp),
      horizontalAlignment = if (onTitle == null) Alignment.Start else Alignment.CenterHorizontally,
    ) {
      Txt(title, type.title, colors.headerForeground, if (onTitle == null) Modifier else Modifier.tap(onClick = onTitle), maxLines = 1)
      if (!subtitle.isNullOrEmpty()) {
        Txt(subtitle, type.label, if (subtitleAccent) colors.primaryText else colors.foregroundMuted, maxLines = 1)
      }
    }
    actions()
  }
}
