package dev.deepu.fast.app.actions

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.FastPress
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand

enum class MenuStep { Choose, Snooze, Rename, ConfirmLead, ConfirmArchive, ConfirmDelete }

/** Everything a person can do to one thread, as it was when the menu opened. [choices] is null for a thread the list does not hold, such as an [archived] one. */
@Composable
fun RowMenu(
  title: String,
  name: String?,
  choices: ThreadChoices?,
  onPick: (ThreadCommand) -> Unit,
  onClose: () -> Unit,
  archived: Boolean = false,
  first: MenuStep = MenuStep.Choose,
  changes: Boolean = true,
  onFiles: (() -> Unit)? = null,
  onChanges: (() -> Unit)? = null,
  changesAvailable: Boolean = true,
  onGroup: (() -> Unit)? = null,
  onHandoff: (() -> Unit)? = null,
  onSelect: (() -> Unit)? = null,
) {
  val theme = Fast.theme
  val colors = theme.colors
  var step by rememberSaveable(first) { mutableStateOf(first) }
  val context = LocalContext.current
  ThreadSheet(onClose) { sheet ->
    fun pick(command: ThreadCommand) = sheet.finish { onPick(command) }
    fun moveTo(next: MenuStep) {
      if (sheet.open) step = next
    }
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(if (step == MenuStep.Snooze) "Snooze “$title”" else title, theme.type.bodyMedium, colors.foreground, Modifier.weight(1f), maxLines = 2)
        if (step == MenuStep.Choose) {
          IconButton(Glyphs.Copy, "Copy title", {
            if (sheet.open) {
              sheet.dismiss()
              copyToClipboard(context, title)
            }
          }, tint = colors.iconMuted, iconSize = theme.size.iconSmall)
        }
      }
      when (step) {
        MenuStep.Choose ->
          ThreadChoicesMenu(choices, ::pick, ::moveTo, sheet::finish, archived, changes, onFiles, onChanges,
            changesAvailable, onGroup, onHandoff, onSelect)
        MenuStep.Snooze -> {
          if (choices?.snoozeHides == true) Txt("What it asks of you stays out of sight until then.", theme.type.footnote, colors.foregroundMuted)
          val times = remember { SnoozeTimes(System.currentTimeMillis(), DateFormat.is24HourFormat(context)) }
          Column {
            for (time in times.choices) MenuButton(Glyphs.Clock, time.label, time.wakes) { pick(ThreadCommand.Snooze(time.untilEpochMs)) }
            MenuButton(Glyphs.Pencil, "Pick a time…") {
              if (sheet.open) pickTime(context, System.currentTimeMillis()) { pick(ThreadCommand.Snooze(it)) }
            }
          }
        }
        MenuStep.Rename -> {
          val field = rememberTextFieldState(name.orEmpty())
          BasicTextField(
            state = field,
            enabled = sheet.open,
            modifier =
              Modifier
                .fillMaxWidth()
                .background(colors.composerSurface, theme.radius.fieldShape)
                .border(theme.size.hairline, colors.composerBorder, theme.radius.fieldShape)
                .heightIn(min = theme.size.touch)
                .padding(horizontal = theme.space.unit * 3, vertical = theme.space.unit * 2),
            textStyle = theme.composerTextStyle,
            cursorBrush = theme.cursorBrush,
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            onKeyboardAction = { pick(ThreadCommand.Rename(field.text.toString())) },
          )
          Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
            FastButton("Save", ButtonTone.Primary, onClick = { pick(ThreadCommand.Rename(field.text.toString())) })
            FastButton("Cancel", ButtonTone.Secondary, onClick = sheet::dismiss)
          }
        }
        MenuStep.ConfirmLead -> if (choices != null) Confirm(ActionWords.settling(choices.leadStakes), leadLabel(choices.lead), ButtonTone.Primary, sheet::dismiss) { pick(choices.lead) }
        MenuStep.ConfirmArchive -> if (choices != null) Confirm(ActionWords.archiving(choices.archiveStakes), "Archive", ButtonTone.Primary, sheet::dismiss) { pick(ThreadCommand.Archive) }
        MenuStep.ConfirmDelete -> Confirm(ActionWords.deleting(choices?.deleteStakes.orEmpty()), "Delete", ButtonTone.Danger, sheet::dismiss) { pick(ThreadCommand.Delete) }
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun ThreadChoicesMenu(
  choices: ThreadChoices?,
  pick: (ThreadCommand) -> Unit,
  moveTo: (MenuStep) -> Unit,
  finish: (() -> Unit) -> Unit,
  archived: Boolean = false,
  changes: Boolean = true,
  onFiles: (() -> Unit)? = null,
  onChanges: (() -> Unit)? = null,
  changesAvailable: Boolean = true,
  onGroup: (() -> Unit)? = null,
  onHandoff: (() -> Unit)? = null,
  onSelect: (() -> Unit)? = null,
) {
  Column {
    if (onSelect != null) MenuButton(Glyphs.CheckCircle, "Select threads") { finish(onSelect) }
    if (onGroup != null) MenuButton(Glyphs.Folder, "Thread group") { finish(onGroup) }
    if (onHandoff != null) MenuButton(Glyphs.Link, "Hand off to another computer") { finish(onHandoff) }
    if (onFiles != null) MenuButton(Glyphs.Folder, "Files", onClick = { finish(onFiles) })
    if (onChanges != null) MenuButton(Glyphs.Changes, "Changes", enabled = changesAvailable, onClick = { finish(onChanges) })
    if (choices != null) {
      if (choices.pin == ThreadCommand.Pin) MenuButton(Glyphs.Pin, "Pin") { pick(ThreadCommand.Pin) } else MenuButton(Glyphs.Pin, "Unpin") { pick(ThreadCommand.Unpin) }
      if (choices.snooze) MenuButton(Glyphs.Clock, "Snooze…", ActionWords.block(choices.snoozeBlock), enabled = choices.snoozeBlock == null) { moveTo(MenuStep.Snooze) }
      val leadAsks = choices.leadBlock == null && choices.leadStakes.isNotEmpty()
      MenuButton(leadGlyph(choices.lead), leadLabel(choices.lead) + if (leadAsks) "…" else "", ActionWords.block(choices.leadBlock), enabled = choices.leadBlock == null) {
        if (leadAsks) moveTo(MenuStep.ConfirmLead) else pick(choices.lead)
      }
    }
    if (archived) MenuButton(Glyphs.ArrowBackUp, "Restore to the list") { pick(ThreadCommand.Unarchive) }
    if (choices != null) {
      val asks = choices.archiveBlock == null && choices.archiveStakes.isNotEmpty()
      MenuButton(Glyphs.Archive, if (asks) "Archive…" else "Archive", ActionWords.block(choices.archiveBlock), enabled = choices.archiveBlock == null) {
        if (asks) moveTo(MenuStep.ConfirmArchive) else pick(ThreadCommand.Archive)
      }
    }
    if (changes) MenuButton(Glyphs.Pencil, "Rename") { moveTo(MenuStep.Rename) }
    if (choices != null) {
      choices.markSeen?.let { command -> MenuButton(Glyphs.Check, "Mark seen") { pick(command) } }
      if (choices.markUnread) MenuButton(Glyphs.Mail, "Mark unread") { pick(ThreadCommand.MarkUnread) }
    }
    if (changes) MenuButton(Glyphs.Trash, "Delete…", danger = true) { moveTo(MenuStep.ConfirmDelete) }
  }
}

@Composable
@NonRestartableComposable
private fun Confirm(sentences: List<String>, label: String, tone: ButtonTone, onClose: () -> Unit, onConfirm: () -> Unit) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit)) { for (sentence in sentences) Txt(sentence, theme.type.footnote, theme.colors.foregroundMuted) }
  Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    FastButton(label, tone, onClick = onConfirm)
    FastButton("Cancel", ButtonTone.Secondary, onClick = onClose)
  }
}

