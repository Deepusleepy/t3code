package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.dock.*
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.distinctUntilChanged

@Immutable
class NavTab(val label: String, val glyph: Glyph, val badge: Int = 0, val selectedGlyph: Glyph = glyph, val onClick: () -> Unit)

@Composable
internal fun ReportScroll(core: T3Core, list: LazyListState) {
  LaunchedEffect(core, list) {
    try {
      snapshotFlow { list.isScrollInProgress }.distinctUntilChanged().collect(core::setScrollActive)
    } finally {
      core.setScrollActive(false)
    }
  }
}

@Composable
internal fun Modifier.floatingControl(stretch: Boolean = false) =
  glassSurface(GlassStyle.Control, 50.dp, Fast.colors.dockedBarBg.copy(alpha = 1f), stretch = stretch)
  .clip(CircleShape)

@Composable
private fun DockTab(tab: NavTab, active: Boolean, modifier: Modifier) {
  val colors = Fast.colors
  Box(
    modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape)
      .clickable(interactionSource = null, indication = FastPress, role = Role.Tab, onClick = tab.onClick)
      .semantics {
        contentDescription = if (tab.badge > 0) "${tab.label}, ${tab.badge} waiting" else tab.label
        selected = active
      },
    contentAlignment = Alignment.Center,
  ) {
    Icon(if (active) tab.selectedGlyph else tab.glyph, if (active) colors.foreground else colors.dockedUnselected, 24.dp)
    if (tab.badge > 0) Txt(
      if (tab.badge > 99) "99+" else tab.badge.toString(), Fast.type.microBadge, Color.White,
      Modifier.offset(10.dp, (-10).dp).badgeSurface().padding(horizontal = 4.dp).clearAndSetSemantics {},
      maxLines = 1,
    )
  }
}

@Composable
internal fun Modifier.badgeSurface() =
  background(Color(0xFFFF3B30), CircleShape).border(1.5.dp, Fast.colors.screen, CircleShape)

internal fun rememberBarShrink() = 4.dp

@Composable
internal fun Modifier.dockSelection(fill: Color): Modifier {
  val pill = background(fill, CircleShape)
  if (!LocalGlass.current.tier.capturesBackdrop) return pill
  val rim = if (Fast.colors.isDark) {
    Brush.verticalGradient(0f to Color(0x73FFFFFF), 0.34f to Color.Transparent, 0.65f to Color.Transparent, 1f to Color(0x50FFFFFF))
  } else {
    Brush.verticalGradient(0f to Color(0xB3FFFFFF), 0.32f to Color.Transparent, 0.74f to Color.Transparent, 1f to Color(0x61FFFFFF))
  }
  return pill.border(if (Fast.colors.isDark) 1.dp else 0.5.dp, rim, CircleShape)
}

@Composable
internal fun NewThreadIcon(size: Dp) {
  Box {
    Icon(Glyphs.ComposeFrame, Fast.colors.foreground, size, strokeWidth = 1.65f)
    Icon(Glyphs.ComposePencil, Fast.colors.foreground, size)
  }
}

@Composable
internal fun BottomNav(tabs: List<NavTab>, selected: Int, padding: Dp, modifier: Modifier = Modifier) {
  Box(modifier.height(DockHeight).floatingControl(stretch = true).padding(padding)) {
    if (selected in tabs.indices) {
      val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
      val position = animateFloatAsState(selected.toFloat(), tween(160), label = "Tab")
      Box(Modifier.fillMaxHeight().fillMaxWidth(1f / tabs.size)
        .graphicsLayer { translationX = position.value * size.width * direction }
        .dockSelection(Fast.colors.foreground.copy(alpha = if (Fast.colors.isDark) 0.14f else 0.09f)))
    }
    Row(Modifier.fillMaxSize()) {
      tabs.forEachIndexed { index, tab -> DockTab(tab, index == selected, Modifier.weight(1f).fillMaxHeight()) }
    }
  }
}

@Composable
internal fun FloatingDock(
  layout: TabLayout,
  tab: RootTab,
  inboxEnabled: Boolean,
  badge: Int,
  quickComposeEnabled: Boolean,
  select: (RootTab) -> Unit,
  settings: () -> Unit,
  newThread: (Boolean) -> Unit,
  onReselect: () -> Unit,
) {
  val currentSelect by rememberUpdatedState<(RootTab) -> Unit> { target ->
    if (target == tab) onReselect() else select(target)
  }
  val currentSettings by rememberUpdatedState(settings)
  val destinations = remember(layout, tab) { dockDestinations(layout, tab) }
  var more by remember { mutableStateOf(false) }
  val tabs = remember(destinations) {
    buildList {
      for (destination in destinations) {
        if (destination == TabDestination.Settings && destinations.size == 2) {
          add(NavTab("More", Glyphs.Dots) { more = true })
        }
        add(destination.navTab({ currentSelect(it) }, { currentSettings() }))
      }
    }
  }
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val circles = if (inboxEnabled) 2 else 1
    val compact = maxWidth < 32.dp + 48.dp * tabs.size + (DockHeight + 10.dp) * circles
    val circle = if (compact) 48.dp else DockHeight
    val gap = if (compact) 4.dp else 10.dp
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(Modifier.fillMaxWidth().padding(horizontal = if (compact) 6.dp else 12.dp).then(band), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
        if (inboxEnabled) {
          val inbox = remember(badge) { NavTab("Inbox", Glyphs.Inbox, badge, FilledInbox) { currentSelect(RootTab.Inbox) } }
          DockTab(inbox, tab == RootTab.Inbox, Modifier.size(circle).floatingControl())
        }
        val selected = destinations.indexOfFirst { it.id == tab.key }
        BottomNav(tabs, selected, 4.dp, Modifier.weight(1f))
        NewThreadButton(quickComposeEnabled, newThread, circle)
      }
    }
    FastMenu(more, { more = false }) {
      for (destination in layout.moreDestinations) {
        if (destination == TabDestination.Inbox) continue
        FastMenuItem(destination.name) {
          more = false
          currentSelect(RootTab.entries.first { it.key == destination.id })
        }
      }
    }
  }
}

@Composable
private fun NewThreadButton(quick: Boolean, open: (Boolean) -> Unit, size: Dp) {
  val circle = Modifier.size(size).floatingControl()
  val drag = if (quick) {
    val threshold = with(LocalDensity.current) { 28.dp.toPx() }
    var lift by remember { mutableFloatStateOf(0f) }
    Modifier.draggable(
      rememberDraggableState { lift -= it }, Orientation.Vertical,
      onDragStarted = { lift = 0f },
      onDragStopped = { if (lift >= threshold) open(true) },
    )
  } else Modifier
  Pressable(
    onClick = { open(!quick) }, modifier = circle.then(drag), label = "New thread",
    onLongClick = if (quick) ({ open(true) }) else null,
    longClickLabel = if (quick) "Hold or swipe up for the full page" else null,
  ) { NewThreadIcon(24.dp) }
}
