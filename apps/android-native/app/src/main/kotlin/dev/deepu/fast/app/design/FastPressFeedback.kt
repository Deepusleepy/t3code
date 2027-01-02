package dev.deepu.fast.app.design

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.LocalFastTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class FastPressFeedback : IndicationNodeFactory {
  Row, Split, Circle, Strong, Outline, Selection;

  internal fun overlay(dark: Boolean): Color = when (this) {
    Row -> if (dark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.04f)
    Split, Strong -> (if (dark && this == Split) Color.White else Color.Black).copy(alpha = 0.08f)
    else -> Color.Transparent
  }

  override fun create(interactionSource: InteractionSource): DelegatableNode = PressNode(interactionSource, this)
}

fun Modifier.fastClickable(target: FastPressFeedback, enabled: Boolean = true, onClick: () -> Unit): Modifier =
  then(PressInput).clickable(interactionSource = null, indication = target, enabled = enabled, role = Role.Button, onClick = onClick)

internal data object PressInput : ModifierNodeElement<PressInputNode>() {
  override fun create() = PressInputNode()
  override fun update(node: PressInputNode) = Unit
}

internal class PressInputNode : Modifier.Node(), PointerInputModifierNode, TraversableNode {
  override val traverseKey = PressInput
  internal var listener: ((PointerEvent, PointerEventPass, IntSize) -> Unit)? = null
  internal var onCancel: (() -> Unit)? = null

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    listener?.invoke(pointerEvent, pass, bounds)
  }

  override fun onCancelPointerInput() {
    onCancel?.invoke()
  }
}

internal data object PressTakeover : Interaction

private class PressNode(private val source: InteractionSource, private val target: FastPressFeedback) :
  Modifier.Node(), DrawModifierNode, LayoutModifierNode, CompositionLocalConsumerModifierNode, PointerInputModifierNode, LayoutAwareModifierNode {
  private var opacity by mutableStateOf<Animatable<Float, AnimationVector1D>?>(null)
  private var animation: Job? = null
  private var input: PressInputNode? = null
  private var focus: FocusInteraction.Focus? = null
  private var press: PressInteraction.Press? = null
  private var down = Offset.Unspecified
  private var dragged = false
  private var bounds = IntSize.Zero
  private var splitEnd = false
  private var focusStrokeWidth = 0f
  private var focusStroke: Stroke? = null

  private val dimsLayer get() = target == FastPressFeedback.Circle || target == FastPressFeedback.Outline

  override fun onPlaced(coordinates: LayoutCoordinates) {
    if (target == FastPressFeedback.Split) splitEnd = coordinates.positionInParent().x > 0f
  }

  override fun onRemeasured(size: IntSize) {
    if (bounds != IntSize.Zero && size != bounds && (press != null || (opacity?.value ?: 0f) > 0f)) cancelPress()
    bounds = size
  }

  override fun onAttach() {
    input = (findNearestAncestor(PressInput) as? PressInputNode)?.takeIf {
      it.requireLayoutCoordinates() === requireLayoutCoordinates()
    }
    input?.listener = ::handlePointerEvent
    input?.onCancel = ::handleCancelPointerInput
    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
      source.interactions.collect { event ->
        when (event) {
          PressTakeover -> cancelPress()
          is FocusInteraction.Focus -> {
            focus = event
            invalidateDraw()
          }
          is FocusInteraction.Unfocus -> if (event.focus === focus) {
            focus = null
            cancelPress()
            invalidateDraw()
          }
          is PressInteraction.Press -> if (!dragged && target != FastPressFeedback.Selection) {
            val opacity = opacity ?: Animatable(0f).also {
              opacity = it
              if (!dimsLayer) invalidateDraw()
            }
            press = event
            down = event.pressPosition
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              opacity.snapTo(maxOf(opacity.value, .25f))
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(1f)
              else opacity.animateTo(1f, tween(60), initialVelocity = 0f)
            }
          }
          is PressInteraction.Release -> if (event.press === press) {
            val opacity = opacity ?: return@collect
            press = null
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(0f)
              else opacity.animateTo(0f, tween(110), initialVelocity = 0f)
            }
          }
          is PressInteraction.Cancel -> if (event.press === press) cancelPress()
        }
      }
    }
  }

  private fun cancelPress() {
    press = null
    animation?.cancel()
    val opacity = opacity ?: return
    animation = coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) { opacity.snapTo(0f) }
  }

  private fun handlePointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    val change = pointerEvent.changes.firstOrNull() ?: return
    if (pass == PointerEventPass.Final && change.pressed && change.previousPressed && change.isConsumed && !dragged) {
      dragged = true
      cancelPress()
    }
    if (pass != PointerEventPass.Main) return
    if (!change.pressed) {
      dragged = false
    } else if (!change.previousPressed) {
      down = change.position
      dragged = false
    } else if (!dragged && (change.position - down).getDistance() > currentValueOf(LocalViewConfiguration).touchSlop) {
      dragged = true
      cancelPress()
    }
  }

  private fun handleCancelPointerInput() {
    cancelPress()
    dragged = false
  }

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    if (input != null) return
    handlePointerEvent(pointerEvent, pass, bounds)
  }

  override fun onCancelPointerInput() {
    if (input != null) return
    handleCancelPointerInput()
  }

  override fun onDetach() {
    input?.listener = null
    input?.onCancel = null
    input = null
    opacity = null
    focus = null
    press = null
    dragged = false
  }

  override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
    val placeable = measurable.measure(constraints)
    return layout(placeable.width, placeable.height) {
      if (dimsLayer) {
        placeable.placeWithLayer(0, 0) {
          val amount = (opacity?.value ?: 0f).coerceIn(0f, 1f)
          alpha = 1f - 0.28f * amount
        }
      } else {
        placeable.place(0, 0)
      }
    }
  }

  override fun ContentDrawScope.draw() {
    val keyboard = focus != null && currentValueOf(LocalInputModeManager).inputMode == InputMode.Keyboard
    drawContent()
    if (!dimsLayer) {
      val amount = (opacity?.value ?: 0f).coerceIn(0f, 1f)
      if (amount > 0f) {
        val color = target.overlay(currentValueOf(LocalFastTheme).colors.isDark)
        if (target == FastPressFeedback.Split) clipRect {
          drawRoundRect(
            color,
            Offset(if (splitEnd) -size.width else 0f, 0f),
            Size(2 * size.width, size.height),
            CornerRadius(size.height / 2),
            alpha = amount,
          )
        } else drawRect(color, alpha = amount)
      }
    }
    if (keyboard) {
      val inset = 1.dp.toPx()
      val strokeWidth = 2 * inset
      val stroke = if (focusStrokeWidth == strokeWidth && focusStroke != null) {
        focusStroke!!
      } else {
        focusStrokeWidth = strokeWidth
        Stroke(strokeWidth).also { focusStroke = it }
      }
      drawRoundRect(
        currentValueOf(LocalFastTheme).colors.primaryText,
        Offset(inset, inset),
        Size(size.width - 2 * inset, size.height - 2 * inset),
        CornerRadius(minOf(size.height / 2, 12.dp.toPx())),
        style = stroke,
      )
    }
  }
}
