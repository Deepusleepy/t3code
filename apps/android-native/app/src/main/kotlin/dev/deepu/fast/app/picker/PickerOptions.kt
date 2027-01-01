package dev.deepu.fast.app.picker

import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.IntOffset
import dev.deepu.fast.app.design.FastMotion
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.EffortSlider
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.picker.RunSettings

@Composable
internal fun PickerOptions(
  target: RunSettings,
  model: ModelFacts?,
  provider: ProviderFacts?,
  options: List<ModelOption>,
  modes: List<RuntimeMode>,
  ready: Boolean,
  queued: Boolean,
  pick: (RunSettings) -> Unit,
  permissions: PermissionMenuState,
  modifier: Modifier,
) {
  val colors = Fast.colors
  val selection = target.model
  val descriptors = remember(model, provider) {
    val all = model?.descriptors.orEmpty()
    val tier = provider?.driver == "codex" && all.any { it.id == "serviceTier" && it.options.isNotEmpty() }
    all.filterNot { tier && it.id == "fastMode" || it.type == OptionType.Select && it.options.isEmpty() }
  }
  val effort = descriptors.firstOrNull { it.isEffort && it.options.size > 1 }
  val switches = remember(descriptors) {
    descriptors.filter { it.type == OptionType.Boolean && (it.id == "fast" || it.id == "fastMode" || it.id == "ultracode") }
  }
  fun change(descriptor: OptionDescriptor, value: OptionValue) {
    if (!ready || selection == null) return
    val next = options.filterNot { it.id == descriptor.id } + ModelOption(descriptor.id, value)
    pick(target.copy(model = selection.copy(options = next)))
  }
  val canChange = !queued && ready && selection != null && modes.isNotEmpty()
  Column(modifier.fillMaxWidth().clip(OptionShape)
    .background(colors.foreground.copy(alpha = .055f)).verticalScroll(rememberScrollState()).padding(horizontal = 3.dp)) {
    if (effort != null) {
      key(model?.slug, effort) {
        EffortControl(effort, options, ready) { change(effort, it) }
      }
      OptionDivider()
    }
    if (switches.isNotEmpty()) {
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 310.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.2f
        val cells: @Composable (Modifier) -> Unit = { cell ->
          for (descriptor in switches) {
            val ultra = descriptor.id == "ultracode"
            val current = options.lastOrNull { it.id == descriptor.id }?.value ?: descriptor.currentValue
            Row(cell.heightIn(min = 48.dp).padding(horizontal = 6.dp), Arrangement.spacedBy(3.dp), Alignment.CenterVertically) {
              val checked = current == OptionValue.Flag(true)
              val tint = if (ultra) colors.statusIndigo else if (checked) colors.warningForeground else colors.foreground
              Icon(if (ultra) Ultra else Bolt, tint, 16.dp)
              Txt(if (ultra) "Ultracode" else descriptor.label, Fast.type.footnote, colors.foreground, Modifier.weight(1f), maxLines = 2)
              PickerSwitch(checked, { change(descriptor, OptionValue.Flag(it)) },
                Modifier.semantics { contentDescription = descriptor.label }, enabled = ready)
            }
          }
        }
        if (narrow) Column { cells(Modifier.fillMaxWidth()) } else Row { cells(Modifier.weight(1f)) }
      }
      OptionDivider()
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(PanelShape(16.dp))
      .onGloballyPositioned { permissions.rowTop = it.positionInRoot().y }
      .fastClickable(FastPressFeedback.Row, canChange) {
        permissions.open = true
      }.padding(horizontal = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      Txt(PickerWords.PERMISSIONS, Fast.type.body, colors.foreground, Modifier.weight(1f), maxLines = 1)
      Txt(PickerWords.access(target.runtime), Fast.type.footnote, colors.glassMuted, maxLines = 2)
      Icon(Glyphs.ChevronRight, colors.glassMuted, 16.dp)
    }
    for (descriptor in descriptors) {
      if (descriptor == effort || descriptor in switches) continue
      OptionDivider()
      key(descriptor.id) { ProviderOption(descriptor, options, ready) { change(descriptor, it) } }
    }
  }
}

