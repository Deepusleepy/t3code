package dev.deepu.fast.app.picker

import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.theme.Glyph
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.IntOffset
import dev.deepu.fast.app.design.FastMotion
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
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.picker.RunSettings

private fun OptionDescriptor.value(options: List<ModelOption>) =
  options.lastOrNull { it.id == id }?.value ?: currentValue
    ?: this.options.firstOrNull { it.isDefault }?.let { OptionValue.Text(it.id) }

private val Gauge = Glyph("M3 18a10 10 0 1 1 18 0H3Z M12 14l5-6 M7 11l-1-1 M12 7V5")
internal val Sliders = Glyph("M3 7h3 M10 7h11 M3 17h11 M18 17h3 M6 7a2 2 0 1 0 4 0a2 2 0 1 0 -4 0 M14 17a2 2 0 1 0 4 0a2 2 0 1 0 -4 0")

@Composable
internal fun PickerFooter(
  target: RunSettings, effort: OptionDescriptor?, options: List<ModelOption>,
  modes: List<RuntimeMode>, ready: Boolean, queued: Boolean,
  pick: (RunSettings) -> Unit, settings: () -> Unit,
) {
  val colors = Fast.colors
  val scope = PickerWords.access(target.runtime)
  val choices = effort?.options.orEmpty()
  val current = (effort?.value(options) as? OptionValue.Text)?.text
  val index = choices.indexOfFirst { it.id == current }
  val level = choices.getOrNull(index)?.label ?: PickerWords.DEFAULT
  val measurer = rememberTextMeasurer()
  val style = Fast.type.footnoteMedium
  val density = LocalDensity.current
  val scopeWidth = with(density) { measurer.measure(scope, style).size.width.toDp() + 38.dp }
  val effortWidth = with(density) { measurer.measure(level, style).size.width.toDp() + 38.dp }
  BoxWithConstraints(Modifier.fillMaxWidth().clip(PanelShape(16.dp)).background(colors.choice)) {
    val space = maxWidth - 48.dp
    val showLevel = space >= scopeWidth + effortWidth
    val effortSpace = if (effort == null) 0.dp else if (!showLevel) 48.dp
      else ((space - scopeWidth + effortWidth) / 2)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
      if (effort != null) Box(Modifier.width(effortSpace)) {
        OptionMenu(effort.label, choices.map { it.label }, index, ready,
          effort = effort.takeIf { choices.size > 1 }, options = options, icon = Gauge, showValue = showLevel) {
          val model = target.model ?: return@OptionMenu
          val next = options.filterNot { it.id == effort.id } + ModelOption(effort.id, OptionValue.Text(choices[it].id))
          pick(target.copy(model = model.copy(options = next)))
        }
      }
      Box(Modifier.weight(1f)) {
        OptionMenu(PickerWords.PERMISSIONS, modes.map(PickerWords::access), modes.indexOf(target.runtime),
          !queued && ready && target.model != null && modes.isNotEmpty(), value = scope, icon = Glyphs.Shield) {
          pick(target.copy(runtime = modes[it]))
        }
      }
      IconButton(Sliders, PickerWords.OPTIONS, settings, Modifier.size(48.dp), iconSize = 20.dp)
    }
  }
}

@Composable
internal fun PickerOptions(
  target: RunSettings,
  descriptors: List<OptionDescriptor>,
  options: List<ModelOption>,
  modes: List<RuntimeMode>,
  ready: Boolean,
  queued: Boolean,
  pick: (RunSettings) -> Unit,
) {
  val colors = Fast.colors
  val selection = target.model
  fun change(descriptor: OptionDescriptor, value: OptionValue) {
    if (!ready || selection == null) return
    val next = options.filterNot { it.id == descriptor.id } + ModelOption(descriptor.id, value)
    pick(target.copy(model = selection.copy(options = next)))
  }
  Column(Modifier.fillMaxWidth().clip(PanelShape(16.dp)).background(colors.choice)) {
    @Composable fun descriptorRow(descriptor: OptionDescriptor) {
      val current = descriptor.value(options)
      val fast = descriptor.id == "fastMode" || descriptor.id == "fast"
      if (descriptor.type == OptionType.Boolean) {
        val label = if (fast) "Fast mode" else descriptor.label
        val checked = current == OptionValue.Flag(true)
        val toggle = { value: Boolean -> change(descriptor, OptionValue.Flag(value)) }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = ready, role = Role.Switch, onValueChange = toggle)
          .padding(horizontal = 12.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
          if (fast) Icon(Bolt, colors.foreground, 16.dp)
          Txt(label, Fast.type.body.copy(fontSize = 16.sp), colors.foreground, Modifier.weight(1f))
          PickerSwitch(checked, ready)
        }
      } else {
        val choices = descriptor.options
        val index = choices.indexOfFirst { it.id == (current as? OptionValue.Text)?.text }
        OptionMenu(descriptor.label, choices.map { it.label }, index, ready, effort = descriptor.takeIf { it.isEffort && choices.size > 1 },
          options = options) { change(descriptor, OptionValue.Text(choices[it].id)) }
      }
    }
    for (descriptor in descriptors.filter { it.isEffort }) {
      key(descriptor) { descriptorRow(descriptor) }
      OptionDivider()
    }
    val canChange = !queued && ready && selection != null && modes.isNotEmpty()
    OptionMenu(PickerWords.PERMISSIONS, modes.map(PickerWords::access), modes.indexOf(target.runtime), canChange,
      value = PickerWords.access(target.runtime)) { pick(target.copy(runtime = modes[it])) }
    for (descriptor in descriptors.filterNot { it.isEffort }) {
      OptionDivider()
      key(descriptor) { descriptorRow(descriptor) }
    }
  }
}

