package dev.deepu.fast.app.picker

import androidx.compose.foundation.horizontalScroll
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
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
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.picker.RunSettings

@Composable
internal fun OptionsStrip(
  descriptors: List<OptionDescriptor>,
  options: List<ModelOption>,
  runtime: RuntimeMode,
  accessReady: Boolean,
  open: () -> Unit,
) {
  val colors = Fast.colors
  Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
      @Composable
      fun chip(label: String, value: String, enabled: Boolean = true) {
        Row(Modifier.height(48.dp).clip(CircleShape).fastClickable(FastPressFeedback.Row, enabled, open)
          .padding(vertical = 6.dp).background(colors.choice, CircleShape).padding(horizontal = 8.dp),
          Arrangement.spacedBy(3.dp), Alignment.CenterVertically) {
          Txt(label, Fast.type.caption, colors.glassMuted, maxLines = 1)
          Txt(value, Fast.type.footnoteMedium, colors.foreground, maxLines = 1)
        }
      }
      @Composable
      fun summary(option: OptionDescriptor) {
        val value = option.value(options)
        val label = when (value) {
          is OptionValue.Flag -> if (value.enabled) "On" else "Off"
          is OptionValue.Text -> option.options.firstOrNull { it.id == value.text }?.label ?: value.text
          null -> if (option.type == OptionType.Boolean) "Off" else PickerWords.DEFAULT
        }
        chip(option.label, label)
      }
      descriptors.filter { it.isEffort }.forEach { summary(it) }
      chip(PickerWords.PERMISSIONS, PickerWords.access(runtime), accessReady)
      descriptors.filterNot { it.isEffort }.forEach { summary(it) }
    }
    Row(Modifier.height(48.dp).clip(CircleShape).fastClickable(FastPressFeedback.Row, onClick = open)
      .padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt(PickerWords.OPTIONS, Fast.type.footnoteMedium, colors.foreground, maxLines = 1)
      Icon(Glyphs.ChevronRight, colors.glassMuted, 16.dp)
    }
  }
}

private fun OptionDescriptor.value(options: List<ModelOption>) =
  options.lastOrNull { it.id == id }?.value ?: currentValue
    ?: this.options.firstOrNull { it.isDefault }?.let { OptionValue.Text(it.id) }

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
  val effort = descriptors.firstOrNull { it.isEffort && it.options.size > 1 }
  fun change(descriptor: OptionDescriptor, value: OptionValue) {
    if (!ready || selection == null) return
    val next = options.filterNot { it.id == descriptor.id } + ModelOption(descriptor.id, value)
    pick(target.copy(model = selection.copy(options = next)))
  }
  Column(Modifier.fillMaxWidth().clip(OptionShape).background(colors.foreground.copy(alpha = .045f))
    .verticalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (effort != null) {
      key(effort) { EffortControl(effort, options, ready) { change(effort, it) } }
      OptionDivider()
    }
    Txt(PickerWords.PERMISSIONS, Fast.type.footnoteMedium, colors.glassMuted)
    val canChange = !queued && ready && selection != null && modes.isNotEmpty()
    val access = if (queued || modes.isEmpty()) listOf(target.runtime) else modes
    InlineChoices(access.map(PickerWords::access), access.indexOf(target.runtime), canChange) {
      pick(target.copy(runtime = access[it]))
    }
    for (descriptor in descriptors) {
      if (descriptor == effort) continue
      OptionDivider()
      val current = descriptor.value(options)
      if (descriptor.type == OptionType.Boolean) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Txt(descriptor.label, Fast.type.body, colors.foreground, Modifier.weight(1f))
          PickerSwitch(current == OptionValue.Flag(true), { change(descriptor, OptionValue.Flag(it)) },
            Modifier.semantics { contentDescription = descriptor.label }, enabled = ready)
        }
      } else {
        Txt(descriptor.label, Fast.type.footnoteMedium, colors.glassMuted)
        val choices = descriptor.options
        val index = choices.indexOfFirst { it.id == (current as? OptionValue.Text)?.text }
        InlineChoices(choices.map { it.label }, index, ready) { change(descriptor, OptionValue.Text(choices[it].id)) }
      }
    }
  }
}

@Composable
private fun InlineChoices(labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
  Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) {
    labels.forEachIndexed { index, label ->
      val chosen = index == selected
      Box(Modifier.heightIn(min = 48.dp).pickerChoice(chosen, enabled) { if (!chosen) choose(index) }
        .padding(horizontal = 13.dp), contentAlignment = Alignment.Center) {
        Txt(label, if (chosen) Fast.type.bodyMedium else Fast.type.body, Fast.colors.foreground)
      }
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
    Txt(descriptor.label, Fast.type.footnoteMedium, Fast.colors.glassMuted)
    InlineChoices(choices.map { it.label }, step, ready) { select(it) }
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
