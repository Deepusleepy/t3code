package dev.deepu.fast.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.theme.Fast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun ScreenTransition(
  screenKey: Any,
  popping: Boolean,
  modifier: Modifier = Modifier,
  animate: Boolean = true,
  content: @Composable () -> Unit,
) {
  val layoutDirection = LocalLayoutDirection.current
  val offset = remember(screenKey) { Animatable(if (!animate) 0f else if (popping) -FastMotion.PARALLAX else 1f) }
  LaunchedEffect(offset) { if (offset.value != 0f) offset.animateTo(0f, FastMotion.spec(FastMotion.NAV)) }
  Box(modifier.graphicsLayer {
    translationX = size.width * offset.value * if (layoutDirection == LayoutDirection.Rtl) -1 else 1
  }) { content() }
}

private class PageOwner : LifecycleOwner {
  override val lifecycle = LifecycleRegistry(this)
}

@Composable
private fun PageLayer(active: Boolean, placed: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
  val parent = LocalLifecycleOwner.current.lifecycle
  val owner = remember(parent) { PageOwner() }
  val enabled by rememberUpdatedState(active)
  fun sync() {
    owner.lifecycle.currentState = if (enabled) parent.currentState else minOf(parent.currentState, Lifecycle.State.CREATED)
  }
  DisposableEffect(owner) {
    val observer = LifecycleEventObserver { _, _ -> sync() }
    parent.addObserver(observer)
    onDispose {
      parent.removeObserver(observer)
      owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }
  }
  SideEffect { sync() }
  CompositionLocalProvider(LocalLifecycleOwner provides owner) {
    val hidden = if (active) Modifier else Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false }
    Layout({ Box(Modifier.fillMaxSize().then(modifier)) { content() } }, hidden) { children, constraints ->
      val page = children.single().measure(constraints)
      layout(page.width, page.height) { if (placed) page.place(0, 0) }
    }
  }
}

private class Slide(val front: Route, val back: Route?, position: Float) {
  val offset = Animatable(position)
  var moving by mutableStateOf(position != 0f)
  var dragging by mutableStateOf(false)

  suspend fun settle(to: Float) {
    val distance = abs(to - offset.value)
    if (distance > 0f) offset.animateTo(to, FastMotion.spec(FastMotion.settle(distance)))
    moving = false
  }
}

@Composable
internal fun ScreenStack(
  routes: List<Route>,
  pop: () -> Unit,
  showHome: Boolean,
  covered: Boolean,
  onDiscard: (String) -> Unit = {},
  content: @Composable (Route, Boolean) -> Unit,
) {
  val top = routes.last()
  val below = routes.getOrNull(routes.lastIndex - 1)
  val motion = stackMotion(routes, top, below, pop)
  val layoutDirection = LocalLayoutDirection.current
  val quick = top is Route.NewThread && (!top.full || !covered)
  val exiting = motion?.front?.takeIf { motion.moving && it.id != top.id }
  val pages = if (motion == null) routes else buildList {
    for (route in routes) {
      if (route == top || route.id == motion.back?.id && motion.moving || route == below && quick ||
        route is Route.Home && showHome || route is Route.Thread && route.ref == top.within) add(route)
    }
    if (exiting != null) add(exiting)
  }
  val retained = remember { mutableSetOf<String>() }
  SideEffect {
    retained.removeAll { id ->
      val discard = id != exiting?.id && routes.none { it.id == id }
      if (discard) onDiscard(id)
      discard
    }
    routes.forEach { retained.add(it.id) }
  }
  for (route in pages) key(route.id) {
    val active = route.id == top.id
    val front = route.id == motion?.front?.id
    val placed = active || motion?.moving == true && (front || route.id == motion.back?.id) || quick && route == below
    val plane = if (motion == null) Modifier else Modifier.graphicsLayer {
      val p = motion.offset.value
      val x = if (quick && route == below) 0f else if (front) p else if (active && !motion.moving) 0f else -FastMotion.PARALLAX * (1f - p)
      translationX = size.width * x * if (layoutDirection == LayoutDirection.Rtl) -1 else 1
    }
    PageLayer(active, placed, if (quick && active || route is Route.NewThread && !route.full) plane else plane.background(Fast.colors.screen)) {
      content(route, active)
    }
  }
}

