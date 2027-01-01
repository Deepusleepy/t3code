package dev.deepu.fast.core.files

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** The folder [thread] works in: its worktree, or its project's own folder. */
data class Workspace(val environment: EnvironmentId, val thread: ThreadId, val root: String)

/**
 * One workspace's files, read from its host only when asked. What was read stays in memory, bounded, for the next screen on the
 * same workspace. Paths are relative to the workspace and use `/`; the workspace's own folder is the empty path.
 */
interface WorkspaceFiles {
  val workspace: Workspace

  /** Every folder asked for so far. How a screen lays folders out is its own business. */
  val folders: StateFlow<Map<String, Folder>>

  /** Asks the host for [directory], unless that is already under way. What was known of it stays in [folders] until the answer. */
  fun read(directory: String)

  /** The answers for [queries] as they are typed. A newer query ends the older one's request, and its answer never shows. */
  fun search(queries: Flow<String>): Flow<SearchModel>

  /** [path], first as it was last seen and then as the host has it now. An absolute path may lead outside the workspace. */
  fun open(path: String): Flow<FileView>

  suspend fun original(path: String): String? = null

  fun preview(path: String): Flow<FileView> = open(path)

  /** A finger rests on [path]: its read starts now, and [open] takes it over. */
  fun warm(path: String)

  /** The finger moved away without opening [path]. */
  fun cool(path: String)

  fun close()
}

/** The folder a thread works in: its worktree, or its project's own folder. While not [isConfirmed] the host may have moved it since. */
data class ThreadFolder(val root: String, val project: String?, val branch: String?, val isConfirmed: Boolean = false)

data class FileEntry(val path: String, val isFolder: Boolean, val ignored: Boolean = false) {
  val name: String
    get() = path.substring(path.lastIndexOf('/') + 1)
}

/** [entries] is the last answer, folders first, or null when there was none. [problem] is why the last read failed. */
data class Folder(val entries: List<FileEntry>?, val reading: Boolean, val problem: FileProblem? = null)

/** [entries] in the host's order, best match first. While [searching] they still answer an earlier query. */
data class SearchModel(val query: String, val entries: List<FileEntry>, val truncated: Boolean, val searching: Boolean, val problem: FileProblem? = null) {
  companion object {
    val EMPTY = SearchModel("", emptyList(), truncated = false, searching = false)
  }
}

/** [content] stays the last seen one while [reading], and when the host could not be asked. */
class FileView(val content: FileContent?, val reading: Boolean, val problem: FileProblem?)

sealed interface FileContent {
  /** The host follows links, so only its answer says whether the file really lies outside the workspace. */
  val outside: Boolean

  /** [byteLength] is the whole file's size. [partial] is true when [source] is only its beginning. */
  class Text(val source: SourceText, val byteLength: Long, val partial: Boolean, override val outside: Boolean, internal val revision: String? = null) : FileContent

  class Document(val file: String, override val outside: Boolean) : FileContent

  /** An image, downloaded to [file] on this device. */
  class Picture(val file: String, override val outside: Boolean) : FileContent
}

enum class FileProblem {
  Offline,
  NoAnswer,
  NotPermitted,
  WorkspaceMissing,
  Missing,
  Forbidden,
  Binary,
  NotAFile,
  Unshowable,
  Failed,
}

internal class ClosedFiles(override val workspace: Workspace) : WorkspaceFiles {
  override val folders: StateFlow<Map<String, Folder>> = MutableStateFlow(mapOf("" to Folder(null, reading = false, FileProblem.Offline)))

  override fun read(directory: String) = Unit

  override fun search(queries: Flow<String>): Flow<SearchModel> = flowOf(SearchModel("", emptyList(), truncated = false, searching = false, FileProblem.Offline))

  override fun open(path: String): Flow<FileView> = flowOf(FileView(null, reading = false, FileProblem.Offline))

  override fun warm(path: String) = Unit

  override fun cool(path: String) = Unit

  override fun close() = Unit
}
