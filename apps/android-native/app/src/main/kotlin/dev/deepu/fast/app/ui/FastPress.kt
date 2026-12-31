package dev.deepu.fast.app.ui

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import dev.deepu.fast.app.theme.LocalFastTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

data object FastPress : IndicationNodeFactory {
  override fun create(interactionSource: InteractionSource): DelegatableNode = PressNode(interactionSource)
}

private class PressNode(private val source: InteractionSource) :
  Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
  private var press: PressInteraction.Press? = null

  override fun onAttach() {
    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
      source.interactions.collect { interaction ->
        when (interaction) {
          is PressInteraction.Press -> press = interaction
          is PressInteraction.Release -> if (press === interaction.press) press = null
          is PressInteraction.Cancel -> if (press === interaction.press) press = null
          else -> return@collect
        }
        invalidateDraw()
      }
    }
  }

  override fun onDetach() {
    press = null
  }

  override fun ContentDrawScope.draw() {
    drawContent()
    if (press != null) drawRect(currentValueOf(LocalFastTheme).colors.pressedOverlay)
  }
}
