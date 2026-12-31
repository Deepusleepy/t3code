package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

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
      .background(colors.header)
      .padding(top = appBarTop(), bottom = theme.size.appBarBottomPad, end = theme.space.unit)
      .heightIn(min = theme.size.appBarHeight),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (onBack != null) {
      IconButton(Glyphs.ArrowLeft, "Back", onClick = onBack, modifier = Modifier.padding(start = theme.space.unit))
    }
    Column(
      Modifier.weight(1f)
        .padding(start = if (onBack != null) theme.space.unit else theme.space.gutter, end = if (onTitle != null) theme.space.unit else 0.dp),
      horizontalAlignment = if (onTitle == null) Alignment.Start else Alignment.CenterHorizontally,
    ) {
      Row(if (onTitle != null) Modifier.tap(onClick = onTitle) else Modifier, verticalAlignment = Alignment.CenterVertically) {
        Txt(title, type.titleBold, colors.headerForeground, Modifier.weight(1f, fill = false), maxLines = 1)
        if (onTitle != null) Icon(Glyphs.ChevronDown, colors.iconMuted, theme.size.iconSmall, Modifier.padding(start = theme.space.unit))
      }
      if (!subtitle.isNullOrEmpty()) {
        Txt(subtitle, type.label, if (subtitleAccent) colors.primaryText else colors.foregroundMuted, maxLines = 1)
      }
    }
    actions()
  }
}
