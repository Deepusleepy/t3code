package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
  glassSurface(GlassStyle.Control, 50.dp, Fast.colors.control, stretch = stretch)
  .clip(CircleShape)

@Composable
private fun DockTab(tab: NavTab, active: Boolean, modifier: Modifier) {
  val colors = Fast.colors
  Box(
    modifier.clip(CircleShape)
      .clickable(interactionSource = null, indication = FastPressFeedback.Circle, role = Role.Tab, onClick = tab.onClick)
      .semantics {
        contentDescription = if (tab.badge > 0) "${tab.label}, ${tab.badge} waiting" else tab.label
        selected = active
      },
    contentAlignment = Alignment.Center,
  ) {
    Icon(if (active) tab.selectedGlyph else tab.glyph, if (active) colors.primaryText else colors.foreground, 23.dp)
    if (tab.badge > 0) Txt(
      if (tab.badge > 99) "99+" else tab.badge.toString(), Fast.type.microBadge, Color.White,
      Modifier.offset(10.dp, (-14).dp).badgeSurface().defaultMinSize(20.dp, 20.dp).padding(horizontal = 6.dp, vertical = 3.dp).clearAndSetSemantics {},
      maxLines = 1,
    )
  }
}

@Composable
internal fun Modifier.badgeSurface() =
  background(Fast.colors.dangerForeground, CircleShape).border(2.dp, Fast.colors.control, CircleShape)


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
internal fun BottomNav(tabs: List<NavTab>, selected: Int, padding: Dp, modifier: Modifier = Modifier, height: Dp = DockHeight) {
  Box(modifier.height(height).floatingControl(stretch = true)) {
    if (selected in tabs.indices) {
      val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
      val position = animateFloatAsState(selected.toFloat(), FastMotion.spec(FastMotion.CONTROL), label = "Tab")
      Box(Modifier.fillMaxSize().padding(padding)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(1f / tabs.size)
          .graphicsLayer { translationX = position.value * size.width * direction }
          .dockSelection(Fast.colors.foreground.copy(alpha = if (Fast.colors.isDark) 0.10f else 0.065f)))
      }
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
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val compact = maxWidth <= 340.dp
    val circle = if (compact) G.narrowDockHeight else G.dockHeight
    val gap = if (maxWidth < 322.dp) 4.dp else if (compact) G.narrowDockGap else G.dockGap
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(Modifier.fillMaxWidth().padding(horizontal = if (compact) G.narrowDockInset else G.rootInset).then(band), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
        if (inboxEnabled) {
          val inbox = remember(badge) { NavTab("Inbox", Glyphs.Inbox, badge, FilledInbox) { currentSelect(RootTab.Inbox) } }
          DockTab(inbox, tab == RootTab.Inbox, Modifier.size(circle).floatingControl())
        }
        val selected = if (tab == RootTab.Inbox) -1 else if (tabs.size > destinations.size && tab != RootTab.Chats) {
          if (tab == RootTab.Settings) tabs.lastIndex else 1
        } else destinations.indexOfFirst { it.id == tab.key }
        BottomNav(tabs, selected, G.capsulePadding, Modifier.weight(1f), circle)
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
  val current by rememberUpdatedState(open)
  val lift = remember(quick) { mutableFloatStateOf(0f) }
  val ready = remember(quick) { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val drag = if (!quick) Modifier else Modifier
    .pointerInput(Unit) {
      val threshold = 76.dp.toPx()
      val slop = 8.dp.toPx()
      var returning: kotlinx.coroutines.Job? = null
      awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        returning?.cancel()
        lift.floatValue = 0f
        var dragging = false
        var held = false
        try {
          while (true) {
            val event = if (dragging || held) awaitPointerEvent(PointerEventPass.Initial) else {
              val remaining = 450L - (currentEvent.changes.first().uptimeMillis - down.uptimeMillis)
              withTimeoutOrNull(remaining) { awaitPointerEvent(PointerEventPass.Initial) }
            }
            if (event == null) {
              held = true
              current(true)
              continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (change.isConsumed || event.changes.size > 1) break
            val delta = down.position - change.position
            if (!held && delta.getDistance() >= slop) dragging = true
            if (held || dragging) change.consume()
            if (dragging) {
              val dy = delta.y.coerceAtLeast(0f)
              lift.floatValue = minOf(dy, threshold) + (dy - threshold).coerceAtLeast(0f) * 0.22f
              ready.value = dy >= threshold && kotlin.math.abs(delta.x) < dy
            }
            if (!change.pressed) {
              if (dragging && ready.value) current(true)
              break
            }
          }
        } finally {
          ready.value = false
          if (lift.floatValue > 0f) returning = scope.launch {
            animate(lift.floatValue, 0f, animationSpec = FastMotion.spec(FastMotion.CONTROL)) { value, _ -> lift.floatValue = value }
          }
        }
      }
    }
  Box(Modifier.size(size).then(drag)) {
    if (quick && remember(lift) { derivedStateOf { lift.floatValue > 0f } }.value) {
      Box(Modifier.align(Alignment.CenterEnd).wrapContentWidth(Alignment.End, unbounded = true)
        .padding(end = size + 8.dp).graphicsLayer {
          translationY = -lift.floatValue
          alpha = ((lift.floatValue - 8.dp.toPx()) / 26.dp.toPx()).coerceIn(0f, 1f)
        }.background(Fast.colors.control, CircleShape).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Txt(if (ready.value) "Release for full screen" else "Full screen", Fast.type.labelMedium, Fast.colors.foreground)
      }
    }
    Box(Modifier.fillMaxSize().graphicsLayer { translationY = -lift.floatValue }
      .floatingControl().fastClickable(FastPressFeedback.Circle) { current(!quick) }
      .semantics {
        contentDescription = "New thread"
        if (quick) onLongClick("Open full screen") { current(true); true }
      }, contentAlignment = Alignment.Center) {
      NewThreadIcon(24.dp)
    }
  }
}
