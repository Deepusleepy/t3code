package dev.deepu.fast.app.actions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay

class Issued(val id: ActionId, val ref: ThreadRef, val command: ThreadCommand, val title: String?)

/** The last action this screen asked for, so its success can say so and offer the way back. */
@Stable
class ActionNotes(private val core: T3Core) {
  var issued by mutableStateOf<Issued?>(null)
    private set

  fun perform(ref: ThreadRef, command: ThreadCommand, title: String?) {
    val id = core.perform(ref, command) ?: return
    issued = Issued(id, ref, command, title)
  }

  fun dismiss(id: ActionId) {
    core.dismissAction(id)
    if (issued?.id == id) issued = null
  }

  fun forget(note: Issued) {
    if (issued === note) issued = null
  }
}

@Composable
fun ActionBar(core: T3Core, notes: ActionNotes, modifier: Modifier = Modifier) {
  val model by core.actions.collectAsStateWithLifecycle()
  val newest = model.actions.lastOrNull()
  val issued = notes.issued
  if (newest != null) {
    val phase = newest.phase
    Bar(ActionWords.line(newest), modifier) {
      if (phase is ActionPhase.Failed) {
        if (phase.reason != ActionFailure.Unsupported) BarButton("Retry") { core.retryAction(newest.id) }
        BarButton("Dismiss") { notes.dismiss(newest.id) }
      }
      if (phase is ActionPhase.Stopped) BarButton("OK") { notes.dismiss(newest.id) }
    }
    return
  }
  if (issued == null || model.of(issued.id) != null) return
  LaunchedEffect(issued) {
    delay(DONE_SHOWN_MS)
    notes.forget(issued)
  }
  Bar(ActionWords.done(issued.command, issued.title), modifier) {
    val back =
      when (issued.command) {
        ThreadCommand.Archive -> ThreadCommand.Unarchive
        ThreadCommand.Unarchive -> ThreadCommand.Archive
        else -> null
      }
    if (back != null) BarButton("Undo") { notes.perform(issued.ref, back, issued.title) }
  }
}

@Composable
private fun Bar(text: String, modifier: Modifier, buttons: @Composable () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  Row(
    modifier
      .widthIn(max = theme.size.readableMaxWidth)
      .fillMaxWidth()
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
private fun BarButton(label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(label, theme.type.footnoteBold, theme.colors.primaryText, Modifier.tap(onClick = onClick).padding(vertical = theme.space.unit * 2), maxLines = 1)
}

private const val DONE_SHOWN_MS = 4_000L
