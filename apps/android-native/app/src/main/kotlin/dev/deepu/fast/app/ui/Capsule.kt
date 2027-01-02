package dev.deepu.fast.app.ui

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import dev.deepu.fast.app.actions.ForceStopOffer
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.settings.SettingDivider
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
internal fun BackgroundWork(stop: StopControl?, running: List<RunningWork>, onStop: (StopControl) -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
  val shown = worthSaying(running)
  if (stop == null && shown.none { it.kind == RunningKind.Subagent || it.kind == RunningKind.Task || it.kind == RunningKind.Watch }) return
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
      WorkingSpinner()
      val what = remember(shown) {
        val agents = shown.count { it.kind == RunningKind.Subagent }
        val job = shown.singleOrNull { it.kind != RunningKind.Subagent }
        if (agents > 0 && !job?.label.isNullOrBlank()) {
          "${job?.label} · ${Words.runningKind(RunningKind.Subagent, agents)}"
        } else Words.running(shown)
      }
      if (stop != null) Txt(if (stop.isUnderWay) "Stopping" else "Still running", theme.type.labelMedium, colors.foreground)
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
@NonRestartableComposable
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
@NonRestartableComposable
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
@NonRestartableComposable
fun RunningSheet(stop: StopControl?, running: List<RunningWork>, threadOf: (RunningWork) -> ThreadRef?, warm: WarmHandles, onOpenThread: (ThreadRef) -> Unit, onStop: (StopControl) -> Unit, onClose: () -> Unit, stopAgent: (RunningWork) -> (() -> Unit)? = { null }) {
  Sheet(onClose) { dismiss ->
    val theme = Fast.theme
    val colors = theme.colors
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = theme.size.touch),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        Modifier.weight(1f).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Txt(if (running.isEmpty() && stop == null) "Nothing is running" else "Running now",
          theme.type.secondaryHeader, colors.foreground, Modifier.weight(1f, fill = false), maxLines = 2)
        if (running.isNotEmpty()) {
          Txt(running.size.toString(), theme.type.labelTnum, colors.foregroundMuted,
            Modifier.background(colors.cardAlt, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp), maxLines = 1)
        }
      }
      if (stop == null) {
        IconButton(Glyphs.Close, "Close", dismiss, tint = colors.iconMuted)
      } else key(stop.run) {
        FastButton(if (stop.isUnderWay) "Stopping" else if (stop.leftBehind) "Stop all" else "Stop",
          ButtonTone.Secondary, onClick = { onStop(stop) }, enabled = !stop.isUnderWay)
      }
    }
    if (running.isNotEmpty()) {
      LazyColumn(
        Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)
          .clip(theme.radius.cardShape).background(colors.cardAlt),
      ) {
        itemsIndexed(running, key = { _, work -> work.key }) { index, work ->
          if (index > 0) SettingDivider()
          val thread = threadOf(work)
          val stopWork = if (work.kind == RunningKind.Subagent) stopAgent(work) else null
          Row(
            Modifier.fillMaxWidth()
              .then(if (thread != null) Modifier.opensThread(thread, warm, onOpenThread) else Modifier)
              .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
              Txt(work.label?.takeIf { it.isNotBlank() } ?: work.kind.name, theme.type.bodyMedium, colors.foreground, maxLines = 2)
              WorkMetadata(work)
            }
            if (stopWork != null) {
              Pressable(stopWork, Modifier.size(theme.size.touch).clip(CircleShape), label = "Stop agent") {
                Box(Modifier.size(36.dp).background(colors.danger, CircleShape), contentAlignment = Alignment.Center) {
                  Icon(Glyphs.Stop, colors.dangerForeground, 20.dp)
                }
              }
            }
            if (thread != null) Icon(Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
          }
        }
      }
    }
  }
}

@Composable
private fun WorkMetadata(work: RunningWork) {
  val colors = Fast.colors
  val tint = if (work.needsUser) colors.warningForeground else colors.foregroundMuted
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
    Icon(work.kind.glyph(), tint, 15.dp)
    Txt(if (work.needsUser) "Needs you" else if (work.label.isNullOrBlank()) "Running" else work.kind.name,
      Fast.type.label, tint, maxLines = 1)
    work.startedAtEpochMs?.let { since ->
      Txt("·  " + Format.elapsed(since, LocalTicker.current.now.value), Fast.type.labelTnum, colors.foregroundMuted, maxLines = 1)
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
fun Sheet(onClose: () -> Unit, content: @Composable (dismiss: () -> Unit) -> Unit) {
  var visible by remember { mutableStateOf(true) }
  val close by rememberUpdatedState(onClose)
  val dismiss = { visible = false }
  FastSheet(
    visible, dismiss,
    Modifier.layout { measurable, constraints ->
      val maxHeight = (constraints.maxHeight * 0.78f).toInt()
      val clearance = maxOf(24.dp.roundToPx(), constraints.maxHeight - maxHeight)
      val sheet = measurable.measure(constraints.copy(maxHeight = (constraints.maxHeight - clearance).coerceAtLeast(0)))
      layout(sheet.width, sheet.height) { sheet.place(0, 0) }
    },
  ) {
    DisposableEffect(Unit) {
      onDispose { if (!visible) close() }
    }
    Column(Modifier.padding(bottom = 16.dp)) { content(dismiss) }
  }
}
