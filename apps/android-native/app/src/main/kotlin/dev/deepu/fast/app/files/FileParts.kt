package dev.deepu.fast.app.files

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.FileProblem
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.WorkspaceFiles
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.runtime.T3Core

internal object FileGlyphs {
  val File = Glyph("M14 3v4a1 1 0 0 0 1 1h4 M17 21h-10a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2h7l5 5v11a2 2 0 0 1 -2 2z")
  val More = Glyph("M5 12h.01 M12 12h.01 M19 12h.01")
}

private class HeldFiles(val files: WorkspaceFiles) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() = files.close()

  override fun onAbandoned() = files.close()
}

/** The files of [workspace] for as long as the screen shows. */
@Composable
internal fun rememberFiles(core: T3Core, workspace: Workspace): WorkspaceFiles = remember(core, workspace) { HeldFiles(core.files(workspace)) }.files

/** Which folders stand open in each workspace's tree, kept while the app runs so Files comes back as it was left. */
internal object OpenFolders {
  private const val KEPT = 8
  private val held = LinkedHashMap<String, MutableSetHolder>()

  fun of(workspace: Workspace): MutableSetHolder {
    val key = "${workspace.environment.value}\n${workspace.root}"
    val folders = held.remove(key) ?: MutableSetHolder(emptySet())
    held[key] = folders
    if (held.size > KEPT) held.remove(held.keys.first())
    return folders
  }
}

internal fun FileProblem.words(folder: Boolean = false): String =
  when (this) {
    FileProblem.Offline -> "This host is not connected."
    FileProblem.NoAnswer -> "The host did not answer."
    FileProblem.NotPermitted -> "This phone may not read files on this host. Pair it again to change that."
    FileProblem.WorkspaceMissing -> "This workspace's folder is no longer on the host."
    FileProblem.Missing -> "This file is not on the host. It may have been moved or deleted."
    FileProblem.Forbidden -> "The host is not allowed to read this file."
    FileProblem.Binary -> "This file holds binary data, so there is no text to show."
    FileProblem.NotAFile -> "This is a folder, not a file."
    FileProblem.Unshowable -> "This file is unavailable or exceeds the preview size limit."
    FileProblem.Failed -> if (folder) "The host could not read this folder." else "The host could not read this file."
  }

internal fun byteWords(bytes: Long): String =
  when {
    bytes >= 1024 * 1024 -> "${(bytes + 512 * 1024) / (1024 * 1024)} MB"
    bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
    else -> "$bytes bytes"
  }

@Composable
@NonRestartableComposable
internal fun Notice(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
  Column(modifier.fillMaxWidth().padding(Fast.space.emptyStatePad), Arrangement.spacedBy(Fast.space.unit * 4), Alignment.CenterHorizontally) {
    Txt(text, Fast.type.bodyCentered, Fast.colors.foregroundMuted)
    if (action != null) FastButton(action, ButtonTone.Secondary, onClick = onAction)
  }
}

/** A line above files that are not quite what the host has. */
@Composable
@NonRestartableComposable
internal fun TopNote(text: String) =
  Txt(text, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.fillMaxWidth().background(Fast.colors.screen).padding(horizontal = Fast.space.gutter, vertical = Fast.space.unit * 2))

/**
 * What changed about the thread while its files are read, which can take long: it works in another folder now, or it or a
 * subagent of it waits for an answer. Each line leads to where that is dealt with.
 */
@Composable
internal fun ThreadLines(core: T3Core, workspace: Workspace, onThread: () -> Unit, onMoved: (ThreadFolder) -> Unit, isLowest: Boolean = true) {
  val thread = remember(workspace) { workspace.ref }
  val ask by remember(core, thread) { core.waitsFor(thread) }.collectAsState(null)
  val folder by remember(core, thread) { core.folderOf(thread) }.collectAsState(null)
  val waits = ask
  val colors = Fast.colors
  folder?.takeIf { it.root != workspace.root }?.let { moved ->
    ThreadLine(Glyphs.Folder, colors.warningForeground, "This thread works in another folder now. Open its files", isLowest = isLowest && waits == null) { onMoved(moved) }
  }
  when (waits) {
    ChildAsk.Approval -> ThreadLine(Glyphs.Shield, colors.warningForeground, "This thread needs your approval", isLowest, onThread)
    ChildAsk.Input -> ThreadLine(Glyphs.HelpCircle, colors.statusIndigo, "This thread needs your input", isLowest, onThread)
    null -> Unit
  }
}

internal val Workspace.ref: ThreadRef
  get() = ThreadRef(environment, thread)

@Composable
@NonRestartableComposable
private fun ThreadLine(glyph: Glyph, tint: Color, words: String, isLowest: Boolean, onClick: () -> Unit) {
  val theme = Fast.theme
  Row(
    Modifier
      .fillMaxWidth()
      .background(theme.colors.screen)
      .tap(onClick = onClick)
      .then(if (isLowest) Modifier.windowInsetsPadding(WindowInsets.navigationBars) else Modifier)
      .heightIn(min = theme.size.touch)
      .padding(horizontal = theme.space.gutter),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Icon(glyph, tint, theme.size.iconSmall)
    Txt(words, theme.type.labelMedium, theme.colors.foreground, Modifier.weight(1f), maxLines = 2)
    Icon(Glyphs.ChevronRight, theme.colors.iconMuted, theme.size.iconSmall)
  }
}

internal fun tell(context: Context, words: String) = Toast.makeText(context, words, Toast.LENGTH_SHORT).show()