private val Chevrons = Glyph("M6 9l6-6 6 6 M6 15l6 6 6-6")

@Composable
private fun OptionMenu(
  label: String, labels: List<String>, selected: Int, enabled: Boolean,
  value: String = labels.getOrNull(selected) ?: PickerWords.DEFAULT,
  effort: OptionDescriptor? = null, options: List<ModelOption> = emptyList(),
  icon: Glyph? = null, showValue: Boolean = true, choose: (Int) -> Unit,
) {
  var open by remember { mutableStateOf(false) }
  val colors = Fast.colors
  if (icon != null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
      .semantics { text = AnnotatedString(label); if (!showValue) stateDescription = value }
      .fastClickable(FastPressFeedback.Row, enabled) { open = true }
      .padding(horizontal = 5.dp), Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
      Icon(icon, colors.glassMuted, 18.dp)
      if (showValue) Txt(value, Fast.type.footnoteMedium, colors.foreground)
    }
  } else Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).fastClickable(FastPressFeedback.Row, enabled) { open = true }
    .padding(horizontal = 12.dp, vertical = 5.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    Layout(modifier = Modifier.weight(1f), content = {
      Txt(label, Fast.type.body.copy(fontSize = 16.sp), colors.foreground)
      Txt(value, Fast.type.body.copy(fontSize = 15.sp), colors.glassMuted)
    }) { children, constraints ->
      val loose = constraints.copy(minWidth = 0, minHeight = 0)
      val name = children[0].measure(loose)
      val choice = children[1].measure(loose)
      val stacked = name.width + choice.width + 8.dp.roundToPx() > constraints.maxWidth
      val height = if (stacked) name.height + choice.height else maxOf(name.height, choice.height)
      layout(constraints.maxWidth, height) {
        name.placeRelative(0, if (stacked) 0 else (height - name.height) / 2)
        choice.placeRelative(if (stacked) 0 else constraints.maxWidth - choice.width,
          if (stacked) name.height else (height - choice.height) / 2)
      }
    }
    Icon(Chevrons, colors.glassMuted, 12.dp)
  }
  FastMenu(open && enabled, { open = false }, fixedWidth = 276.dp) {
    fun select(index: Int) {
      open = false
      if (index != selected) choose(index)
    }
    if (effort != null) EffortControl(effort, options, enabled) { value ->
      val index = effort.options.indexOfFirst { it.id == (value as OptionValue.Text).text }
      if (index >= 0) select(index)
    }
    labels.forEachIndexed { index, text ->
      FastMenuItem(text, selected = selected == index) { select(index) }
    }
  }
}

@Composable
private fun PickerSwitch(checked: Boolean, enabled: Boolean) {
  val off = if (Fast.colors.isDark) Color(0xFF56565C) else Color(0xFFD8D8DC)
  val fraction = animateFloatAsState(if (checked) 1f else 0f, FastMotion.spec(FastMotion.CONTROL), label = "Switch")
  val opacity = if (enabled) 1f else Fast.motion.disabledAlpha
  Box(Modifier.size(51.dp, 31.dp).graphicsLayer { alpha = opacity }, contentAlignment = Alignment.Center) {
    Box(Modifier.fillMaxSize().clip(CircleShape).drawBehind {
      drawRect(lerp(off, Color(0xFF30B85F), fraction.value))
    }.padding(2.dp)) {
      Spacer(Modifier.offset { IntOffset((20.dp.toPx() * fraction.value).roundToInt(), 0) }
        .size(27.dp).background(Color.White, CircleShape))
    }
  }
}

@Composable
@NonRestartableComposable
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
    Txt(descriptor.label, Fast.type.footnoteMedium, Fast.colors.glassMuted)
    Txt(choices[step].label, Fast.type.bodyMedium, Fast.colors.foreground)
    val last = choices.lastIndex
    EffortSlider(step, last, { if (ready) dragging = it },
      Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 10.dp)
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
