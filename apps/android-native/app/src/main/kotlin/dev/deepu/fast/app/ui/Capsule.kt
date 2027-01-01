package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.ForceStopOffer
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.RunningWork
import dev.deepu.fast.core.present.StopControl

private const val COMMAND_WORTH_SAYING_MS = 5_000L

private fun RunningWork.isWorthSaying(nowEpochMs: Long): Boolean {
  val since = startedAtEpochMs
  return kind != RunningKind.Command || since == null || nowEpochMs - since >= COMMAND_WORTH_SAYING_MS
}

@Composable
private fun worthSaying(running: List<RunningWork>): List<RunningWork> {
  if (running.none { it.kind == RunningKind.Command && it.startedAtEpochMs != null }) return running
  val ticker = LocalTicker.current
  val shown by remember(running, ticker) { derivedStateOf { running.filter { it.isWorthSaying(ticker.now.value) } } }
  return shown
}

@Composable
fun RunCapsule(stop: StopControl?, running: List<RunningWork>, waitsForUser: Boolean, onStop: (StopControl) -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
  countComposition("RunCapsule")
  val shown = worthSaying(running)
  if (stop == null && shown.isEmpty()) return
  val theme = Fast.theme
  val colors = theme.colors
  Row(
    modifier
      .glassSurface(GlassStyle.Panel, 50.dp)
      .heightIn(min = theme.size.touch),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(
      Modifier
        .weight(1f, fill = false)
        .clickable(interactionSource = null, indication = null, enabled = shown.isNotEmpty(), onClickLabel = "Show what runs", role = Role.Button, onClick = onOpen)
        .heightIn(min = theme.size.touch)
        .padding(start = theme.space.unit * 4, end = if (stop == null) theme.space.unit * 4 else theme.space.unit),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
    ) {
      if (shown.isNotEmpty() || !waitsForUser) WorkingSpinner()
      else Dot(colors.statusAmber, theme.space.unit * 2)
      val what = remember(shown) {
        val agents = shown.count { it.kind == RunningKind.Subagent }
        val job = shown.singleOrNull { it.kind != RunningKind.Subagent }
        if (agents > 0 && !job?.label.isNullOrBlank()) {
          "${job?.label} · ${Words.runningKind(RunningKind.Subagent, agents)}"
        } else Words.running(shown)
      }
      if (!waitsForUser || what == null || stop?.isUnderWay == true) Lead(stop, waitsForUser)
      if (what != null) {
        Txt(what, theme.type.label, colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 1)
        Icon(Glyphs.ChevronUp, colors.iconMuted, theme.size.iconSmall)
      }
    }
    if (stop != null) key(stop.run, stop.leftBehind) { StopButton(stop, onStop) }
  }
}

@Composable
internal fun WorkingSpinner() {
  val color = Fast.colors.glassMuted
  val phase = remember { mutableIntStateOf(0) }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(lifecycle) {
    if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) return@LaunchedEffect
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      while (true) {
        delay(100)
        phase.intValue = (phase.intValue + 1) % 10
      }
    }
  }
  Canvas(Modifier.size(16.dp)) {
    val radius = size.minDimension / 2f
    repeat(10) { index ->
      rotate((index + phase.intValue) * 36f) {
        drawLine(color.copy(alpha = .19f + .09f * index), Offset(radius, radius * .12f),
          Offset(radius, radius * .48f), radius * .21f, StrokeCap.Round)
      }
    }
  }
}

@Composable
private fun Lead(stop: StopControl?, waitsForUser: Boolean) {
  val since = stop?.startedAtEpochMs
  val text =
    when {
      stop == null || (stop.leftBehind && !stop.isUnderWay) -> "Still running"
      stop.isUnderWay -> "Stopping"
      waitsForUser -> "Waiting for you"
      since == null -> "Working"
      else -> "Working " + Format.elapsed(since, LocalTicker.current.now.value)
    }
  Txt(text, Fast.type.labelMediumTnum, Fast.colors.foreground, maxLines = 1)
}

@Composable
private fun StopButton(stop: StopControl, onStop: (StopControl) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val waits = stop.isUnderWay
  Pressable(
    onClick = { onStop(stop) },
    modifier = Modifier.size(theme.size.touch).clip(CircleShape),
    enabled = !waits,
    fadeWhenDisabled = false,
    label = if (waits) "Stopping" else if (stop.leftBehind) "Stop all" else "Stop",
  ) {
    Box(Modifier.size(theme.size.stopCircle).background(if (waits) colors.sendDisabledFill else colors.foreground, CircleShape), contentAlignment = Alignment.Center) {
      Icon(Glyphs.Stop, if (waits) colors.sendDisabledIcon else colors.screen, theme.size.iconStatus)
    }
  }
}

