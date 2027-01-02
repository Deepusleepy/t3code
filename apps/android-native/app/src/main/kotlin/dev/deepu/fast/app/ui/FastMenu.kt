package dev.deepu.fast.app.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.alpha
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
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
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.window.PopupPositionProvider
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

private val chromeEnter = CubicBezierEasing(.2f, .8f, .2f, 1f)
private val chromeExit = CubicBezierEasing(.3f, 0f, .8f, .15f)

internal fun <T> chromeTween(ms: Int, exiting: Boolean = false) =
  tween<T>(ms, easing = if (exiting) chromeExit else chromeEnter)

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
  fixedWidth: Dp? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  var mounted by remember { mutableStateOf(false) }
  if (!expanded && !mounted) return
  val position = remember { MenuPosition() }
  var anchor by remember { mutableStateOf<IntRect?>(null) }
  Spacer(Modifier.onGloballyPositioned {
    anchor = (it.parentLayoutCoordinates ?: it).boundsInRoot().roundToIntRect()
  })
  val bounds = anchor ?: return
  HostedOverlay(expanded, onDismissRequest) { active ->
    val focus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    LaunchedEffect(active, expanded) {
      if (active && expanded && input.inputMode == InputMode.Keyboard) focus.requestFocus()
    }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(expanded) {
      if (expanded) mounted = true
      progress.animateTo(if (expanded) 1f else 0f, chromeTween(if (expanded) FastMotion.LIST else FastMotion.CONTROL, exiting = !expanded))
      if (!expanded) mounted = false
    }
    val shape = PanelShape(G.menuOuter)
    Layout(
      modifier = Modifier.fillMaxSize().menuBarrier(expanded, onDismissRequest).onPreviewKeyEvent {
        if (!expanded) true else if (it.key != Key.Escape) false else { onDismissRequest(); true }
      }.focusRequester(focus).focusGroup(),
      content = {
        Column(
          modifier.padding(8.dp).menuMotion({ progress.value }, { position.pivot })
            .glassSurface(GlassStyle.Panel, G.menuOuter).clipMenu(shape)
            .then(if (fixedWidth == null) Modifier.widthIn(min = 192.dp, max = 320.dp).width(IntrinsicSize.Max) else Modifier.width(fixedWidth))
            .verticalScroll(rememberScrollState()).padding(6.dp),
          content = content,
        )
      },
    ) { children, constraints ->
      val menu = children.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
      val window = IntSize(constraints.maxWidth, constraints.maxHeight)
      layout(window.width, window.height) {
        val point = position.calculatePosition(bounds, window, layoutDirection, IntSize(menu.width, menu.height))
        menu.place(point.x, point.y)
      }
    }
  }
}

@Composable
@NonRestartableComposable
fun FastMenuItem(
  label: String,
  selected: Boolean = false,
  enabled: Boolean = true,
  leading: (@Composable () -> Unit)? = null,
  onClick: () -> Unit,
) {
  MenuOption(label, selected, selected, enabled, leading, onClick)
}

@Composable
@NonRestartableComposable
internal fun MenuToggle(label: String, checked: Boolean, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
  MenuOption(label, checked, false, true, leading, onClick)
}