@Composable
private fun stackMotion(routes: List<Route>, top: Route, below: Route?, pop: () -> Unit): Slide? {
  var previous by remember { mutableStateOf(top) }
  var flight by remember { mutableStateOf<Slide?>(null) }
  if (routes.size == 1 && previous.id == top.id && flight?.moving != true) {
    if (flight != null) SideEffect { flight = null }
    return null
  }
  val scope = rememberCoroutineScope()
  val reduced = scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f
  val slide = remember(top.id) {
    val current = flight
    val pushing = routes.any { it.id == previous.id }
    val front = if (pushing) top else previous
    val isSheet = front is Route.NewThread && !front.full
    when {
      previous.id == top.id || reduced || isSheet -> Slide(top, below, 0f)
      pushing -> Slide(top, previous, if (current?.moving == true && current.back?.id == previous.id) current.offset.value else 1f)
      else -> Slide(previous, top, if (current?.front?.id == previous.id) current.offset.value else 0f).apply { moving = true }
    }
  }
  SideEffect {
    previous = top
    flight = slide
  }
  val returning = slide.front.id != top.id
  LaunchedEffect(slide) {
    if (slide.moving) slide.settle(if (returning) 1f else 0f)
  }
  if (below == null) return slide
  val gesture = remember(top.id, below.id) { Slide(top, below, 0f) }
  PredictiveBackHandler { events ->
    try {
      events.collect { event ->
        if (!reduced && !(top is Route.NewThread && !top.full)) {
          if (!gesture.dragging) {
            slide.offset.stop()
            slide.moving = false
            gesture.dragging = true
            gesture.moving = true
          }
          gesture.offset.snapTo(maxOf(if (returning) 0f else slide.offset.value, event.progress))
        }
      }
      if (gesture.dragging) {
        flight = gesture
        gesture.dragging = false
      }
      pop()
    } catch (cancelled: CancellationException) {
      if (gesture.dragging) {
        gesture.dragging = false
        scope.launch {
          if (!returning) slide.offset.snapTo(0f)
          gesture.settle(0f)
        }
      }
      throw cancelled
    }
  }
  return if (gesture.moving) gesture else slide
}

@Composable
internal fun TabTransition(tab: RootTab, order: List<String>, content: @Composable (RootTab) -> Unit) {
  val reduced = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
  var previous by remember { mutableStateOf(tab) }
  var outgoing by remember { mutableStateOf<RootTab?>(null) }
  SideEffect {
    if (reduced) outgoing = null
    if (previous != tab) {
      if (!reduced) outgoing = previous
      previous = tab
    }
  }
  val old = if (reduced) null else if (previous != tab) previous else outgoing
  val pages = if (old == null) listOf(tab) else listOf(old, tab)
  for (page in pages) key(page) {
    val active = page == tab
    val modifier = if (old == null) Modifier else tabMotion(active, tab, old, order) {
      if (outgoing == old) outgoing = null
    }
    PageLayer(active, true, modifier) { content(page) }
  }
}

@Composable
private fun tabMotion(active: Boolean, tab: RootTab, from: RootTab, order: List<String>, finished: () -> Unit): Modifier {
  val layoutDirection = LocalLayoutDirection.current
  fun position(page: RootTab) = order.indexOf(page.key).takeIf { it >= 0 } ?: page.ordinal
  val direction = if (position(tab) >= position(from)) 1 else -1
  val opacity = remember { Animatable(if (active) 0.3f else 1f) }
  val shift = remember { Animatable(if (active) direction.toFloat() else 0f) }
  LaunchedEffect(active, tab) {
    val duration = if (active) FastMotion.CONTROL else FastMotion.QUICK
    val spec = FastMotion.spec<Float>(duration, exiting = !active)
    launch { shift.animateTo(if (active) 0f else -direction.toFloat(), spec) }
    opacity.animateTo(if (active) 1f else 0f, spec)
    if (active) finished()
  }
  return Modifier.graphicsLayer {
    alpha = opacity.value
    translationX = shift.value * 10.dp.toPx() * if (layoutDirection == LayoutDirection.Rtl) -1 else 1
  }
}