@Composable
internal fun PickerSwitch(checked: Boolean, change: (Boolean) -> Unit, modifier: Modifier, enabled: Boolean) {
  val off = if (Fast.colors.isDark) Color(0xFF3A3A3D) else Color(0xFFD8D8DC)
  val fraction = animateFloatAsState(if (checked) 1f else 0f, FastMotion.spec(FastMotion.CONTROL), label = "Switch")
  val opacity = if (enabled) 1f else Fast.motion.disabledAlpha
  Box(modifier.size(48.dp).graphicsLayer { alpha = opacity }
    .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change), contentAlignment = Alignment.Center) {
    Box(Modifier.size(42.dp, 26.dp).clip(CircleShape).drawBehind {
      drawRect(lerp(off, Color(0xFF30B85F), fraction.value))
    }.padding(3.dp)) {
      Spacer(Modifier.offset { IntOffset((16.dp.toPx() * fraction.value).roundToInt(), 0) }
        .size(20.dp).background(Color.White, CircleShape))
    }
  }
}

internal class PermissionMenuState {
  var open by mutableStateOf(false)
  var rowTop by mutableFloatStateOf(0f)
  var panelTop by mutableFloatStateOf(0f)
}


@Composable
internal fun BoxScope.PermissionsPopover(state: PermissionMenuState, modes: List<RuntimeMode>, current: RuntimeMode, select: (RuntimeMode) -> Unit) {
  val progress = remember(state) { Animatable(0f) }
  val visible by remember(progress) { derivedStateOf { progress.value > 0f } }
  LaunchedEffect(state, state.open) {
    progress.animateTo(if (state.open) 1f else 0f, FastMotion.spec(FastMotion.CONTROL, exiting = !state.open))
  }
  if (!state.open && !visible) return
  val close = { state.open = false }
  BackHandler(enabled = state.open, onBack = close)
  Spacer(Modifier.matchParentSize().modalBarrier(close))
  Column(Modifier.align(Alignment.TopEnd).layout { child, constraints ->
    val above = (state.rowTop - state.panelTop).roundToInt().coerceIn(0, constraints.maxHeight)
    val menu = child.measure(constraints.copy(minHeight = 0, maxHeight = above))
    layout(menu.width, above) { menu.place(0, above - menu.height) }
  }.widthIn(max = 250.dp).fillMaxWidth()
    .graphicsLayer {
      transformOrigin = TransformOrigin(1f, 1f)
      alpha = progress.value
      scaleX = .95f + .05f * progress.value
      scaleY = scaleX
    }.glassSurface(GlassStyle.Panel, 30.dp).clip(PanelShape(30.dp)).modalBarrier()
    .verticalScroll(rememberScrollState()).padding(10.dp)) {
    for (mode in modes) {
      val chosen = mode == current
      Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).pickerChoice(chosen, state.open) { close(); select(mode) }
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(PickerWords.access(mode), Fast.type.body, Fast.colors.foreground, Modifier.weight(1f))
        if (chosen) Icon(Glyphs.Check, Fast.colors.foreground, 18.dp)
      }
    }
  }
}

@Composable
private fun OptionDivider() {
  Spacer(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(Fast.size.hairline).background(Fast.colors.separator))
}

@Composable
private fun EffortControl(descriptor: OptionDescriptor, options: List<ModelOption>, ready: Boolean, change: (OptionValue) -> Unit) {
  val value = options.lastOrNull { it.id == descriptor.id }?.value ?: descriptor.currentValue
  val choices = descriptor.options
  val selected = choices.indexOfFirst { it.id == (value as? OptionValue.Text)?.text }.takeIf { it >= 0 }
    ?: choices.indexOfFirst { it.isDefault }.coerceAtLeast(0)
  var dragging by remember { mutableIntStateOf(-1) }
  val step = if (dragging >= 0) dragging else selected
  val select by rememberUpdatedState<(Int) -> Unit> { index ->
    if (ready && index in choices.indices && index != selected) change(OptionValue.Text(choices[index].id))
  }
  Column(Modifier.padding(bottom = 5.dp)) {
    ChoiceMenu(descriptor.label, choices[step].label, ready, height = 40.dp) { close ->
      choices.forEachIndexed { index, option ->
        FastMenuItem(option.label, index == selected) { close(); select(index) }
      }
    }
    val last = choices.lastIndex
    EffortSlider(step, last, { if (ready) dragging = it },
      Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 10.dp)
        .semantics {
          stateDescription = choices[step].label
          progressBarRangeInfo = ProgressBarRangeInfo(step.toFloat(), 0f..last.toFloat(), last - 1)
          if (ready) setProgress { select(kotlin.math.round(it).toInt()); true } else disabled()
        }.pointerInput(ready) {
          try {
            awaitPointerEventScope {
              while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.changes.none { it.pressed } && dragging >= 0) {
                  select(dragging)
                  dragging = -1
                }
              }
            }
          } finally { dragging = -1 }
        })
  }
}
