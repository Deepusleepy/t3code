package dev.deepu.fast.app.files

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.core.files.FileProblem
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.WorkspaceFiles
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
    FileProblem.Unshowable -> "This image cannot be shown here."
    FileProblem.Failed -> if (folder) "The host could not read this folder." else "The host could not read this file."
  }

internal fun byteWords(bytes: Long): String =
  when {
    bytes >= 1024 * 1024 -> "${(bytes + 512 * 1024) / (1024 * 1024)} MB"
    bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
    else -> "$bytes bytes"
  }

@Composable
internal fun Notice(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
  Column(modifier.fillMaxWidth().padding(Fast.space.emptyStatePad), Arrangement.spacedBy(Fast.space.unit * 4), Alignment.CenterHorizontally) {
    Txt(text, Fast.type.bodyCentered, Fast.colors.foregroundMuted)
    if (action != null) FastButton(action, ButtonTone.Secondary, onClick = onAction)
  }
}

/** The system carries copied and shared text in one small parcel, and an app that hands it more than fits is killed. */
internal const val MAX_HANDED_CHARS = 200_000

internal fun handOut(context: Context, text: String, share: Boolean) {
  when {
    text.length > MAX_HANDED_CHARS -> tell(context, "That is too long to ${if (share) "share" else "copy"} at once. Select fewer lines.")
    share -> context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    else -> copyToClipboard(context, text)
  }
}

internal fun tell(context: Context, words: String) = Toast.makeText(context, words, Toast.LENGTH_SHORT).show()
