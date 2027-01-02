package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.design.selectionTrack
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.LocalBlurBand
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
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

private val badgeOuterShape = RoundedCornerShape(11.dp)
private val badgeInnerShape = RoundedCornerShape(9.dp)

@Immutable
data class NavTab(val label: String, val glyph: Glyph, val badge: Int = 0, val selectedGlyph: Glyph = glyph, val onClick: () -> Unit)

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
  glassSurface(GlassStyle.Control, 50.dp, Fast.colors.control, stretch = stretch)
  .clip(CircleShape)

@Composable
private fun DockTab(
  tab: NavTab,
  active: Boolean,
  modifier: Modifier,
) {
  val colors = Fast.colors
  Box(
    modifier.clickable(interactionSource = null, indication = FastPressFeedback.Selection, role = Role.Tab, onClick = tab.onClick)
      .semantics {
        contentDescription = if (tab.badge > 0) "${tab.label}, ${tab.badge} waiting" else tab.label
        selected = active
      },
    contentAlignment = Alignment.Center,
  ) {
    Icon(if (active) tab.selectedGlyph else tab.glyph, if (active) colors.primaryText else colors.foreground, 23.dp)
    if (tab.badge > 0) Box(
      Modifier.offset(10.dp, (-12).dp).badgeSurface().defaultMinSize(17.dp, 17.dp).padding(horizontal = 4.dp)
        .clearAndSetSemantics {},
      contentAlignment = Alignment.Center,
    ) {
      Txt(if (tab.badge > 99) "99+" else tab.badge.toString(), Fast.type.microBadge, Color.White, maxLines = 1)
    }
  }
}

@Composable
internal fun Modifier.badgeSurface() =
  background(Fast.colors.control, badgeOuterShape).padding(2.dp)
    .background(if (Fast.colors.isDark) Color(0xFFFF605A) else Color(0xFFCF302A), badgeInnerShape)

internal fun rememberBarShrink() = G.capsulePadding

@Composable
internal fun Modifier.dockSelection(fill: Color): Modifier = background(fill, CircleShape)

@Composable
@NonRestartableComposable
internal fun NewThreadIcon(size: Dp) {
  Box {
    Icon(Glyphs.ComposeFrame, Fast.colors.foreground, size, strokeWidth = 1.65f)
    Icon(Glyphs.ComposePencil, Fast.colors.foreground, size)
  }
}

@Composable
internal fun BottomNav(tabs: List<NavTab>, selected: Int, padding: Dp, modifier: Modifier = Modifier, height: Dp = DockHeight) {
  Box(modifier.height(height).floatingControl(stretch = true)) {
    if (selected in tabs.indices) Spacer(Modifier.selectionTrack(selected, tabs.size, padding).dockSelection(Fast.colors.choice))
    Row(Modifier.fillMaxSize()) {
      tabs.forEachIndexed { index, tab ->
        key(tab.label) { DockTab(tab, index == selected, Modifier.weight(1f).fillMaxHeight()) }
      }
    }
  }
}

@Composable
internal fun FloatingDock(
  layout: TabLayout,
  tab: RootTab,
  inboxEnabled: Boolean,
  badge: Int,
  select: (RootTab) -> Unit,
  settings: () -> Unit,
  newThread: () -> Unit,
  onReselect: () -> Unit,
) {
  val currentSelect by rememberUpdatedState<(RootTab) -> Unit> { target ->
    if (target == tab) onReselect() else select(target)
  }
  val currentSettings by rememberUpdatedState<() -> Unit> { if (tab == RootTab.Settings) onReselect() else settings() }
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
  val compact = LocalConfiguration.current.screenWidthDp < 360
  val height = if (compact) G.narrowDockHeight else G.dockHeight
  val circle = if (compact) height else G.dockCircle
  val gap = if (compact) G.narrowDockGap else G.dockGap
  val sides = if (compact) G.narrowDockInset else G.dockInset
  val inset = if (compact) G.narrowCapsulePadding else G.capsulePadding
  Box(Modifier.fillMaxWidth()) {
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(Modifier.fillMaxWidth().padding(horizontal = sides).then(band), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
        if (inboxEnabled) {
          val inbox = remember(badge) { NavTab("Inbox", Glyphs.Inbox, badge, FilledInbox) { currentSelect(RootTab.Inbox) } }
          DockTab(inbox, tab == RootTab.Inbox, Modifier.size(circle).floatingControl())
        }
        val selected = if (tab == RootTab.Settings) tabs.lastIndex else destinations.indexOfFirst { it.id == tab.key }
        BottomNav(tabs, selected, inset, Modifier.weight(1f), height)
        CompositionLocalProvider(LocalBlurBand provides null) { NewThreadButton(newThread, circle) }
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
@NonRestartableComposable
private fun NewThreadButton(open: () -> Unit, size: Dp) {
  Box(
    Modifier.size(size).floatingControl().fastClickable(FastPressFeedback.Circle, onClick = open)
      .semantics { contentDescription = "New thread" },
    contentAlignment = Alignment.Center,
  ) {
    NewThreadIcon(23.dp)
  }
}
