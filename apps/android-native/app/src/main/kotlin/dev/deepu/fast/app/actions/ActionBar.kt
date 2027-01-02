package dev.deepu.fast.app.actions

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ActionState
import dev.deepu.fast.core.actions.ActionsModel
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay

/** One line about the newest thing done to a thread, with its Undo, or about what did not go through. [only] narrows it to one thread. */
@Composable
fun ActionBar(core: T3Core, modifier: Modifier = Modifier, only: ThreadRef? = null, onArchived: (() -> Unit)? = null) {
  val model by core.actions.collectAsStateWithLifecycle()
  val done = model.done?.takeIf { only == null || it.ref == only }
  if (done != null) {
    val context = LocalContext.current
    val words =
      remember(done, model.of(done.id)?.phase) {
        val until = (done.command as? ThreadCommand.Snooze)?.let { SnoozeTimes(System.currentTimeMillis(), DateFormat.is24HourFormat(context)).until(it.untilEpochMs) }
        ActionWords.done(done.command, done.title, until, waits = model.of(done.id)?.phase == ActionPhase.Waiting)
      }
    HideAfterReading(core, done.id, hasButton = done.canUndo)
    Bar(words, modifier) {
      if (done.command == ThreadCommand.Archive && onArchived != null) IconButton(Glyphs.Archive, "Archived threads", onArchived)
      if (done.canUndo) BarButton("Undo") { core.undo(done.id) }
    }
    return
  }
  val action = model.worded(only).lastOrNull() ?: return
  val phase = action.phase
  if (phase is ActionPhase.Failed && phase.reason.isOnThePhone) HideAfterReading(core, action.id, hasButton = false)
  Bar(ActionWords.line(action), modifier) {
    if (phase is ActionPhase.Failed && !phase.reason.isOnThePhone) {
      if (phase.reason != ActionFailure.Unsupported && phase.reason != ActionFailure.MovedOn) BarButton("Retry") { core.retryAction(action.id) }
      BarButton("Dismiss") { core.dismissAction(action.id) }
    }
    if (phase is ActionPhase.Stopped) BarButton("OK") { core.dismissAction(action.id) }
  }
}

private fun ActionsModel.worded(only: ThreadRef?): List<ActionState> = actions.filter { (only == null || it.ref == only) && it.needsWords(inThread = only != null) }

/** All that [ActionBar] has to say outside a thread. It says the first. */
internal fun ActionsModel.told(): List<ActionId> = listOfNotNull(done?.id) + worded(only = null).map { it.id }.asReversed()

/** A row already shows what moves it. The open thread has its own place for its runs. */
private fun ActionState.needsWords(inThread: Boolean): Boolean {
  val aboutARun = command is ThreadCommand.ForceStop || command is ThreadCommand.RetrySetup
  return if (aboutARun) !inThread else !isUnderWay || command == ThreadCommand.Delete
}

/** Nothing was sent and nothing moved, so there is nothing to retry or to clear away. */
private val ActionFailure.isOnThePhone: Boolean
  get() =
    when (this) {
      ActionFailure.Working, ActionFailure.AsksYou, ActionFailure.GuestWaits, ActionFailure.SubagentsWorking, ActionFailure.Unsent, ActionFailure.TimePassed -> true
      else -> false
    }

@Composable
private fun HideAfterReading(core: T3Core, id: ActionId, hasButton: Boolean) {
  val accessibility = LocalAccessibilityManager.current
  LaunchedEffect(id) {
    delay(accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MS, containsText = true, containsControls = hasButton) ?: SHOWN_MS)
    core.dismissAction(id)
  }
}

@Composable
@NonRestartableComposable
internal fun Bar(text: String, modifier: Modifier, buttons: @Composable () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  Row(
    modifier
      .widthIn(max = theme.size.readableMaxWidth)
      .fillMaxWidth()
      .semantics { liveRegion = LiveRegionMode.Polite }
      .background(colors.card, theme.radius.cardShape)
      .border(theme.size.hairline, colors.border, theme.radius.cardShape)
      .heightIn(min = theme.size.touch)
      .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4),
  ) {
    Txt(text, theme.type.footnote, colors.foreground, Modifier.weight(1f), maxLines = 3)
    buttons()
  }
}

@Composable
@NonRestartableComposable
internal fun BarButton(label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(label, theme.type.footnoteBold, theme.colors.primaryText, Modifier.clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick).padding(vertical = theme.space.unit * 3), maxLines = 1)
}

private const val SHOWN_MS = 5_000L
