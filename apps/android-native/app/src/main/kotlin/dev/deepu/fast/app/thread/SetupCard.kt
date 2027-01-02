package dev.deepu.fast.app.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.actions.ActionWords
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.SetupStage
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.setup.StepStatus
import dev.deepu.fast.core.setup.shown
import kotlinx.coroutines.flow.map

/** Reads the host's setup reports only while it is composed. */
@Composable
fun SetupCard(core: T3Core, ref: ThreadRef, handle: ThreadHandle, setup: SetupModel, maxHeight: Dp, modifier: Modifier = Modifier) {
  val reports = remember(core, ref, handle) { core.worktreeSetup(ref, handle.model.map { it.setup }) }
  val latest by reports.collectAsStateWithLifecycle(null)
  val progress = setup.shown(latest)
  if (setup.stage == SetupStage.Started && progress == null) return
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(
    modifier
      .fillMaxWidth()
      .background(colors.card, theme.radius.cardShape)
      .border(theme.size.hairline, colors.border, theme.radius.cardShape)
      .heightIn(max = maxHeight)
      .verticalScroll(rememberScrollState())
      .padding(theme.space.cardPad),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Txt(SetupWords.title(setup, progress), type.footnoteBold, colors.foreground, maxLines = 1)
    if (progress != null) Steps(progress)
    if (setup.stage.canRetry) Retry(core, ref, setup)
  }
}

@Composable
@NonRestartableComposable
private fun Steps(progress: SetupProgress) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  for (step in progress.steps) {
    val failed = step.status == StepStatus.Failed
    Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      Txt(SetupWords.step(step), type.label, if (step.status == StepStatus.Pending) colors.foregroundTertiary else colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
      Txt(SetupWords.status(step), type.label, if (failed) colors.dangerForeground else colors.foregroundTertiary, maxLines = 1)
    }
    step.detail?.let { Txt(it, type.label, colors.foregroundTertiary, maxLines = 2) }
    if (step.status == StepStatus.Running || failed) {
      for (line in step.tail.takeLast(TAIL_LINES)) Txt(line, type.label, colors.foregroundTertiary, maxLines = 1)
    }
  }
  progress.error?.let { Txt(it, type.label, colors.dangerForeground, maxLines = 4) }
}

@Composable
private fun Retry(core: T3Core, ref: ThreadRef, setup: SetupModel) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val actions by core.actions.collectAsStateWithLifecycle()
  val asked = actions.retrySetup(ref, setup.run)
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt(asked?.let(ActionWords::line) ?: "Your message is kept. Retry sets up the workspace again and starts it.", type.label, colors.foregroundMuted, Modifier.weight(1f), maxLines = 3)
    if (asked?.phase == ActionPhase.Sending) return@Row
    Txt(
      "Retry", type.labelMedium, colors.primaryText,
      Modifier.tap { if (asked == null) core.perform(ref, ThreadCommand.RetrySetup(setup.run)) else core.retryAction(asked.id) },
      maxLines = 1,
    )
  }
}

private const val TAIL_LINES = 4
