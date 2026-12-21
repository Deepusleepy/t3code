package dev.deepu.fast.app.thread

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.runtime.FileSave
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/** What a saved or copied plan holds, as the official apps write it. */
fun PlanRow.fileText(): String = text.toString().trimEnd() + "\n"

private sealed interface SaveStep {
  data object Asking : SaveStep

  data object Saving : SaveStep

  class Ended(val outcome: FileSave) : SaveStep
}

@Composable
fun SavePlan(plan: PlanRow, save: (relativePath: String, contents: String) -> Deferred<FileSave>, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val scope = rememberCoroutineScope()
  val field = rememberTextFieldState("plan.md")
  var step by remember { mutableStateOf<SaveStep>(SaveStep.Asking) }
  val submit = {
    val path = field.text.toString().trim()
    if (path.isNotEmpty() && step !is SaveStep.Saving) {
      step = SaveStep.Saving
      val reply = save(path, plan.fileText())
      scope.launch { step = SaveStep.Ended(reply.await()) }
    }
  }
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
      val ended = (step as? SaveStep.Ended)?.outcome
      if (ended is FileSave.Saved) {
        Txt("Plan saved to workspace", theme.type.bodyMedium, colors.foreground)
        Txt(ended.relativePath, theme.type.footnote, colors.foregroundMuted)
        FastButton("Done", ButtonTone.Primary, onClick = onClose)
        return@Column
      }
      Txt("Save plan to workspace", theme.type.bodyMedium, colors.foreground)
      Txt("Enter a path relative to the thread's workspace. A file already at that path is replaced.", theme.type.footnote, colors.foregroundMuted)
      BasicTextField(
        state = field,
        enabled = step !is SaveStep.Saving,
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
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        onKeyboardAction = { submit() },
      )
      if (ended != null) Txt(failureWords(ended), theme.type.footnote, colors.dangerForeground)
      Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
        FastButton(if (step is SaveStep.Saving) "Saving…" else "Save", ButtonTone.Primary, onClick = submit, enabled = field.text.isNotBlank() && step !is SaveStep.Saving)
        FastButton("Cancel", ButtonTone.Secondary, onClick = onClose)
      }
    }
  }
}

private fun failureWords(outcome: FileSave): String =
  when (outcome) {
    is FileSave.Saved -> ""
    is FileSave.Refused -> listOfNotNull("Could not save plan.", outcome.message).joinToString(" ")
    FileSave.Offline -> "Could not save plan. The host is offline and nothing was sent."
    FileSave.Unconfirmed -> "The host did not confirm the save. The file may have been written."
    FileSave.NotPermitted -> "Could not save plan. This device may not write files on the host."
  }

private const val SCRIM_ALPHA = 0.6f
