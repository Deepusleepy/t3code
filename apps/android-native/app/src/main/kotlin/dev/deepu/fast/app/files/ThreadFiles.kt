package dev.deepu.fast.app.files

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.FileLink
import dev.deepu.fast.core.files.FileLinks
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.runtime.T3Core

/** Opens a file a message names. Null where messages have no workspace behind them, and their paths stay plain text. */
internal val LocalFileLinks = staticCompositionLocalOf<((FileLink) -> Unit)?> { null }

/** The ways from one thread into the files of the folder it works in. */
@Stable
internal class ThreadFiles(private val core: T3Core, private val ref: ThreadRef, private val context: Context, private val push: ((String) -> Route) -> Unit) {
  var header: ThreadHeader? = null

  val openLink: (FileLink) -> Unit = { link -> workspace()?.let { open(it, link) } }

  fun browse() {
    val workspace = workspace() ?: return
    push { id -> Route.Files(id, workspace, header?.project, header?.branch) }
  }

  private fun open(workspace: Workspace, link: FileLink) {
    val home = core.facts.value[ref.environmentId]?.homeDirectory
    val path = FileLinks.placeIn(workspace.root, home, link.path) ?: return tell(context, "That path leads outside every folder on the host.")
    push { id -> Route.File(id, workspace, path, header?.project, link.line, link.endLine) }
  }

  private fun workspace(): Workspace? {
    val header = header
    val root =
      when (header?.workspace) {
        ThreadWorkspace.WorktreeComing -> return null.also { tell(context, "This thread's worktree is still being made.") }
        ThreadWorkspace.WorktreeMissing -> return null.also { tell(context, "This thread's worktree was not made, so it has no files.") }
        ThreadWorkspace.Worktree -> header.worktreePath
        ThreadWorkspace.Checkout, null -> header?.worktreePath ?: header?.projectRoot
      }
    if (root == null) tell(context, "This thread's folder is not known yet.")
    return root?.let { Workspace(ref.environmentId, ref.threadId, it) }
  }
}

@Composable
internal fun rememberThreadFiles(core: T3Core, ref: ThreadRef, header: ThreadHeader, push: ((String) -> Route) -> Unit): ThreadFiles {
  val context = LocalContext.current
  val files = remember(core, ref) { ThreadFiles(core, ref, context, push) }
  SideEffect { files.header = header }
  return files
}
