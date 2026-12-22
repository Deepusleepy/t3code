package dev.deepu.fast.app.actions

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand

enum class MenuStep { Choose, Snooze, Rename, ConfirmDelete }

/** Everything a person can do to one thread. [choices] is null for a thread the list does not hold, such as an [archived] one. */
@Composable
fun RowMenu(
  title: String,
  name: String?,
  choices: ThreadChoices?,
  onPick: (ThreadCommand) -> Unit,
  onClose: () -> Unit,
  archived: Boolean = false,
  first: MenuStep = MenuStep.Choose,
) {
  val theme = Fast.theme
  val colors = theme.colors
  var step by rememberSaveable(first) { mutableStateOf(first) }
  BackHandler(onBack = onClose)
  Box(Modifier.fillMaxSize().background(colors.floatingFill.copy(alpha = SCRIM_ALPHA)).tap(onClick = onClose), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .widthIn(max = theme.size.readableMaxWidth)
        .fillMaxWidth()
        .tap {}
        .background(colors.card, theme.radius.cardShape)
        .border(theme.size.hairline, colors.border, theme.radius.cardShape)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
        .verticalScroll(rememberScrollState())
        .padding(theme.space.cardPad),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
    ) {
      Txt(if (step == MenuStep.Snooze) "Snooze “$title”" else title, theme.type.bodyMedium, colors.foreground, maxLines = 2)
      when (step) {
        MenuStep.Choose ->
          Column {
            if (choices != null) {
              if (choices.pin == ThreadCommand.Pin) MenuButton(Glyphs.Pin, "Pin") { onPick(ThreadCommand.Pin) } else MenuButton(Glyphs.Pin, "Unpin") { onPick(ThreadCommand.Unpin) }
              if (choices.snooze) MenuButton(Glyphs.Clock, "Snooze…", ActionWords.block(choices.snoozeBlock), enabled = choices.snoozeBlock == null) { step = MenuStep.Snooze }
              MenuButton(leadGlyph(choices.lead), leadLabel(choices.lead), ActionWords.block(choices.leadBlock), enabled = choices.leadBlock == null) { onPick(choices.lead) }
              if (choices.markUnread) MenuButton(Glyphs.Mail, "Mark unread") { onPick(ThreadCommand.MarkUnread) }
            }
            MenuButton(Glyphs.Pencil, "Rename") { step = MenuStep.Rename }
            if (archived) MenuButton(Glyphs.ArrowBackUp, "Restore to the list") { onPick(ThreadCommand.Unarchive) }
            if (choices != null) MenuButton(Glyphs.Archive, "Archive", ActionWords.block(choices.archiveBlock), enabled = choices.archiveBlock == null) { onPick(ThreadCommand.Archive) }
            MenuButton(Glyphs.Trash, "Delete…", danger = true) { step = MenuStep.ConfirmDelete }
          }
        MenuStep.Snooze -> {
          val context = LocalContext.current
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
            FastButton("Cancel", ButtonTone.Secondary, onClick = onClose)
          }
        }
        MenuStep.ConfirmDelete -> {
          Txt("Delete this thread on the host? This can't be undone.", theme.type.footnote, colors.foregroundMuted)
          Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
            FastButton("Delete", ButtonTone.Danger, onClick = { onPick(ThreadCommand.Delete) })
            FastButton("Cancel", ButtonTone.Secondary, onClick = onClose)
          }
        }
      }
    }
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
      .clickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
      .heightIn(min = theme.size.touch)
      .padding(vertical = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4),
  ) {
    Icon(glyph, if (danger) tint else if (enabled) colors.icon else tint, theme.size.icon)
    Txt(label, theme.type.body, tint, Modifier.weight(1f), maxLines = 2)
    if (detail != null) Txt(detail, theme.type.footnote, colors.foregroundMuted, maxLines = 2)
  }
}

private const val SCRIM_ALPHA = 0.6f
