package dev.deepu.fast.app.design

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.LocalFastTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class FastPressFeedback : IndicationNodeFactory {
  Row, Split, Circle, Strong, Outline, Dock;

  internal fun overlay(dark: Boolean): Color {
    val ink = if (dark != (this == Strong)) Color.White else Color.Black
    val alpha = when (this) {
      Strong -> 0.19f
      Circle, Dock -> if (dark) 0.14f else 0.09f
      else -> if (dark) 0.098f else 0.073f
    }
    return ink.copy(alpha = alpha)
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
  var indication: PointerInputModifierNode? = null

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    indication?.onPointerEvent(pointerEvent, pass, bounds)
  }

  override fun onCancelPointerInput() {
    indication?.onCancelPointerInput()
  }
}

internal data object PressTakeover : Interaction

private class PressNode(private val source: InteractionSource, private val target: FastPressFeedback) :
  Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode, PointerInputModifierNode, LayoutAwareModifierNode {
  private var opacity: Animatable<Float, AnimationVector1D>? = null
  private var animation: Job? = null
  private var input: PressInputNode? = null
  private var focus: FocusInteraction.Focus? = null
  private var press: PressInteraction.Press? = null
  private var down = Offset.Unspecified
  private var dragged = false
  private var bounds = IntSize.Zero
  private var splitEnd = false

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
    input?.indication = this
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
          is PressInteraction.Press -> if (!dragged) {
            val opacity = opacity ?: Animatable(0f).also { opacity = it; invalidateDraw() }
            press = event
            down = event.pressPosition
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(1f)
              else {
                if (opacity.value < 0.45f) opacity.snapTo(0.45f)
                opacity.animateTo(1f, FastMotion.spec(FastMotion.CONTROL), initialVelocity = 0f)
              }
            }
          }
          is PressInteraction.Release -> if (event.press === press) {
            val opacity = opacity ?: return@collect
            press = null
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(0f)
              else opacity.animateTo(0f, FastMotion.spec(FastMotion.CONTROL, exiting = true), initialVelocity = 0f)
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

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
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
    } else if (!dragged && (change.position - down).getDistance() > with(requireDensity()) { 7.dp.toPx() }) {
      dragged = true
      cancelPress()
    }
  }

  override fun onCancelPointerInput() {
    cancelPress()
    dragged = false
  }

  override fun onDetach() {
    input?.indication = null
    input = null
    opacity = null
    focus = null
    press = null
    dragged = false
  }

  override fun ContentDrawScope.draw() {
    val amount = (opacity?.value ?: 0f).coerceIn(0f, 1f)
    val keyboard = focus != null && currentValueOf(LocalInputModeManager).inputMode == InputMode.Keyboard
    val alpha = if (keyboard) maxOf(0.65f, amount) else amount
    if (alpha == 0f) {
      drawContent()
      return
    }
    val scale = if (coroutineScope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f) 1f else 1f - 0.04f * amount
    scale(scale) {
      this@draw.drawContent()
      val color = target.overlay(currentValueOf(LocalFastTheme).colors.isDark)
      when (target) {
        FastPressFeedback.Circle -> drawRoundRect(color, cornerRadius = CornerRadius(size.minDimension / 2), alpha = alpha)
        FastPressFeedback.Split -> clipRect {
          drawRoundRect(color, Offset(if (splitEnd) -size.width else 0f, 0f), Size(2 * size.width, size.height),
            CornerRadius(size.height / 2), alpha = alpha)
        }
        FastPressFeedback.Strong, FastPressFeedback.Outline, FastPressFeedback.Dock -> drawRect(color, alpha = alpha)
        FastPressFeedback.Row -> {
          val x = 4.dp.toPx()
          val y = 3.dp.toPx()
          val inner = Size(size.width - 2 * x, size.height - 2 * y)
          if (!inner.isEmpty()) drawRoundRect(color, Offset(x, y), inner, CornerRadius(minOf(12.dp.toPx(), inner.height * 0.4f)), alpha = alpha)
        }
      }
    }
  }
}
