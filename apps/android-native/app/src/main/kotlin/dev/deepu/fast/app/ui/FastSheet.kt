package dev.deepu.fast.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.deepu.fast.app.theme.Fast

@Composable
fun FastSheet(
  visible: Boolean,
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  var mounted by remember { mutableStateOf(false) }
  if (!visible && !mounted) return
  val offset = remember { Animatable(1f) }
  var drag by remember { mutableFloatStateOf(0f) }
  var height by remember { mutableFloatStateOf(1f) }
  var dragging by remember { mutableStateOf(false) }
  LaunchedEffect(visible, dragging) {
    if (dragging && visible) return@LaunchedEffect
    mounted = true
    offset.snapTo((offset.value + drag).coerceIn(0f, 1f))
    drag = 0f
    offset.animateTo(if (visible) 0f else 1f, tween(if (visible) 220 else 160))
    if (!visible) mounted = false
  }
  Dialog(
    onDismissRequest,
    properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
  ) {
    val window = (LocalView.current.parent as DialogWindowProvider).window
    SideEffect { window.setDimAmount(0f) }
    val colors = Fast.colors
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val fling = with(LocalDensity.current) { 900.dp.toPx() }
    val dragState = rememberDraggableState { delta ->
      drag = (drag + delta / height).coerceIn(-offset.value, 1f - offset.value)
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
      Spacer(
        Modifier.fillMaxSize().graphicsLayer { alpha = 1f - offset.value - drag }
          .background(colors.scrim).clearAndSetSemantics {}
          .clickable(interactionSource = null, indication = null, enabled = visible, onClick = onDismissRequest),
      )
      Column(
        modifier.statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth()
          .onSizeChanged { height = it.height.coerceAtLeast(1).toFloat() }
          .graphicsLayer { translationY = (offset.value + drag) * size.height }
          .clip(shape).background(colors.sheet).border(1.dp, colors.border, shape)
          .semantics {
            dismiss {
              onDismissRequest()
              true
            }
          }
          .draggable(
            state = dragState,
            orientation = Orientation.Vertical,
            enabled = visible,
            onDragStarted = { dragging = true },
            onDragStopped = { velocity ->
              dragging = false
              if (velocity > fling || (velocity > -fling && drag + offset.value > 0.35f)) onDismissRequest()
            },
          )
          .imePadding().navigationBarsPadding(),
      ) {
        Spacer(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp).size(36.dp, 4.dp).background(colors.iconMuted, CircleShape))
        content()
      }
    }
  }
}
