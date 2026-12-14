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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
  content: @Composable () -> Unit,
) {
  val interaction = remember { MutableInteractionSource() }
  val pressed by interaction.collectIsPressedAsState()
  val motion = Fast.motion
  Box(
    modifier
      .alpha(
        when {
          !enabled -> motion.disabledAlpha
          pressed -> motion.pressedAlpha
          else -> 1f
        }
      )
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
    contentAlignment = Alignment.Center,
  ) {
    content()
  }
}

@Composable
fun IconButton(
  glyph: Glyph,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  tint: Color = Fast.colors.headerForeground,
  enabled: Boolean = true,
  iconSize: Dp = Fast.size.icon,
) {
  PressFade(onClick, modifier.size(Fast.size.touch), enabled) { Icon(glyph, tint, iconSize) }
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
  val shape = RoundedCornerShape(Fast.radius.button)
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
    Txt(label, Fast.type.footnote.copy(fontWeight = Fast.type.medium), text, maxLines = 1)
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
    Txt(title, type.title.copy(fontWeight = type.bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center), colors.foreground)
    Txt(detail, type.body.copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center), colors.foregroundMuted)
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
  val highlight = colors.foreground
  val stops = remember(base, highlight) { shimmerStops(base, highlight) }
  BasicText(
    text = text,
    modifier =
      modifier
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
          drawContent()
          val current = step.intValue
          if (current >= 0) {
            val travel = size.width + bandPx
            val start = -bandPx + travel * current / (motion.shimmerSteps - 1)
            drawRect(
              Brush.horizontalGradient(*stops, startX = start, endX = start + bandPx),
              blendMode = BlendMode.SrcIn,
            )
          }
        },
    style = style,
    color = { base },
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
  )
}

private fun shimmerStops(base: Color, highlight: Color): Array<Pair<Float, Color>> =
  arrayOf(
    0f to base,
    0.15f to lerpColor(base, highlight, 0.12f),
    0.35f to lerpColor(base, highlight, 0.55f),
    0.5f to highlight,
    0.65f to lerpColor(base, highlight, 0.55f),
    0.85f to lerpColor(base, highlight, 0.12f),
    1f to base,
  )

private fun lerpColor(a: Color, b: Color, t: Float): Color = androidx.compose.ui.graphics.lerp(a, b, t)