private fun Modifier.menuBarrier(open: Boolean, dismiss: () -> Unit) =
  if (open) modalBarrier(dismiss) else clearAndSetSemantics {}.pointerInput(Unit) {
    awaitPointerEventScope {
      while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
  }

private fun Modifier.menuMotion(
  progress: () -> Float,
  origin: DrawScope.() -> TransformOrigin,
  shrink: Float = .05f,
  lift: Dp = 0.dp,
) = drawWithContent {
  val remaining = 1f - progress()
  val scale = 1f - shrink * remaining
  val pivot = origin()
  val shift = -lift.toPx() * remaining
  withTransform({
    translate(top = shift)
    scale(scale, scale, Offset(size.width * pivot.pivotFractionX, size.height * pivot.pivotFractionY))
  }) { this@drawWithContent.drawContent() }
}.graphicsLayer { alpha = progress() }

private fun Modifier.clipMenu(shape: PanelShape) = drawWithCache {
  val outline = shape.createOutline(size, layoutDirection, this) as Outline.Generic
  onDrawWithContent { clipPath(outline.path) { this@onDrawWithContent.drawContent() } }
}

private val optionShape = PanelShape(G.menuInner)

@Composable
@NonRestartableComposable
private fun MenuOption(
  label: String,
  checked: Boolean,
  highlight: Boolean,
  enabled: Boolean,
  leading: (@Composable () -> Unit)?,
  onClick: () -> Unit,
) {
  val colors = Fast.colors
  val type = Fast.type
  val style = type.inboxAction.copy(lineHeight = type.meta.lineHeight, fontWeight = if (highlight) type.medium else type.regular)
  Row(
    Modifier.fillMaxWidth().heightIn(min = Fast.size.touch).clipMenu(optionShape)
      .then(if (highlight) Modifier.background(colors.choice) else Modifier)
      .then(if (enabled) Modifier else Modifier.alpha(Fast.motion.disabledAlpha))
      .semantics { selected = checked }
      .fastClickable(FastPressFeedback.Outline, enabled, onClick)
      .padding(horizontal = 16.dp, vertical = 4.dp),
    Arrangement.spacedBy(11.dp), Alignment.CenterVertically,
  ) {
    leading?.invoke()
    Txt(label, style, colors.foreground, Modifier.weight(1f), maxLines = 1)
    if (checked) Icon(Glyphs.Check, colors.foreground, 16.dp)
  }
}

@Composable
internal fun AnchoredMenu(
  width: Dp,
  triggerEnd: Dp,
  onDismiss: () -> Unit,
  anchorBottom: Dp? = null,
  open: Boolean = true,
  onClosed: () -> Unit = {},
  content: @Composable ColumnScope.() -> Unit,
) {
  BackHandler(enabled = open, onBack = onDismiss)
  val thread = anchorBottom != null
  val inset = if (thread) 12.dp else 16.dp
  val radius = if (thread) 28.dp else G.menuOuter
  val closed by rememberUpdatedState(onClosed)
  Box(Modifier.fillMaxSize().menuBarrier(open, onDismiss).navigationBarsPadding().imePadding()
    .padding(top = anchorBottom?.plus(6.dp) ?: (appBarTop() + 58.dp), end = inset, start = inset, bottom = 12.dp)) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(open) {
      val duration = if (thread) {
        if (open) 150 else 110
      } else if (open) FastMotion.LIST else FastMotion.CONTROL
      progress.animateTo(if (open) 1f else 0f, chromeTween(duration, exiting = !open))
      if (!open) closed()
    }
    Column(
      Modifier.align(Alignment.TopEnd).width(width).menuMotion(
        { progress.value },
        { TransformOrigin(1f - (triggerEnd.toPx() / size.width).coerceIn(0f, 1f), 0f) },
        shrink = if (thread) .04f else .05f,
        lift = if (thread) 4.dp else 7.dp,
      ).glassSurface(GlassStyle.Panel, radius).clipMenu(PanelShape(radius))
        .semantics { dialog(); dismiss { onDismiss(); true } }
        .modalBarrier().verticalScroll(rememberScrollState()).padding(6.dp),
      content = content,
    )
  }
}

@Composable
@NonRestartableComposable
internal fun MenuHeading(title: String, divider: Boolean = false) {
  if (divider) {
    Spacer(Modifier.padding(horizontal = 6.dp, vertical = 4.dp).fillMaxWidth()
      .height(with(LocalDensity.current) { 1f.toDp() }).background(Fast.colors.separator))
  }
  Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
    Txt(title, Fast.type.labelMedium, Fast.colors.glassMuted)
  }
}
