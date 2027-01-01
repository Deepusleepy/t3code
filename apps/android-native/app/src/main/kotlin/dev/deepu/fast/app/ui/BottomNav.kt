package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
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
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.deepu.fast.app.design.PressInput
import dev.deepu.fast.app.design.PressTakeover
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
private fun DockTab(
  tab: NavTab,
  active: Boolean,
  modifier: Modifier,
  visual: Modifier = Modifier,
  shift: (() -> Float)? = null,
) {
  val colors = Fast.colors
  val presses = remember { MutableInteractionSource() }
  Box(
    modifier.clickable(interactionSource = presses, indication = null, role = Role.Tab, onClick = tab.onClick)
      .semantics {
        contentDescription = if (tab.badge > 0) "${tab.label}, ${tab.badge} waiting" else tab.label
        selected = active
      },
    contentAlignment = Alignment.Center,
  ) {
    Box(Modifier.matchParentSize().then(visual), contentAlignment = Alignment.Center) {
      if (active && shift != null) Box(Modifier.fillMaxSize()
        .graphicsLayer { translationX = shift() * size.width }.dockSelection(colors.choice))
      Box(Modifier.fillMaxSize().clip(CircleShape).indication(presses, FastPressFeedback.Dock))
      Icon(if (active) tab.selectedGlyph else tab.glyph, if (active) colors.primaryText else colors.foreground, 23.dp)
    }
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
  background(Fast.colors.control, RoundedCornerShape(11.dp)).padding(2.dp)
    .background(if (Fast.colors.isDark) Color(0xFFFF605A) else Color(0xFFCF302A), RoundedCornerShape(9.dp))

internal fun rememberBarShrink() = G.capsulePadding

@Composable
internal fun Modifier.dockSelection(fill: Color): Modifier = background(fill, CircleShape)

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
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val position = if (selected in tabs.indices) animateFloatAsState(
      selected.toFloat(), FastMotion.spec(FastMotion.CONTROL), label = "Tab",
    ) else null
    Row(Modifier.fillMaxSize()) {
      tabs.forEachIndexed { index, tab ->
        val inset = padding / tabs.size
        val visual = Modifier.padding(horizontal = inset, vertical = padding).offset(x = inset * (tabs.lastIndex - 2 * index))
        DockTab(tab, index == selected, Modifier.weight(1f).fillMaxHeight(), visual) {
          ((position?.value ?: index.toFloat()) - index) * direction
        }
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
    val height = if (compact) G.narrowDockHeight else G.dockHeight
    val circle = if (compact) 50.dp else G.dockCircle
    val gap = if (compact) G.narrowDockGap else G.dockGap
    val sides = if (compact) G.narrowDockInset else minOf(G.rootInset, ((maxWidth - circle * 2 - gap * 2 - 48.dp * tabs.size) / 2).coerceAtLeast(G.narrowDockInset))
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(Modifier.fillMaxWidth().padding(horizontal = sides).then(band), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
        if (inboxEnabled) {
          val inbox = remember(badge) { NavTab("Inbox", Glyphs.Inbox, badge, FilledInbox) { currentSelect(RootTab.Inbox) } }
          DockTab(inbox, tab == RootTab.Inbox, Modifier.size(circle).floatingControl())
        }
        val selected = if (tab == RootTab.Inbox) -1 else if (tabs.size > destinations.size && tab != RootTab.Chats) {
          if (tab == RootTab.Settings) tabs.lastIndex else 1
        } else destinations.indexOfFirst { it.id == tab.key }
        BottomNav(tabs, selected, G.capsulePadding, Modifier.weight(1f), height)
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
  val presses = remember { MutableInteractionSource() }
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
              presses.tryEmit(PressTakeover)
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
      .floatingControl().then(PressInput)
      .clickable(presses, FastPressFeedback.Dock, role = Role.Button) { current(!quick) }
      .semantics {
        contentDescription = "New thread"
        if (quick) onLongClick("Open full screen") { current(true); true }
      }, contentAlignment = Alignment.Center) {
      NewThreadIcon(24.dp)
    }
  }
}
