package dev.deepu.fast.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastMap
import androidx.compose.ui.util.lerp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Icon
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Immutable
class NavTab(val label: String, val glyph: Glyph, val badge: Int = 0, val onClick: () -> Unit)

/** Makes the bottom bar small while the list under it scrolls down and full again on the way up. Only layout and drawing read [shrunk]. */
@Stable
class BarShrink(private val scope: CoroutineScope, private val slopPx: Float) : NestedScrollConnection {
  private val progress = Animatable(0f)
  private var travel = 0f

  /** 0 is the full bar and 1 the small one. */
  val shrunk: Float
    get() = progress.value

  override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
    val moved = consumed.y
    if (moved == 0f) return Offset.Zero
    travel = if (moved * travel < 0f) moved else travel + moved
    if (abs(travel) > slopPx) turn(if (travel < 0f) 1f else 0f)
    return Offset.Zero
  }

  private fun turn(to: Float) {
    if (progress.targetValue == to) return
    scope.launch { progress.animateTo(to, tween(SHRINK_MS)) }
  }

  private companion object {
    const val SHRINK_MS = 180
  }
}

@Composable
fun rememberBarShrink(): BarShrink {
  val scope = rememberCoroutineScope()
  val slop = with(LocalDensity.current) { 8.dp.toPx() }
  return remember(scope, slop) { BarShrink(scope, slop) }
}

private enum class Part { Tap, Icon, Label }

/** Floats over the list. Names go under the icons when all of them fit and the bar is not [shrink]ed. */
@Composable
fun BottomNav(tabs: List<NavTab>, selected: Int, shrink: BarShrink, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  val size = theme.size
  val inset = theme.space.unit
  Layout(
    content = {
      tabs.forEachIndexed { index, tab ->
        val active = index == selected
        val tint = if (active) colors.secondaryForeground else colors.headerForeground
        Box(
          Modifier
            .layoutId(Part.Tap)
            .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = tab.onClick)
            .semantics {
              contentDescription = if (tab.badge > 0) "${tab.label}, ${tab.badge} waiting" else tab.label
              this.selected = active
            }
            .then(if (active) Modifier.selectedFill(colors.navSelected) else Modifier)
        )
        Box(Modifier.layoutId(Part.Icon)) {
          Icon(tab.glyph, tint, size.icon)
          if (tab.badge > 0) Txt(
            if (tab.badge > 99) "99+" else tab.badge.toString(), theme.type.microBadge, colors.primaryForeground,
            Modifier.align(Alignment.TopEnd).offset(x = inset, y = -inset).background(colors.primary, CircleShape).padding(horizontal = inset).clearAndSetSemantics {},
            maxLines = 1,
          )
        }
        Txt(tab.label, theme.type.labelMedium, tint, Modifier.layoutId(Part.Label).clearAndSetSemantics {}, maxLines = 1)
      }
    },
    modifier = modifier.background(colors.navContainer, CircleShape).border(size.hairline, colors.border, CircleShape),
  ) { measurables, constraints ->
    val free = Constraints()
    val icons = ArrayList<Placeable>(tabs.size)
    val labels = ArrayList<Placeable>(tabs.size)
    for (measurable in measurables) {
      when (measurable.layoutId) {
        Part.Icon -> icons += measurable.measure(free)
        Part.Label -> labels += measurable.measure(free)
      }
    }
    val pad = inset.roundToPx()
    val room = (constraints.maxWidth - 2 * pad) / tabs.size
    val widest = labels.maxOf { it.width }
    val named = widest + 2 * pad <= room
    val fullTab = minOf(maxOf(size.navTab.roundToPx(), widest + 2 * pad), room)
    val smallTab = minOf(size.navTabShrunk.roundToPx(), room)
    val iconHeight = icons.first().height
    val labelHeight = labels.first().height
    val fullHeight = maxOf(size.navBar.roundToPx(), if (named) iconHeight + labelHeight + 4 * pad else 0)
    val by = shrink.shrunk
    val tabWidth = lerp(fullTab, smallTab, by)
    val height = lerp(fullHeight, size.navBarShrunk.roundToPx(), by)
    val taps = measurables.filter { it.layoutId == Part.Tap }.fastMap { it.measure(Constraints.fixed(tabWidth, height - 2 * pad)) }
    layout(tabWidth * tabs.size + 2 * pad, height) {
      val nameShows = if (named) 1f - by else 0f
      val iconTop = lerp((height - iconHeight) / 2, (height - iconHeight - labelHeight) / 2, nameShows)
      for (index in tabs.indices) {
        val left = pad + index * tabWidth
        taps[index].place(left, pad)
        icons[index].place(left + (tabWidth - icons[index].width) / 2, iconTop)
        if (nameShows > 0f) labels[index].placeWithLayer(left + (tabWidth - labels[index].width) / 2, iconTop + iconHeight) { alpha = nameShows }
      }
    }
  }
}

private fun Modifier.selectedFill(color: Color): Modifier = drawBehind { drawRoundRect(color, size = Size(size.width, size.height), cornerRadius = CornerRadius(size.height / 2)) }
