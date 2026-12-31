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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
) {
  val theme = Fast.theme
  val colors = theme.colors
  var step by rememberSaveable(first) { mutableStateOf(first) }
  val context = LocalContext.current
  ThreadSheet(onClose) { dismiss ->
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(if (step == MenuStep.Snooze) "Snooze “$title”" else title, theme.type.bodyMedium, colors.foreground, Modifier.weight(1f), maxLines = 2)
        if (step == MenuStep.Choose) {
          IconButton(Glyphs.Copy, "Copy title", {
            copyToClipboard(context, title)
            dismiss()
          }, tint = colors.iconMuted, iconSize = theme.size.iconSmall)
        }
      }
      when (step) {
        MenuStep.Choose ->
          Column {
            if (onFiles != null) MenuButton(Glyphs.Folder, "Files", onClick = onFiles)
            if (onChanges != null) MenuButton(Glyphs.Changes, "Changes", enabled = changesAvailable, onClick = onChanges)
            if (choices != null) {
              if (choices.pin == ThreadCommand.Pin) MenuButton(Glyphs.Pin, "Pin") { onPick(ThreadCommand.Pin) } else MenuButton(Glyphs.Pin, "Unpin") { onPick(ThreadCommand.Unpin) }
              if (choices.snooze) MenuButton(Glyphs.Clock, "Snooze…", ActionWords.block(choices.snoozeBlock), enabled = choices.snoozeBlock == null) { step = MenuStep.Snooze }
              val leadAsks = choices.leadBlock == null && choices.leadStakes.isNotEmpty()
              MenuButton(leadGlyph(choices.lead), leadLabel(choices.lead) + if (leadAsks) "…" else "", ActionWords.block(choices.leadBlock), enabled = choices.leadBlock == null) {
                if (leadAsks) step = MenuStep.ConfirmLead else onPick(choices.lead)
              }
              choices.markSeen?.let { command -> MenuButton(Glyphs.Check, "Mark seen") { onPick(command) } }
              if (choices.markUnread) MenuButton(Glyphs.Mail, "Mark unread") { onPick(ThreadCommand.MarkUnread) }
            }
            if (archived) MenuButton(Glyphs.ArrowBackUp, "Restore to the list") { onPick(ThreadCommand.Unarchive) }
            if (choices != null) {
              val asks = choices.archiveBlock == null && choices.archiveStakes.isNotEmpty()
              MenuButton(Glyphs.Archive, if (asks) "Archive…" else "Archive", ActionWords.block(choices.archiveBlock), enabled = choices.archiveBlock == null) {
                if (asks) step = MenuStep.ConfirmArchive else onPick(ThreadCommand.Archive)
              }
            }
            if (changes) MenuButton(Glyphs.Pencil, "Rename") { step = MenuStep.Rename }
            if (changes) MenuButton(Glyphs.Trash, "Delete…", danger = true) { step = MenuStep.ConfirmDelete }
          }
        MenuStep.Snooze -> {
          if (choices?.snoozeHides == true) Txt("What it asks of you stays out of sight until then.", theme.type.footnote, colors.foregroundMuted)
          val times = remember { SnoozeTimes(System.currentTimeMillis(), DateFormat.is24HourFormat(context)) }
          Column {
            for (time in times.choices) MenuButton(Glyphs.Clock, time.label, time.wakes) { onPick(ThreadCommand.Snooze(time.untilEpochMs)) }
            MenuButton(Glyphs.Pencil, "Pick a time…") { pickTime(context, System.currentTimeMillis()) { onPick(ThreadCommand.Snooze(it)) } }
          }
        }
        MenuStep.Rename -> {
          val field = rememberTextFieldState(name.orEmpty())
          BasicTextField(
            state = field,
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
            onKeyboardAction = { onPick(ThreadCommand.Rename(field.text.toString())) },
          )
          Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
            FastButton("Save", ButtonTone.Primary, onClick = { onPick(ThreadCommand.Rename(field.text.toString())) })
            FastButton("Cancel", ButtonTone.Secondary, onClick = dismiss)
          }
        }
        MenuStep.ConfirmLead -> if (choices != null) Confirm(ActionWords.settling(choices.leadStakes), leadLabel(choices.lead), ButtonTone.Primary, dismiss) { onPick(choices.lead) }
        MenuStep.ConfirmArchive -> if (choices != null) Confirm(ActionWords.archiving(choices.archiveStakes), "Archive", ButtonTone.Primary, dismiss) { onPick(ThreadCommand.Archive) }
        MenuStep.ConfirmDelete -> Confirm(ActionWords.deleting(choices?.deleteStakes.orEmpty()), "Delete", ButtonTone.Danger, dismiss) { onPick(ThreadCommand.Delete) }
      }
    }
  }
}

@Composable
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

@Composable
internal fun ThreadSheet(onClose: () -> Unit, content: @Composable (dismiss: () -> Unit) -> Unit) {
  var visible by remember { mutableStateOf(true) }
  val close by rememberUpdatedState(onClose)
  val dismiss = { visible = false }
  BackHandler { if (visible) onClose() }
  FastSheet(visible, dismiss) {
    DisposableEffect(Unit) {
      onDispose { if (!visible) close() }
    }
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter).padding(bottom = Fast.space.gutter),
      verticalArrangement = Arrangement.spacedBy(Fast.space.cardGap),
    ) {
      content(dismiss)
    }
  }
}