@Composable
fun StopNote(stop: StopControl?, forceStop: ForceStopOffer, modifier: Modifier = Modifier) {
  val note =
    when {
      forceStop.note != null -> forceStop.note
      stop?.unresponsive == true && forceStop.ask != null -> "The agent isn't responding to Stop."
      stop?.unresponsive == true -> "The agent isn't responding to Stop. Force stop it in T3 Code on the host."
      stop?.failed() == true -> Words.phase(stop.operation!!) + ". Tap Stop to try again."
      else -> null
    } ?: return
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt(
      note, type.labelMedium, if (forceStop.note == null) colors.dangerForeground else colors.foregroundMuted,
      Modifier.weight(1f).then(forceStop.dismiss?.let { Modifier.tap(onClick = it).heightIn(min = theme.size.touch) } ?: Modifier), maxLines = 3,
    )
    forceStop.ask?.let { ask -> Txt("Force stop", type.labelMedium, colors.dangerForeground, Modifier.tap(onClick = ask).heightIn(min = theme.size.touch).padding(vertical = theme.space.unit * 2), maxLines = 1) }
  }
}

fun StopControl.failed(): Boolean = operation?.canRetry == true

@Composable
fun RunningSheet(stop: StopControl?, running: List<RunningWork>, threadOf: (RunningWork) -> ThreadRef?, warm: WarmHandles, onOpenThread: (ThreadRef) -> Unit, onStop: (StopControl) -> Unit, onClose: () -> Unit, stopAgent: (RunningWork) -> (() -> Unit)? = { null }) {
  val shown = worthSaying(running)
  Sheet(onClose) {
    val theme = Fast.theme
    val colors = theme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(if (shown.isEmpty()) "Nothing is running" else "Running now", theme.type.bodyMedium, colors.foreground, Modifier.weight(1f), maxLines = 1)
      if (stop != null) key(stop.run) { FastButton(if (stop.isUnderWay) "Stopping" else if (stop.leftBehind) "Stop all" else "Stop", ButtonTone.Secondary, onClick = { onStop(stop) }, enabled = !stop.isUnderWay) }
    }
    for (work in shown) {
      key(work.key) {
        val thread = threadOf(work)
        Row(
          Modifier.fillMaxWidth().then(if (thread != null) Modifier.opensThread(thread, warm, onOpenThread) else Modifier).heightIn(min = theme.size.touch),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
        ) {
          Icon(work.kind.glyph(), colors.icon, theme.size.icon)
          Txt(work.label ?: Words.runningKind(work.kind, 1), theme.type.body, colors.foreground, Modifier.weight(1f), maxLines = 2)
          val since = work.startedAtEpochMs
          if (work.needsUser) Txt("Needs you", theme.type.footnoteMedium, colors.warningForeground, maxLines = 1)
          else if (since != null) Txt(Format.elapsed(since, LocalTicker.current.now.value), theme.type.labelTnum, colors.foregroundMuted, maxLines = 1)
          if (work.kind == RunningKind.Subagent) stopAgent(work)?.let { FastButton("Stop agent", ButtonTone.Secondary, it) }
          if (thread != null) Icon(Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
        }
      }
    }
  }
}

private fun RunningKind.glyph(): Glyph =
  when (this) {
    RunningKind.Command -> Glyphs.Terminal
    RunningKind.Watch -> Glyphs.Eye
    RunningKind.Subagent -> Glyphs.Robot
    RunningKind.Task -> Glyphs.Clock
  }

@Composable
fun Sheet(onClose: () -> Unit, content: @Composable () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  BackHandler(onBack = onClose)
  Box(Modifier.fillMaxSize().background(colors.floatingFill.copy(alpha = SCRIM_ALPHA)).modalBarrier(onClose), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .widthIn(max = theme.size.readableMaxWidth)
        .fillMaxWidth()
        .modalBarrier()
        .background(colors.card, theme.radius.cardShape)
        .border(theme.size.hairline, colors.border, theme.radius.cardShape)
        .windowInsetsPadding(WindowInsets.navigationBars)
        .verticalScroll(rememberScrollState())
        .padding(theme.space.cardPad),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
    ) {
      content()
    }
  }
}

private const val SCRIM_ALPHA = 0.6f
