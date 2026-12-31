package dev.deepu.fast.app.ui

import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.currentCompositionLocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import kotlinx.coroutines.launch

private class SheetHost(val view: View) {
  val entries = mutableStateListOf<@Composable (Boolean) -> Unit>()
}

private val LocalSheetHost = compositionLocalOf<SheetHost?> { null }

@Composable
fun FastSheetHost(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
  val view = LocalView.current
  val host = remember(view) { SheetHost(view) }
  val hidden = Modifier.clearAndSetSemantics { hideFromAccessibility() }
  CompositionLocalProvider(LocalSheetHost provides host) {
    Box(modifier.fillMaxSize()) {
      Box(if (host.entries.isEmpty()) Modifier else hidden) { content() }
      host.entries.forEachIndexed { index, entry ->
        key(entry) {
          val top = index == host.entries.lastIndex
          Box(if (top) Modifier else hidden) { entry(top) }
        }
      }
    }
  }
}

@Composable
private fun SheetWindow(visible: Boolean, dismiss: () -> Unit, content: @Composable (Boolean) -> Unit) {
  val host = LocalSheetHost.current
  if (host == null || host.view !== LocalView.current) {
    Dialog(
      onDismissRequest = { if (visible) dismiss() },
      properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
      val window = (LocalView.current.parent as DialogWindowProvider).window
      SideEffect { window.setDimAmount(0f) }
      CompositionLocalProvider(LocalGlassBackdrop provides null) { content(false) }
    }
    return
  }
  val locals = currentCompositionLocalContext
  val render by rememberUpdatedState<@Composable (Boolean) -> Unit> { top ->
    val source = LocalGlassBackdrop.current
    CompositionLocalProvider(locals) {
      CompositionLocalProvider(LocalGlassBackdrop provides source) {
        BackHandler(enabled = top) { if (visible) dismiss() }
        content(top)
      }
    }
  }
  DisposableEffect(host) {
    val entry: @Composable (Boolean) -> Unit = { render(it) }
    host.entries.add(entry)
    onDispose { host.entries.remove(entry) }
  }
}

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
  val dismissSheet by rememberUpdatedState(onDismissRequest)
  val scope = rememberCoroutineScope()
  var completedDrags by remember { mutableIntStateOf(0) }
  LaunchedEffect(visible, completedDrags) {
    mounted = true
    offset.snapTo((offset.value + drag).coerceIn(0f, 1f))
    drag = 0f
    offset.animateTo(if (visible) 0f else 1f, tween(if (visible) 220 else 160))
    if (!visible) mounted = false
  }
  SheetWindow(visible, onDismissRequest) { active ->
    val focus = remember { FocusRequester() }
    LaunchedEffect(active) { if (active) focus.requestFocus() }
    val colors = Fast.colors
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Box(
      Modifier.fillMaxSize().semantics { if (active) dialog() }
        .focusProperties { onExit = { if (active) cancelFocusChange() } }.focusGroup(),
      contentAlignment = Alignment.BottomCenter,
    ) {
      Spacer(
        Modifier.fillMaxSize().graphicsLayer { alpha = 1f - offset.value - drag }
          .background(colors.scrim).clearAndSetSemantics {}
          .clickable(interactionSource = null, indication = null, enabled = visible, onClick = onDismissRequest),
      )
      Column(
        modifier.statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth()
          .graphicsLayer { translationY = (offset.value + drag) * size.height }
          .clip(shape).glassSurface(GlassStyle.Panel, 28.dp, colors.sheet, sheet = true)
          .focusRequester(focus).focusable(active)
          .semantics {
            isTraversalGroup = true
            if (visible) dismiss {
              dismissSheet()
              true
            }
          }
          .pointerInput(visible) {
            if (!visible) return@pointerInput
            val tracker = VelocityTracker()
            val fling = 900.dp.toPx()
            detectDragGestures(
              orientationLock = Orientation.Vertical,
              onDragStart = { down, _, _ ->
                scope.launch { offset.stop() }
                tracker.resetTracking()
                tracker.addPointerInputChange(down)
              },
              onDragCancel = { completedDrags++ },
              onDragEnd = { up ->
                tracker.addPointerInputChange(up)
                val velocity = tracker.calculateVelocity().y
                completedDrags++
                if (velocity > fling || (velocity > -fling && drag > 0.35f)) dismissSheet()
              },
            ) { change, delta ->
              tracker.addPointerInputChange(change)
              drag = (drag + delta.y / size.height).coerceIn(-offset.value, 1f - offset.value)
            }
          }
          .imePadding().navigationBarsPadding(),
      ) {
        Spacer(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp).size(36.dp, 4.dp).background(colors.iconMuted, CircleShape))
        content()
      }
    }
  }
}
