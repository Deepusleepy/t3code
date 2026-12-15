package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

@Composable
fun PressFade(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  fadeWhenDisabled: Boolean = true,
  label: String? = null,
  content: @Composable () -> Unit,
) {
  val interaction = remember { MutableInteractionSource() }
  val pressed = interaction.collectIsPressedAsState()
  val motion = Fast.motion
  Box(
    modifier
      .graphicsLayer {
        alpha =
          when {
            !enabled -> if (fadeWhenDisabled) motion.disabledAlpha else 1f
            pressed.value -> motion.pressedAlpha
            else -> 1f
          }
      }
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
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
        .background(fill, shape)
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
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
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

@Composable
fun ShimmerText(text: String, style: TextStyle, modifier: Modifier = Modifier, maxLines: Int = 1) {
  val colors = Fast.colors
  val motion = Fast.motion
  val step = remember { mutableIntStateOf(-1) }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(lifecycle, motion) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      try {
        while (true) {
          for (i in 0 until motion.shimmerSteps) {
            step.intValue = i
            delay(motion.shimmerStepMs)
          }
          step.intValue = -1
          delay(motion.shimmerPauseMs)
        }
      } finally {
        step.intValue = -1
      }
    }
  }
  val bandPx = with(LocalDensity.current) { Fast.size.shimmerBand.toPx() }
  val base = colors.foregroundMuted
  val sweep = remember(colors.foreground, bandPx) { SweepBrush(colors.foreground, bandPx) }
  val layout = remember { TextLayoutHolder() }
  BasicText(
    text = text,
    modifier =
      modifier.drawWithContent {
        drawContent()
        val current = step.intValue
        val laidOut = layout.result
        if (current >= 0 && laidOut != null) {
          val travel = size.width + bandPx
          sweep.moveTo(-bandPx + travel * current / (motion.shimmerSteps - 1))
          drawText(laidOut, sweep)
        }
      },
    style = style,
    color = { base },
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
    onTextLayout = layout::update,
  )
}

private class TextLayoutHolder {
  var result: TextLayoutResult? = null
    private set

  fun update(laidOut: TextLayoutResult) {
    result = laidOut
  }
}

private class SweepBrush(highlight: Color, private val bandPx: Float) : ShaderBrush() {
  private val colors = SWEEP_ALPHAS.map { highlight.copy(alpha = highlight.alpha * it) }
  private val position = Matrix()
  private var shader: Shader? = null

  fun moveTo(x: Float) {
    position.setTranslate(x, 0f)
    shader?.setLocalMatrix(position)
  }

  override fun createShader(size: Size): Shader =
    shader ?: LinearGradientShader(Offset.Zero, Offset(bandPx, 0f), colors, SWEEP_STOPS).also {
      it.setLocalMatrix(position)
      shader = it
    }
}

private val SWEEP_STOPS = listOf(0f, 0.15f, 0.35f, 0.5f, 0.65f, 0.85f, 1f)
private val SWEEP_ALPHAS = listOf(0f, 0.12f, 0.55f, 1f, 0.55f, 0.12f, 0f)

