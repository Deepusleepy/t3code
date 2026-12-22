package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Icon
import kotlinx.coroutines.delay

@Composable
fun Txt(
  text: String,
  style: TextStyle,
  color: Color,
  modifier: Modifier = Modifier,
  maxLines: Int = Int.MAX_VALUE,
  overflow: TextOverflow = TextOverflow.Ellipsis,
) {
  BasicText(
    text = text,
    modifier = modifier,
    style = style,
    color = { color },
    maxLines = maxLines,
    overflow = overflow,
    softWrap = true,
  )
}

fun Modifier.tap(enabled: Boolean = true, onClick: () -> Unit): Modifier =
  clickable(interactionSource = null, indication = null, enabled = enabled, onClick = onClick)

private class PressFadeNode(
  var enabled: Boolean,
  var fadeWhenDisabled: Boolean,
  var pressedAlpha: Float,
  var disabledAlpha: Float,
) : Modifier.Node(), LayoutModifierNode, PointerInputModifierNode, KeyInputModifierNode, FocusEventModifierNode {
  private var pointerPressed = false
  private var keyPressedMask = 0

  val pressed: Boolean
    get() = pointerPressed || keyPressedMask != 0

  private fun updatePressed(pointer: Boolean = pointerPressed, keyMask: Int = keyPressedMask) {
    val wasPressed = pressed
    pointerPressed = pointer
    keyPressedMask = keyMask
    if (pressed != wasPressed && isAttached) invalidatePlacement()
  }

  fun resetPressed(): Boolean {
    if (!pressed) return false
    pointerPressed = false
    keyPressedMask = 0
    return true
  }

  private fun clickKeyBit(key: Key): Int =
    when (key) {
      Key.Enter -> 1
      Key.NumPadEnter -> 2
      Key.DirectionCenter -> 4
      Key.Spacebar -> 8
      else -> 0
    }

  private fun inBounds(position: Offset, bounds: IntSize): Boolean =
    position.x >= 0f && position.y >= 0f && position.x <= bounds.width && position.y <= bounds.height

  private fun targetAlpha(): Float =
    when {
      !enabled -> if (fadeWhenDisabled) disabledAlpha else 1f
      pressed -> pressedAlpha
      else -> 1f
    }

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    if (!enabled) {
      updatePressed(pointer = false)
      return
    }
    if (pass == PointerEventPass.Initial) {
      when (pointerEvent.type) {
        PointerEventType.Press -> {
          if (pointerEvent.changes.any { it.pressed && !it.isConsumed }) updatePressed(pointer = true)
        }
        PointerEventType.Release -> {
          updatePressed(pointer = pointerEvent.changes.any { it.pressed && !it.isConsumed && inBounds(it.position, bounds) })
        }
        PointerEventType.Exit -> updatePressed(pointer = false)
      }
    } else if (pass == PointerEventPass.Final && pointerEvent.type == PointerEventType.Move && pointerPressed) {
      if (pointerEvent.changes.none { it.pressed && !it.isConsumed && inBounds(it.position, bounds) }) {
        updatePressed(pointer = false)
      }
    }
  }

  override fun onPreKeyEvent(event: KeyEvent): Boolean {
    val bit = clickKeyBit(event.key)
    if (bit == 0) return false
    when (event.type) {
      KeyEventType.KeyDown -> if (enabled) updatePressed(keyMask = keyPressedMask or bit)
      KeyEventType.KeyUp -> updatePressed(keyMask = keyPressedMask and bit.inv())
    }
    return false
  }

  override fun onKeyEvent(event: KeyEvent): Boolean = false

  override fun onFocusEvent(focusState: FocusState) {
    if (!focusState.isFocused && keyPressedMask != 0) updatePressed(keyMask = 0)
  }

  override fun onCancelPointerInput() {
    updatePressed(pointer = false)
  }

  override fun onDetach() {
    pointerPressed = false
    keyPressedMask = 0
  }

  override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
    val placeable = measurable.measure(constraints)
    return layout(placeable.width, placeable.height) {
      val a = targetAlpha()
      if (a >= 1f) placeable.place(0, 0)
      else placeable.placeWithLayer(0, 0) { alpha = a }
    }
  }
}

private data class PressFadeElement(
  val enabled: Boolean,
  val fadeWhenDisabled: Boolean,
  val pressedAlpha: Float,
  val disabledAlpha: Float,
) : ModifierNodeElement<PressFadeNode>() {
  override fun create(): PressFadeNode = PressFadeNode(enabled, fadeWhenDisabled, pressedAlpha, disabledAlpha)

  override fun update(node: PressFadeNode) {
    val changed =
      node.enabled != enabled ||
        node.fadeWhenDisabled != fadeWhenDisabled ||
        node.pressedAlpha != pressedAlpha ||
        node.disabledAlpha != disabledAlpha
    node.enabled = enabled
    node.fadeWhenDisabled = fadeWhenDisabled
    node.pressedAlpha = pressedAlpha
    node.disabledAlpha = disabledAlpha
    val cleared = if (!enabled) node.resetPressed() else false
    if ((changed || cleared) && node.isAttached) node.invalidatePlacement()
  }

  override fun InspectorInfo.inspectableProperties() {
    name = "pressFade"
  }
}

