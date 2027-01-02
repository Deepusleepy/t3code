package dev.deepu.fast.app.picker

import androidx.compose.foundation.layout.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.deepu.fast.app.ui.chromeTween
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.ui.Txt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.*

internal val Bolt = Glyph("M14 2L4 14h7l-1 8 10-13h-7z", filled = true)
internal val Ultra = Glyph("M5 12l7-7 7 7 M5 19l7-7 7 7")

internal data class UsageModes(val fast: Boolean, val ultra: Boolean) {
  fun label(name: String) = listOfNotNull("Model", name, "Fast mode".takeIf { fast }, "Ultracode".takeIf { ultra }, "higher usage".takeIf { fast || ultra }).joinToString(", ")
}

internal fun ModelPick?.usageModes(row: ModelFacts?, driver: String): UsageModes {
  if (this == null || row == null || (row.slug != model && model !in row.aliases)) return UsageModes(false, false)
  val explicit = explicitOptions(row, driver)
  fun value(id: String): OptionValue? {
    val descriptor = row.descriptors.firstOrNull { it.id == id } ?: return null
    val current = explicit.lastOrNull { it.id == id }?.value ?: descriptor.currentValue
    if (descriptor.type == OptionType.Boolean) return current as? OptionValue.Flag
    val choice = descriptor.options.firstOrNull { it.id == (current as? OptionValue.Text)?.text }
      ?: descriptor.options.firstOrNull { it.isDefault }
    return choice?.let { OptionValue.Text(it.id) }
  }
  fun enabled(id: String) = value(id) == OptionValue.Flag(true)
  val tier = (value("serviceTier") as? OptionValue.Text)?.text
  val fast = tier == "fast" || tier == "priority" || enabled("fast") ||
    (enabled("fastMode") && !(driver == "codex" && row.descriptors.any { it.id == "serviceTier" }))
  return UsageModes(fast, enabled("ultracode"))
}

@Composable
@NonRestartableComposable
internal fun ModelMark(driver: String, modes: UsageModes) {
  Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(2.dp), Alignment.CenterVertically) {
    ProviderMark(driver, size = 20.dp, onGlass = LocalGlass.current.tier.capturesBackdrop)
    if (modes.fast) Icon(Bolt, Fast.colors.warningForeground, 15.dp)
    if (modes.ultra) Icon(Ultra, Fast.colors.statusIndigo, 15.dp)
  }
}

@Composable
internal fun ModelPill(driver: String, modes: UsageModes, label: String, expanded: Boolean) {
  val colors = Fast.colors
  val reveal = animateFloatAsState(if (expanded) 1f else 0f, chromeTween(160), label = "Model name")
  Row(Modifier.heightIn(min = 36.dp).background(if (expanded) colors.choice else androidx.compose.ui.graphics.Color.Transparent, CircleShape),
    verticalAlignment = Alignment.CenterVertically) {
    Txt(label, Fast.type.footnoteMedium, colors.foreground,
      Modifier.weight(1f, false).clipToBounds().layout { measurable, constraints ->
        val name = measurable.measure(constraints)
        val width = (name.width * reveal.value).roundToInt()
        layout(width, name.height) { name.placeRelative(width - name.width, 0) }
      }.padding(start = 12.dp).then(if (expanded) Modifier else Modifier.clearAndSetSemantics { }), maxLines = 1)
    Box(Modifier.widthIn(min = 44.dp), contentAlignment = Alignment.Center) {
      if (driver.isEmpty()) Icon(Glyphs.Robot, colors.foreground, 20.dp) else ModelMark(driver, modes)
    }
  }
}

internal fun nextFavorite(
  providers: List<ProviderFacts>,
  favorites: Set<ModelFavorite>,
  current: ModelPick?,
  running: Boolean,
  step: Int,
): ModelPick? {
  val choices = favorites.mapNotNull { item ->
    val provider = providers.firstOrNull { it.instanceId == item.provider && it.usable } ?: return@mapNotNull null
    if (running && provider.instanceId != current?.instanceId) return@mapNotNull null
    val row = provider.modelFor(item.model) ?: return@mapNotNull null
    if (row.isLegacy && provider.driver != "antigravity") return@mapNotNull null
    provider.pick(row, current)
  }
  if (choices.isEmpty()) return null
  val at = choices.indexOf(current)
  val start = if (at < 0 && step < 0) 0 else at
  return choices[Math.floorMod(start + step, choices.size)].takeUnless { it == current }
}
