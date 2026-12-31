package dev.deepu.fast.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

private class MenuPosition : PopupPositionProvider {
  var pivot by mutableStateOf(TransformOrigin.Center)

  override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
    val width = popupContentSize.width
    val height = popupContentSize.height
    val left = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - width
    val above = windowSize.height - anchorBounds.bottom < height && anchorBounds.top > windowSize.height - anchorBounds.bottom
    val x = left.coerceIn(0, (windowSize.width - width).coerceAtLeast(0))
    val y = if (above) anchorBounds.top - height else anchorBounds.bottom
    pivot = TransformOrigin(((anchorBounds.center.x - x).toFloat() / width.coerceAtLeast(1)).coerceIn(0f, 1f), if (above) 1f else 0f)
    return IntOffset(x, y.coerceIn(0, (windowSize.height - height).coerceAtLeast(0)))
  }
}

@Composable
fun FastMenu(
  expanded: Boolean,
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  if (!expanded) return
  val position = remember { MenuPosition() }
  Popup(position, onDismissRequest, PopupProperties(focusable = true)) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(160)) }
    val shape = Fast.radius.cardShape
    Column(
      modifier.padding(8.dp).graphicsLayer {
        alpha = progress.value
        scaleX = 0.92f + 0.08f * progress.value
        scaleY = scaleX
        transformOrigin = position.pivot
      }.shadow(6.dp, shape).background(Fast.colors.sheet).border(1.dp, Fast.colors.border, shape)
        .widthIn(min = 192.dp, max = 320.dp).width(IntrinsicSize.Max)
        .verticalScroll(rememberScrollState()).padding(4.dp),
      content = content,
    )
  }
}

@Composable
fun FastMenuItem(
  label: String,
  selected: Boolean = false,
  enabled: Boolean = true,
  leading: (@Composable () -> Unit)? = null,
  onClick: () -> Unit,
) {
  val colors = Fast.colors
  val tint = if (selected) colors.primaryText else colors.foreground
  Pressable(
    onClick,
    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(Fast.radius.fieldShape)
      .background(if (selected) colors.primary.copy(alpha = 0.14f) else Color.Transparent)
      .semantics { this.selected = selected },
    enabled,
  ) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
      leading?.invoke()
      Txt(label, Fast.type.footnoteMedium, tint, Modifier.weight(1f))
      if (selected) Icon(Glyphs.Check, tint, 16.dp)
    }
  }
}
