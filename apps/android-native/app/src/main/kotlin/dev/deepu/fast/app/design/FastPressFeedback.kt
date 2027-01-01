package dev.deepu.fast.app.design

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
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
  Row, Split, Circle, Strong;

  internal fun overlay(dark: Boolean): Color {
    val ink = if (dark != (this == Strong)) Color.White else Color.Black
    val alpha = when (this) {
      Strong -> 0.19f
      Circle -> if (dark) 0.14f else 0.09f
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

private val releaseEase = CubicBezierEasing(0.22f, 0.6f, 0.3f, 1f)

private class PressNode(private val source: InteractionSource, private val target: FastPressFeedback) :
  Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode, PointerInputModifierNode {
  private val opacity = Animatable(0f)
  private var animation: Job? = null
  private var input: PressInputNode? = null
  private var focus: FocusInteraction.Focus? = null
  private var press: PressInteraction.Press? = null
  private var down = Offset.Unspecified
  private var dragged = false

  override fun onAttach() {
    input = (findNearestAncestor(PressInput) as? PressInputNode)?.takeIf {
      it.requireLayoutCoordinates() === requireLayoutCoordinates()
    }
    input?.indication = this
    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
      opacity.snapTo(0f)
      source.interactions.collect { event ->
        when (event) {
          is FocusInteraction.Focus -> {
            focus = event
            invalidateDraw()
          }
          is FocusInteraction.Unfocus -> if (event.focus === focus) {
            focus = null
            invalidateDraw()
          }
          is PressInteraction.Press -> if (!dragged) {
            press = event
            down = event.pressPosition
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(1f)
              else {
                if (opacity.value < 0.45f) opacity.snapTo(0.45f)
                opacity.animateTo(1f, FastMotion.spec(52))
              }
            }
          }
          is PressInteraction.Release -> if (event.press === press) {
            press = null
            animation?.cancel()
            animation = launch(start = CoroutineStart.UNDISPATCHED) {
              if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) opacity.snapTo(0f)
              else opacity.animateTo(0f, tween(134, easing = releaseEase))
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
    animation = coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) { opacity.snapTo(0f) }
  }

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
    if (pass != PointerEventPass.Main) return
    val change = pointerEvent.changes.firstOrNull() ?: return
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
    focus = null
    press = null
    dragged = false
  }

  override fun ContentDrawScope.draw() {
    drawContent()
    val alpha = if (focus != null) maxOf(0.65f, opacity.value) else opacity.value
    if (alpha <= 0f) return
    val color = target.overlay(currentValueOf(LocalFastTheme).colors.isDark)
    when (target) {
      FastPressFeedback.Circle -> {
        val diameter = minOf(36.dp.toPx(), size.minDimension - 4.dp.toPx())
        if (diameter > 0) drawCircle(color, diameter / 2, alpha = alpha)
      }
      FastPressFeedback.Strong -> drawRoundRect(color, cornerRadius = CornerRadius(size.minDimension / 2), alpha = alpha)
      else -> {
        val x = 4.dp.toPx()
        val y = if (target == FastPressFeedback.Split) x else 3.dp.toPx()
        val inner = Size(size.width - 2 * x, size.height - 2 * y)
        if (!inner.isEmpty()) drawRoundRect(color, Offset(x, y), inner, CornerRadius(minOf(12.dp.toPx(), inner.height * 0.4f)), alpha = alpha)
      }
    }
  }
}