fun leadLabel(lead: ThreadCommand): String =
  when (lead) {
    ThreadCommand.Wake -> "Wake up"
    ThreadCommand.Unsettle -> "Un-settle"
    else -> "Settle"
  }

fun leadGlyph(lead: ThreadCommand): Glyph =
  when (lead) {
    ThreadCommand.Wake -> Glyphs.Clock
    ThreadCommand.Unsettle -> Glyphs.ArrowBackUp
    else -> Glyphs.CheckCircle
  }

@Composable
@NonRestartableComposable
private fun MenuButton(glyph: Glyph, label: String, detail: String? = null, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val tint = if (!enabled) colors.foregroundTertiary else if (danger) colors.dangerForeground else colors.foreground
  Row(
    Modifier
      .fillMaxWidth()
      .clip(theme.radius.fieldShape)
      .clickable(interactionSource = null, indication = FastPress, enabled = enabled, role = Role.Button, onClick = onClick)
      .heightIn(min = theme.size.touch)
      .padding(theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4),
  ) {
    Icon(glyph, if (danger) tint else if (enabled) colors.icon else tint, theme.size.icon)
    Txt(label, theme.type.body, tint, Modifier.weight(1f), maxLines = 2)
    if (detail != null) Txt(detail, theme.type.footnote, colors.foregroundMuted, maxLines = 2)
  }
}

internal class ThreadSheetState {
  private enum class Phase { Open, Dismissing, Finished }

  private var phase by mutableStateOf(Phase.Open)
  val open get() = phase == Phase.Open

  fun dismiss() {
    if (open) phase = Phase.Dismissing
  }

  fun finish(action: () -> Unit) {
    if (!open) return
    phase = Phase.Finished
    action()
  }

  fun disposed(close: () -> Unit) {
    val dismissed = phase == Phase.Dismissing
    phase = Phase.Finished
    if (dismissed) close()
  }
}

@Composable
internal fun ThreadSheet(onClose: () -> Unit, content: @Composable (ThreadSheetState) -> Unit) {
  val sheet = remember { ThreadSheetState() }
  val close by rememberUpdatedState(onClose)
  BackHandler { Snapshot.withMutableSnapshot { sheet.dismiss() } }
  FastSheet(sheet.open, sheet::dismiss) {
    DisposableEffect(sheet) {
      onDispose { sheet.disposed(close) }
    }
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter).padding(bottom = Fast.space.gutter),
      verticalArrangement = Arrangement.spacedBy(Fast.space.cardGap),
    ) {
      content(sheet)
    }
  }
}
