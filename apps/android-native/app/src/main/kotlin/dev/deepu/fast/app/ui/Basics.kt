package dev.deepu.fast.app.ui

import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.design.FastGeometry
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import dev.deepu.fast.app.design.PressInput
import dev.deepu.fast.app.design.PressTakeover
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.NonRestartableComposable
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
@NonRestartableComposable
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

internal fun Modifier.modalBarrier(onDismiss: (() -> Unit)? = null): Modifier =
  pointerInput(onDismiss) { detectTapGestures { onDismiss?.invoke() } }

fun Modifier.tap(enabled: Boolean = true, onClick: () -> Unit): Modifier =
  fastClickable(FastPressFeedback.Row, enabled, onClick)

@Composable
internal fun Modifier.pressTarget(
  feedback: FastPressFeedback,
  enabled: Boolean,
  onClick: () -> Unit,
  onLongClick: (() -> Unit)?,
  longClickLabel: String?,
): Modifier {
  if (onLongClick == null) return fastClickable(feedback, enabled, onClick)
  val presses = remember { MutableInteractionSource() }
  return then(PressInput).combinedClickable(
    interactionSource = presses, indication = feedback, enabled = enabled, role = Role.Button,
    onLongClickLabel = longClickLabel, onLongClick = { presses.tryEmit(PressTakeover); onLongClick() }, onClick = onClick,
  )
}

@Composable
@NonRestartableComposable
fun Pressable(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  fadeWhenDisabled: Boolean = true,
  label: String? = null,
  onLongClick: (() -> Unit)? = null,
  longClickLabel: String? = null,
  content: @Composable () -> Unit,
) {
  Box(
    modifier
      .then(if (!enabled && fadeWhenDisabled) Modifier.alpha(Fast.motion.disabledAlpha) else Modifier)
      .pressTarget(FastPressFeedback.Row, enabled, onClick, onLongClick, longClickLabel)
      .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    content()
  }
}

@Composable
@NonRestartableComposable
fun IconButton(
  glyph: Glyph,
  label: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  tint: Color = Fast.colors.headerForeground,
  enabled: Boolean = true,
  iconSize: Dp = Fast.size.icon,
) {
  val button = if (LocalBarButtons.current) modifier.size(FastGeometry.toolbarCircle).floatingControl()
    else modifier.size(Fast.size.touch).clip(CircleShape)
  Box(
    button.then(if (enabled) Modifier else Modifier.alpha(Fast.motion.disabledAlpha))
      .fastClickable(FastPressFeedback.Circle, enabled, onClick).semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) { Icon(glyph, tint, iconSize) }
}

enum class ButtonTone { Primary, Secondary, Danger }

@Composable
@NonRestartableComposable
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
  Box(
    modifier.heightIn(min = Fast.size.buttonMinHeight)
      .then(if (enabled) Modifier else Modifier.alpha(Fast.motion.disabledAlpha))
      .clip(shape).background(fill)
      .then(if (tone == ButtonTone.Secondary) Modifier.border(Fast.size.hairline, colors.secondaryBorder, shape) else Modifier)
      .fastClickable(FastPressFeedback.Outline, enabled, onClick),
    contentAlignment = Alignment.Center,
  ) {
    Txt(label, Fast.type.footnoteMedium, text, Modifier.padding(horizontal = Fast.space.cardPad), maxLines = 1)
  }
}

@Composable
@NonRestartableComposable
fun Dot(color: Color, size: Dp, modifier: Modifier = Modifier) {
  Box(modifier.size(size).background(color, CircleShape))
}

@Composable
@NonRestartableComposable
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
fun ProvideTicker(periodMs: Long, running: Boolean = true, content: @Composable () -> Unit) {
  val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
  val coarse = remember { mutableLongStateOf(now.longValue) }
  val coarsePeriod = Fast.motion.relativeTimeTickMs
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  remember(running) {
    val current = System.currentTimeMillis()
    if (running && current > now.longValue) {
      now.longValue = current
      coarse.longValue = current
    }
  }
  LaunchedEffect(periodMs, lifecycle, running) {
    if (!running) return@LaunchedEffect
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
@NonRestartableComposable
fun ShimmerText(text: String, style: TextStyle, modifier: Modifier = Modifier, maxLines: Int = 1) {
  SteppedShimmer(text, style, modifier, maxLines)
}
