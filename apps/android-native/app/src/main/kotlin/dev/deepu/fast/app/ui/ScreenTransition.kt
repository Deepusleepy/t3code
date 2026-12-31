package dev.deepu.fast.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection

@Composable
fun ScreenTransition(
  screenKey: Any,
  popping: Boolean,
  modifier: Modifier = Modifier,
  animate: Boolean = true,
  content: @Composable () -> Unit,
) {
  val layoutDirection = LocalLayoutDirection.current
  val progress = remember(screenKey) { if (animate) Animatable(0f) else null }
  if (progress != null) LaunchedEffect(progress) { progress.animateTo(1f, tween(200)) }
  Box(if (progress == null) modifier else modifier.graphicsLayer {
    val remaining = 1f - progress.value
    val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    translationX = direction * size.width * remaining * if (popping) -0.08f else 0.18f
    alpha = 1f - remaining * 0.35f
  }) { content() }
}
