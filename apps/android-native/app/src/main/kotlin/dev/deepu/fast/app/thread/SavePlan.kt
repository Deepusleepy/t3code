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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import dev.deepu.fast.core.runtime.FileWrite
import dev.deepu.fast.core.runtime.FileWriteState
import dev.deepu.fast.core.runtime.SavePlace

/** What a saved or copied plan holds, as the official apps write it. */
fun PlanRow.fileText(): String = text.toString().trimEnd() + "\n"

/** The folder shown is where the plan goes. It is read once as the sheet opens, and again only when the host says the thread has moved. */
@Composable
fun SavePlan(plan: PlanRow, place: () -> SavePlace, save: (SavePlace.Folder, relativePath: String, contents: String) -> FileWrite, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val field = rememberTextFieldState("plan.md")
  var write by remember { mutableStateOf<FileWrite?>(null) }
  val step = write?.state?.collectAsState()?.value
  val outcome = (step as? FileWriteState.Ended)?.outcome
  var pinned by remember { mutableStateOf(place()) }
  val target = if (outcome is FileSave.Moved) outcome.now else pinned
  val busy = step == FileWriteState.Waiting || step == FileWriteState.Sent
  val submit = {
    val folder = target as? SavePlace.Folder
    val path = field.text.toString().trim()
    if (folder != null && path.isNotEmpty() && !busy) {
      pinned = folder
      write = save(folder, path, plan.fileText())
    }
  }
  val leave = { if (!busy || write?.cancel() == true) onClose() }
  BackHandler(onBack = leave)
  Box(
    Modifier.fillMaxSize().background(colors.floatingFill.copy(alpha = SCRIM_ALPHA)).tap(onClick = { if (outcome == null) leave() }),
    contentAlignment = Alignment.BottomCenter,
  ) {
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
      if (outcome is FileSave.Saved) {
        Txt("Plan saved to workspace", theme.type.bodyMedium, colors.foreground)
        Txt(outcome.relativePath, theme.type.footnote, colors.foregroundMuted)
        FastButton("Done", ButtonTone.Primary, onClick = onClose)
        return@Column
      }
      Txt("Save plan to workspace", theme.type.bodyMedium, colors.foreground)
      if (target !is SavePlace.Folder) {
        Txt(unavailableWords(target), theme.type.footnote, colors.foregroundMuted)
        FastButton("Close", ButtonTone.Secondary, onClick = onClose)
        return@Column
      }
      Txt("In ${target.path}", theme.type.footnoteMedium, colors.foreground)
      Txt("Enter a path relative to this folder. A file already at that path is replaced.", theme.type.footnote, colors.foregroundMuted)
      BasicTextField(
        state = field,
        enabled = !busy,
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
      if (step == FileWriteState.Waiting) Txt("Waiting for the host. Nothing has been sent.", theme.type.footnote, colors.foregroundMuted)
      if (step == FileWriteState.Sent) Txt("Sent. Waiting for the host to confirm.", theme.type.footnote, colors.foregroundMuted)
      if (outcome != null) Txt(failureWords(outcome), theme.type.footnote, colors.dangerForeground)
      Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
        FastButton(if (busy) "Saving…" else if (outcome == null) "Save" else "Save again", ButtonTone.Primary, onClick = submit, enabled = field.text.isNotBlank() && !busy)
        if (step != FileWriteState.Sent) FastButton(if (outcome == null) "Cancel" else "Close", ButtonTone.Secondary, onClick = leave)
      }
    }
  }
}

private fun unavailableWords(place: SavePlace): String =
  when (place) {
    is SavePlace.Folder -> ""
    SavePlace.NotPermitted -> "This device may not write files on the host. Pair it again with file access to save plans."
    SavePlace.Unknown -> "The host has not said which folder this thread works in, so there is nowhere to save it."
  }

private fun failureWords(outcome: FileSave): String =
  when (outcome) {
    is FileSave.Saved, FileSave.Cancelled -> ""
    is FileSave.Refused -> listOfNotNull("Could not save plan. Nothing was written.", outcome.message).joinToString(" ")
    is FileSave.Broken -> listOfNotNull("The host failed while saving. Check the file, it may be damaged.", outcome.message).joinToString(" ")
    is FileSave.Moved -> "This thread now works in the folder above. Nothing was written. Save again to use it."
    FileSave.Offline -> "Could not save plan. The host is offline and nothing was sent."
    FileSave.Unconfirmed -> "The host did not confirm the save. The file may have been written."
    FileSave.NotPermitted -> "Could not save plan. This device may not write files on the host."
  }

private const val SCRIM_ALPHA = 0.6f
