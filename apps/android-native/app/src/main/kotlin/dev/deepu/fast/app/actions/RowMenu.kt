package dev.deepu.fast.app.actions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.ThreadListRow

private enum class MenuStep { Choose, Rename, ConfirmDelete }

/** Long-press menu for one row. [archived] rows offer Restore instead of Archive. */
@Composable
fun RowMenu(row: ThreadListRow, archived: Boolean, onPick: (ThreadCommand) -> Unit, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  var step by rememberSaveable { mutableStateOf(MenuStep.Choose) }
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
        .padding(theme.space.cardPad),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
    ) {
      Txt(row.displayTitle(), theme.type.bodyMedium, colors.foreground, maxLines = 2)
      when (step) {
        MenuStep.Choose -> {
          MenuButton("Rename") { step = MenuStep.Rename }
          if (archived) MenuButton("Restore to the list") { onPick(ThreadCommand.Unarchive) }
          else MenuButton("Archive") { onPick(ThreadCommand.Archive) }
          MenuButton("Delete…", danger = true) { step = MenuStep.ConfirmDelete }
        }
        MenuStep.Rename -> {
          val field = rememberTextFieldState(row.title.orEmpty())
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

@Composable
private fun MenuButton(label: String, danger: Boolean = false, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(
    label,
    theme.type.body,
    if (danger) theme.colors.dangerForeground else theme.colors.foreground,
    Modifier.fillMaxWidth().tap(onClick = onClick).heightIn(min = theme.size.touch).padding(vertical = theme.space.unit * 3),
    maxLines = 1,
  )
}

private const val SCRIM_ALPHA = 0.6f