@Composable
fun PressFade(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  fadeWhenDisabled: Boolean = true,
  label: String? = null,
  onLongClick: (() -> Unit)? = null,
  longClickLabel: String? = null,
  content: @Composable () -> Unit,
) {
  val motion = Fast.motion
  Box(
    modifier
      .then(PressFadeElement(enabled, fadeWhenDisabled, motion.pressedAlpha, motion.disabledAlpha))
      .then(
        if (onLongClick == null) Modifier.clickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
        else Modifier.combinedClickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onLongClickLabel = longClickLabel, onLongClick = onLongClick, onClick = onClick)
      )
      .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    content()
  }
}

@Composable
fun IconButton(
  glyph: Glyph,
  label: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  tint: Color = Fast.colors.headerForeground,
  enabled: Boolean = true,
  iconSize: Dp = Fast.size.icon,
) {
  PressFade(onClick, modifier.size(Fast.size.touch), enabled, label = label) { Icon(glyph, tint, iconSize) }
}

enum class ButtonTone { Primary, Secondary, Danger }

@Composable
fun FastButton(
  label: String,
  tone: ButtonTone,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  val colors = Fast.colors
  val (fill, text) =
    when (tone) {
      ButtonTone.Primary -> colors.primary to colors.primaryForeground
      ButtonTone.Secondary -> colors.secondary to colors.secondaryForeground
      ButtonTone.Danger -> colors.danger to colors.dangerForeground
    }
  val shape = Fast.radius.buttonShape
  PressFade(
    onClick = onClick,
    enabled = enabled,
    modifier =
      modifier
        .heightIn(min = Fast.size.buttonMinHeight)
        .background(if (enabled) fill else fill.copy(alpha = fill.alpha * Fast.motion.disabledAlpha), shape)
        .then(if (tone == ButtonTone.Secondary) Modifier.border(Fast.size.hairline, colors.secondaryBorder, shape) else Modifier)
        .padding(horizontal = Fast.space.cardPad),
  ) {
    Txt(label, Fast.type.footnoteMedium, text, maxLines = 1)
  }
}

@Composable
fun Dot(color: Color, size: Dp, modifier: Modifier = Modifier) {
  Box(modifier.size(size).background(color, CircleShape))
}

@Composable
fun EmptyState(title: String, detail: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
  val type = Fast.type
  val colors = Fast.colors
  androidx.compose.foundation.layout.Column(
    modifier.padding(Fast.space.emptyStatePad),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 2),
  ) {
    Txt(title, type.titleCentered, colors.foreground)
    Txt(detail, type.bodyCentered, colors.foregroundMuted)
    if (action != null) {
      Box(Modifier.padding(top = Fast.space.unit * 2)) { action() }
    }
  }
}

class Ticker(val now: State<Long>, val coarse: State<Long>)

val LocalTicker = staticCompositionLocalOf<Ticker> { error("No ticker") }

@Composable
fun ProvideTicker(periodMs: Long, content: @Composable () -> Unit) {
  val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
  val coarse = remember { mutableLongStateOf(now.longValue) }
  val coarsePeriod = Fast.motion.relativeTimeTickMs
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(periodMs, lifecycle) {
    var first = true
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      if (first) {
        first = false
        val current = System.currentTimeMillis()
        delay(periodMs - current % periodMs)
      }
      while (true) {
        val current = System.currentTimeMillis()
        now.longValue = current
        if (current - coarse.longValue >= coarsePeriod) coarse.longValue = current
        delay(periodMs - current % periodMs)
      }
    }
  }
  val ticker = remember(now, coarse) { Ticker(now, coarse) }
  CompositionLocalProvider(LocalTicker provides ticker, content = content)
}

val stringSetSaver = listSaver<MutableSetHolder, String>({ it.value.toList() }, { MutableSetHolder(it.toSet()) })

class MutableSetHolder(initial: Set<String>) {
  var value by mutableStateOf(initial)

  fun toggle(key: String) {
    value = if (key in value) value - key else value + key
  }
}

@Composable
fun ShimmerText(text: String, style: TextStyle, modifier: Modifier = Modifier, maxLines: Int = 1) {
  Txt(text, style, Fast.colors.foregroundMuted, modifier, maxLines = maxLines)
}
