package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Icon

class NavTab(val label: String, val glyph: Glyph, val onClick: () -> Unit)

@Composable
fun BottomNav(tabs: List<NavTab>, selected: Int, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  val container = colors.headerForeground.copy(alpha = 0.05f).compositeOver(colors.header)
  Row(
    modifier
      .fillMaxWidth()
      .background(container)
      .windowInsetsPadding(WindowInsets.navigationBars)
      .height(theme.size.navBar),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    tabs.forEachIndexed { index, tab ->
      val active = index == selected
      val tint = if (active) colors.secondaryForeground else colors.headerForeground
      Column(
        Modifier.weight(1f).tap(onClick = tab.onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(theme.space.unit),
      ) {
        Box(
          Modifier
            .size(theme.size.navIndicatorWidth, theme.size.navIndicatorHeight)
            .then(if (active) Modifier.background(colors.secondary, CircleShape) else Modifier),
          contentAlignment = Alignment.Center,
        ) {
          Icon(tab.glyph, tint, theme.size.icon)
        }
        Txt(tab.label, theme.type.label.copy(fontWeight = theme.type.medium), tint, maxLines = 1)
      }
    }
  }
}
