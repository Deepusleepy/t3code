package dev.deepu.fast.app.ui

import android.animation.ValueAnimator
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.window.SecureFlagPolicy
import android.view.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import dev.deepu.fast.app.design.FastMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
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
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class SheetHost(val view: View) {
  val entries = mutableStateListOf<@Composable (Boolean) -> Unit>()
  var secureSheets = 0
  var inheritedSecure = false
}

private val LocalSheetHost = compositionLocalOf<SheetHost?> { null }

@Composable
internal fun anySheetOpen(): () -> Boolean {
  val host = LocalSheetHost.current
  return remember(host) { { host?.entries?.isNotEmpty() == true } }
}

@Composable
fun FastSheetHost(modifier: Modifier = Modifier, content: @Composable (Boolean) -> Unit) {
  val view = LocalView.current
  val host = remember(view) { SheetHost(view) }
  val hidden = Modifier.clearAndSetSemantics { hideFromAccessibility() }
  CompositionLocalProvider(LocalSheetHost provides host) {
    Box(modifier.fillMaxSize()) {
      Box(if (host.entries.isEmpty()) Modifier else hidden) { content(host.entries.isNotEmpty()) }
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
internal fun HostedOverlay(visible: Boolean, dismiss: () -> Unit, secure: Boolean = false, content: @Composable (Boolean) -> Unit) {
  val host = LocalSheetHost.current
  if (host == null || host.view !== LocalView.current) {
    SheetWindow(visible, dismiss, secure, content)
    return
  }
  val locals = currentCompositionLocalContext
  val render by rememberUpdatedState<@Composable (Boolean) -> Unit> { top ->
    val source = LocalGlassBackdrop.current
    CompositionLocalProvider(locals) {
      CompositionLocalProvider(LocalGlassBackdrop provides source) {
        val window = sheetWindow()
        val inheritedSecure = window != null && window.attributes.flags and FLAG_SECURE != 0
        if (secure && window == null || !secure && inheritedSecure) {
          SheetWindow(visible, dismiss, true, content)
        } else {
          if (secure && window != null) SecureWindow(host, window)
          BackHandler(enabled = top && visible, onBack = dismiss)
          content(top)
        }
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
private fun sheetWindow() = (LocalView.current.parent as? DialogWindowProvider)?.window ?: LocalActivity.current?.window

@Composable
private fun SecureWindow(host: SheetHost, window: Window) {
  DisposableEffect(host, window) {
    if (host.secureSheets++ == 0) {
      host.inheritedSecure = window.attributes.flags and FLAG_SECURE != 0
      window.addFlags(FLAG_SECURE)
    }
    onDispose {
      if (--host.secureSheets == 0 && !host.inheritedSecure) window.clearFlags(FLAG_SECURE)
    }
  }
}

@Composable
private fun SheetWindow(visible: Boolean, dismiss: () -> Unit, secure: Boolean, content: @Composable (Boolean) -> Unit) {
  Dialog(
    onDismissRequest = { if (visible) dismiss() },
    properties = DialogProperties(
      usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
      securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
    ),
  ) {
    val window = sheetWindow()
    SideEffect { window?.setDimAmount(0f) }
    CompositionLocalProvider(LocalGlassBackdrop provides null) { content(true) }
  }
}

private class SheetMotion(
  private val scope: CoroutineScope,
  private val fling: Float,
  private val dismiss: () -> Unit,
) : NestedScrollConnection {
  val offset = Animatable(1f)
  var drag by mutableFloatStateOf(0f)
  var completedDrags by mutableIntStateOf(0)
  var height = 0
  var pointerDown = false
  var initialVelocity = 0f

  fun move(delta: Float): Float {
    if (height == 0) return 0f
    val previous = drag
    val position = offset.value
    drag = (previous + delta / height).coerceIn(-position, 1f - position)
    if (previous == 0f && drag != 0f && offset.isRunning) scope.launch { offset.stop() }
    return (drag - previous) * height
  }

  fun settle() {
    completedDrags++
  }

  fun release(velocity: Float) {
    initialVelocity = if (height > 0) velocity / height else 0f
    settle()
    if (velocity > fling || (velocity > -fling && offset.value + drag > 0.35f)) dismiss()
  }

  override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
    if (pointerDown && source == NestedScrollSource.UserInput && available.y < 0f && drag != 0f) {
      Offset(0f, move(available.y))
    } else Offset.Zero

  override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
    if (pointerDown && source == NestedScrollSource.UserInput && available.y > 0f) {
      Offset(0f, move(available.y))
    } else Offset.Zero

  override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
    if (drag == 0f) return Velocity.Zero
    release(available.y)
    return Velocity(0f, available.y)
  }
}

@Composable
internal fun rememberQuickSheet(content: @Composable ColumnScope.(() -> Unit) -> Unit): () -> Unit {
  val host = LocalSheetHost.current
  val locals by rememberUpdatedState(currentCompositionLocalContext)
  val body by rememberUpdatedState(content)
  var visible by remember(host) { mutableStateOf(false) }
  val dismiss = { visible = false }
  if (host == null || host.view !== LocalView.current) {
    FastSheet(visible, dismiss, radius = 24.dp) { body(dismiss) }
    return { visible = true }
  }
  val entry = remember(host) {
    lateinit var render: @Composable (Boolean) -> Unit
    render = { active ->
      val backdrop = LocalGlassBackdrop.current
      CompositionLocalProvider(locals) {
        CompositionLocalProvider(LocalGlassBackdrop provides backdrop) {
          BackHandler(enabled = active && visible, onBack = dismiss)
          SheetSurface(visible, dismiss, Modifier, false, 24.dp, active, { host.entries.remove(render) }) {
            body(dismiss)
          }
        }
      }
    }
    render
  }
  DisposableEffect(host) { onDispose { host.entries.remove(entry) } }
  return {
    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
      visible = true
      if (entry !in host.entries) host.entries.add(entry)
    }
  }
}

@Composable
fun FastSheet(
  visible: Boolean,
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  secure: Boolean = false,
  radius: androidx.compose.ui.unit.Dp = 28.dp,
  content: @Composable ColumnScope.() -> Unit,
) {
  SheetSurface(visible, onDismissRequest, modifier, secure, radius, null, content = content)
}

@Composable
private fun SheetSurface(
  visible: Boolean, onDismissRequest: () -> Unit, modifier: Modifier, secure: Boolean,
  radius: androidx.compose.ui.unit.Dp, hosted: Boolean?, onHidden: () -> Unit = {}, content: @Composable ColumnScope.() -> Unit,
) {
  var mounted by remember { mutableStateOf(false) }
  if (!visible && !mounted) return
  val dismissSheet by rememberUpdatedState(onDismissRequest)
  val scope = rememberCoroutineScope()
  val fling = with(LocalDensity.current) { 900.dp.toPx() }
  val motion = remember(scope, fling) { SheetMotion(scope, fling) { dismissSheet() } }
  val offset = motion.offset
  LaunchedEffect(visible, motion, motion.completedDrags) {
    mounted = true
    val target = if (visible) 0f else 1f
    if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f || !ValueAnimator.areAnimatorsEnabled()) {
      motion.drag = 0f
      offset.snapTo(target)
    } else {
      val velocity = if (motion.drag != 0f) motion.initialVelocity else offset.velocity
      motion.initialVelocity = 0f
      offset.snapTo((offset.value + motion.drag).coerceIn(0f, 1f))
      motion.drag = 0f
      offset.animateTo(target, FastMotion.spec(FastMotion.NAV, exiting = !visible), initialVelocity = velocity)
    }
    if (!visible) {
      mounted = false
      onHidden()
    }
  }
  val surface: @Composable (Boolean) -> Unit = { active ->
    val focus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    LaunchedEffect(active) { if (active && input.inputMode == InputMode.Keyboard) focus.requestFocus() }
    val colors = Fast.colors
    val shape = PanelShape(radius, sheet = true)
    Box(
      Modifier.fillMaxSize().semantics { if (active) dialog() }
        .onPreviewKeyEvent {
          val event = it.nativeKeyEvent
          if (active && visible && event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 && !event.isCanceled && event.hasNoModifiers()) {
            dismissSheet()
            true
          } else false
        }
        .focusProperties { onExit = { if (active) cancelFocusChange() } }.focusGroup(),
      contentAlignment = Alignment.BottomCenter,
    ) {
      Spacer(
        Modifier.fillMaxSize().graphicsLayer { alpha = (1f - offset.value - motion.drag).coerceIn(0f, 1f) }
          .background(colors.scrim).clearAndSetSemantics {}
          .clickable(interactionSource = null, indication = null, enabled = visible, onClick = onDismissRequest),
      )
      Column(
        modifier.statusBarsPadding().imePadding().widthIn(max = 640.dp).fillMaxWidth()
          .onSizeChanged { motion.height = it.height }
          .graphicsLayer { translationY = (offset.value + motion.drag).coerceIn(0f, 1f) * size.height }
          .glassSurface(GlassStyle.Panel, radius, colors.sheet, sheet = true).clip(shape)
          .focusRequester(focus).focusable(active)
          .semantics {
            isTraversalGroup = true
            if (visible) dismiss {
              dismissSheet()
              true
            }
          }
          .pointerInput(motion) {
            try {
              awaitPointerEventScope {
                var dragged = false
                while (true) {
                  motion.pointerDown = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
                  val changes = awaitPointerEvent(PointerEventPass.Final).changes
                  if (!motion.pointerDown && !dragged && motion.drag > 0f) motion.settle()
                  if (!motion.pointerDown) dragged = false
                  else if (changes.any { it.isConsumed && it.position != it.previousPosition }) dragged = true
                }
              }
            } finally {
              motion.pointerDown = false
            }
          }
          .then(if (visible) Modifier.nestedScroll(motion) else Modifier)
          .scrollable(rememberScrollableState { 0f }, Orientation.Vertical, enabled = visible)
          .navigationBarsPadding(),
      ) {
        Box(
          Modifier.fillMaxWidth().pointerInput(motion, visible) {
            if (!visible) return@pointerInput
            val tracker = VelocityTracker()
            detectDragGestures(
              orientationLock = Orientation.Vertical,
              onDragStart = { down, _, _ ->
                tracker.resetTracking()
                tracker.addPointerInputChange(down)
              },
              onDragEnd = { up ->
                tracker.addPointerInputChange(up)
                motion.release(tracker.calculateVelocity().y)
              },
              onDragCancel = motion::settle,
            ) { change, delta ->
              tracker.addPointerInputChange(change)
              motion.move(delta.y)
            }
          }.padding(vertical = 12.dp),
          contentAlignment = Alignment.Center,
        ) {
          Spacer(Modifier.size(36.dp, 4.dp).background(colors.iconMuted, CircleShape))
        }
        content()
      }
    }
  }
  if (hosted == null) HostedOverlay(visible, onDismissRequest, secure, surface) else surface(hosted)
}
