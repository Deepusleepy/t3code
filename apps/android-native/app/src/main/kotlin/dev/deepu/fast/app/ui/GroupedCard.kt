package dev.deepu.fast.app.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

@Composable
fun GroupedCard(
  modifier: Modifier = Modifier,
  header: String? = null,
  footer: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  val colors = Fast.colors
  Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (header != null) Txt(header, Fast.type.footnoteMedium, colors.foregroundMuted, Modifier.padding(horizontal = 16.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.card), content = content)
    if (footer != null) Txt(footer, Fast.type.caption, colors.foregroundMuted, Modifier.padding(horizontal = 16.dp))
  }
}

@Composable
fun GroupedDivider() {
  Spacer(Modifier.padding(start = 16.dp).fillMaxWidth().height(with(LocalDensity.current) { 1f.toDp() }).background(Fast.colors.separator))
}

@Composable
fun GroupedRow(
  title: String,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  value: String? = null,
  leading: (@Composable () -> Unit)? = null,
  trailing: (@Composable () -> Unit)? = null,
  onClick: (() -> Unit)? = null,
) {
  val colors = Fast.colors
  Row(
    modifier.fillMaxWidth().heightIn(min = 56.dp)
      .then(if (onClick == null) Modifier else Modifier.tap(onClick = onClick))
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (leading != null) Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { leading() }
    Column(Modifier.weight(1f)) {
      Txt(title, Fast.type.bodyMedium, colors.foreground)
      if (subtitle != null) Txt(subtitle, Fast.type.label, colors.foregroundMuted, maxLines = 2)
    }
    if (value != null) Txt(value, Fast.type.footnote, colors.foregroundMuted, maxLines = 1)
    if (trailing != null) trailing()
    else if (onClick != null) Icon(Glyphs.ChevronRight, colors.iconMuted, 16.dp)
  }
}

@Composable
fun FastSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
  val colors = Fast.colors
  val layoutDirection = LocalLayoutDirection.current
  val fraction = animateFloatAsState(if (checked) 1f else 0f, tween(180), label = "Switch")
  val disabledAlpha = Fast.motion.disabledAlpha
  val presses = remember { MutableInteractionSource() }
  Box(
    modifier.size(52.dp, 48.dp)
      .graphicsLayer { alpha = if (enabled) 1f else disabledAlpha }
      .toggleable(checked, interactionSource = presses, indication = null, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(52.dp, 30.dp).clip(CircleShape).indication(presses, FastPress).drawBehind {
        drawRect(lerp(colors.iconMuted, colors.primary, fraction.value))
      }.padding(3.dp),
    ) {
      Spacer(Modifier.size(24.dp).graphicsLayer {
        translationX = 22.dp.toPx() * fraction.value * if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
      }.clip(CircleShape).drawBehind { drawRect(lerp(colors.card, colors.primaryForeground, fraction.value)) })
    }
  }
}
