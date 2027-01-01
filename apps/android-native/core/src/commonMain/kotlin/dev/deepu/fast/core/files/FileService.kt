package dev.deepu.fast.core.files

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.AssetUrl
import dev.deepu.fast.core.lane.wire.HostFileResource
import dev.deepu.fast.core.lane.wire.HostFileUrlQuery
import dev.deepu.fast.core.lane.wire.ListEntriesQuery
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.ProjectEntry
import dev.deepu.fast.core.lane.wire.ReadProjectFile
import dev.deepu.fast.core.lane.wire.SearchEntriesQuery
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Every workspace's files as this device last saw them. Folders and files are fetched only when a screen or a finger asks, kept
 * while a screen shows them, and after that only within [ENTRIES_KEPT] entries and [CHARS_KEPT] characters.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class FileService(
  private val port: (EnvironmentId) -> HostPort?,
  private val origin: (EnvironmentId) -> String?,
  private val addedAtMs: suspend (EnvironmentId) -> Long?,
  private val blobs: Blobs,
  private val scope: CoroutineScope,
  private val background: CoroutineDispatcher,
  private val elapsedMs: () -> Long,
) {
  private data class Place(val env: EnvironmentId, val root: String)

  private class Held(val content: FileContent, val usedAt: Long, val readAtMs: Long) {
    val chars: Int
      get() = (content as? FileContent.Text)?.source?.text?.length ?: 0
  }

  private class Shelf {
    val folders = MutableStateFlow<Map<String, Folder>>(emptyMap())
    val files = MutableStateFlow<Map<String, Held>>(emptyMap())
    val readings = MutableStateFlow<Map<String, Reading>>(emptyMap())
    val screens = MutableStateFlow(0)
    val usedAt = AtomicLong(0)

    val entries: Int
      get() = folders.value.values.sumOf { it.entries?.size ?: 0 }
  }

  private sealed interface Answer<out T> {
    class Got<T>(val value: T) : Answer<T>

    class Not(val problem: FileProblem) : Answer<Nothing>
  }

  /** A read under way for [holders] screens and, while [finger], for one that rests on the file and may still open it. */
  private class Reading(val job: Deferred<Answer<FileContent>>, val holders: Int, val finger: Boolean) {
    val isWanted: Boolean
      get() = holders > 0 || finger
  }

  private val shelves = MutableStateFlow<Map<Place, Shelf>>(emptyMap())
  private val clock = AtomicLong(0)

  fun open(workspace: Workspace): WorkspaceFiles = Handle(workspace, shelf(Place(workspace.environment, workspace.root)))

  /** Forgets everything of [env]. Its downloads go with the images fetched from it, and one still under way deletes itself. */
  fun forget(env: EnvironmentId) = shelves.update { all -> all.filterKeys { it.env != env } }

  /** Lets go of every file no screen shows, and with [folders] of every folder too. */
  fun trim(folders: Boolean) {
    for (shelf in shelves.value.values) shelf.files.value = emptyMap()
    if (folders) shelves.update { all -> all.filterValues { it.screens.value > 0 } }
  }

  private fun shelf(place: Place): Shelf {
    while (true) {
      val all = shelves.value
      all[place]?.let { return it }
      val made = Shelf()
      if (shelves.compareAndSet(all, all + (place to made))) return made
    }
  }

  /** Drops the longest unused files, then the longest unused workspaces no screen shows, until the rest fits. */
  private fun bound() {
    val all = shelves.value
    var chars = 0L
    var files = 0
    for ((shelf, path, held) in all.values.flatMap { shelf -> shelf.files.value.map { (path, held) -> Triple(shelf, path, held) } }.sortedByDescending { it.third.usedAt }) {
      chars += held.chars
      if (++files > 1 && (files > FILES_KEPT || chars > CHARS_KEPT)) shelf.files.update { if (it[path] === held) it - path else it }
    }
    var entries = 0
    for ((place, shelf) in all.entries.sortedByDescending { it.value.usedAt.load() }) {
      if (shelf.screens.value > 0) continue
      entries += shelf.entries
      if (entries > ENTRIES_KEPT) shelves.update { if (it[place] === shelf && shelf.screens.value == 0) it - place else it }
    }
  }

  private inner class Handle(override val workspace: Workspace, private val shelf: Shelf) : WorkspaceFiles {
    private val env = workspace.environment
    private val isOpen = AtomicBoolean(true)

    init {
      shelf.screens.update { it + 1 }
      shelf.usedAt.store(clock.incrementAndFetch())
    }

    override val folders: StateFlow<Map<String, Folder>> = shelf.folders.asStateFlow()

    override fun read(directory: String) {
      while (true) {
        val all = shelf.folders.value
        val known = all[directory]
        if (known?.reading == true) return
        if (shelf.folders.compareAndSet(all, all + (directory to Folder(known?.entries, reading = true, known?.problem)))) break
      }
      scope.launch {
        var answer: Answer<List<FileEntry>> = Answer.Not(FileProblem.NoAnswer)
        try {
          answer = ask({ call(PlainRpcs.listEntries, ListEntriesQuery(workspace.root, directory)) }) { list -> list.entries.map(::entryOf).sortedWith(FILE_ORDER) }
        } finally {
          shelf.folders.update { all -> settled(all, directory, answer) }
        }
      }
    }

    /** An answer also ends what was known of folders that are no longer in it. */
    private fun settled(all: Map<String, Folder>, directory: String, answer: Answer<List<FileEntry>>): Map<String, Folder> =
      when (answer) {
        is Answer.Not -> all + (directory to Folder(all[directory]?.entries?.takeIf { answer.problem.isPassing }, reading = false, answer.problem))
        is Answer.Got -> {
          val before = all[directory]?.entries
          val gone = before?.filter { it.isFolder }?.mapTo(HashSet()) { it.path }.orEmpty() - answer.value.filter { it.isFolder }.mapTo(HashSet()) { it.path }
          val kept = if (gone.isEmpty()) all else all.filterKeys { path -> gone.none { path == it || path.startsWith("$it/") } }
          kept + (directory to Folder(if (before == answer.value) before else answer.value, reading = false))
        }
      }

    override fun search(queries: Flow<String>): Flow<SearchModel> = flow {
      var shown = SearchModel.EMPTY
      val seen = LinkedHashMap<String, SearchModel>()
      queries.map { it.trim().take(MAX_QUERY) }.distinctUntilChanged()
        .transformLatest { query ->
          if (query.isEmpty()) return@transformLatest emit(SearchModel.EMPTY)
          emit((seen[query] ?: shown).copy(query = query, searching = true, problem = null))
          delay(TYPING_PAUSE_MS)
          val answer = ask({ call(PlainRpcs.searchEntries, SearchEntriesQuery(workspace.root, query, SEARCH_LIMIT)) }) { found -> SearchModel(query, found.entries.map(::entryOf), found.truncated, searching = false) }
          emit(
            when (answer) {
              is Answer.Got -> answer.value.also { seen[query] = it }
              is Answer.Not -> SearchModel(query, emptyList(), truncated = false, searching = false, answer.problem)
            }
          )
          if (seen.size > QUERIES_KEPT) seen.remove(seen.keys.first())
        }
        .collect {
          shown = it
          emit(it)
        }
    }

    override fun open(path: String): Flow<FileView> = opened(path).flowOn(background)

    override suspend fun original(path: String): String? = withContext(background) {
      val result = cachedAsset(path, picture = false)
      ((result as? Answer.Got)?.value as? FileContent.Document)?.file
    }

    override fun preview(path: String): Flow<FileView> = flow {
      opened(path).collect { view ->
        if (view.problem != FileProblem.Binary) emit(view)
        else when (val result = cachedAsset(path, picture = false)) {
          is Answer.Got -> {
            keep(path, result.value)
            emit(FileView(result.value, reading = false, null))
          }
          is Answer.Not -> emit(FileView(null, reading = false, result.problem))
        }
      }
    }.flowOn(background)

    private fun opened(path: String): Flow<FileView> = flow {
      val last = shelf.files.value[path]
      val held = last?.content
      val justRead = last != null && elapsedMs() - last.readAtMs < JUST_READ_MS
      val settled = justRead && (held as? FileContent.Text)?.partial != true
      emit(FileView(held, reading = !settled, null))
      if (settled) return@flow
      val answer = if (justRead) Answer.Got(held!!) else joined(path)
      if (answer is Answer.Not) return@flow emit(FileView(held.takeIf { answer.problem.isPassing }, reading = false, answer.problem))
      val content = (answer as Answer.Got).value
      if (content !is FileContent.Text || !content.partial || content.byteLength > WHOLE_FILE_BYTES) return@flow emit(FileView(content, reading = false, null))
      emit(FileView(if (held is FileContent.Text && !held.partial) held else content, reading = true, null))
      val whole = whole(path, content, held as? FileContent.Text)
      if (whole != null) keep(path, whole)
      emit(FileView(whole ?: content, reading = false, null))
    }

    override fun warm(path: String) {
      val last = shelf.files.value[path]
      if (last == null || elapsedMs() - last.readAtMs >= JUST_READ_MS) reading(path) { Reading(it.job, it.holders, finger = true) }
    }

    override fun cool(path: String) = release(path) { Reading(it.job, it.holders, finger = false) }

    override fun close() {
      if (!isOpen.compareAndSet(expectedValue = true, newValue = false)) return
      shelf.screens.update { it - 1 }
      bound()
    }

    private suspend fun joined(path: String): Answer<FileContent> {
      val job = reading(path) { Reading(it.job, it.holders + 1, finger = false) }
      try {
        return job.await()
      } finally {
        release(path) { if (it.job === job) Reading(job, it.holders - 1, it.finger) else it }
      }
    }

    /** Joins the read of [path] under way, or starts one. */
    private inline fun reading(path: String, hold: (Reading) -> Reading): Deferred<Answer<FileContent>> {
      while (true) {
        val all = shelf.readings.value
        val under = all[path]
        if (under != null) {
          if (shelf.readings.compareAndSet(all, all + (path to hold(under)))) return under.job
          continue
        }
        val job = scope.async(start = CoroutineStart.LAZY) { fetch(path) }
        if (shelf.readings.compareAndSet(all, all + (path to hold(Reading(job, 0, finger = false))))) {
          job.invokeOnCompletion { shelf.readings.update { now -> if (now[path]?.job === job) now - path else now } }
          job.start()
          return job
        }
        job.cancel()
      }
    }

    /** Ends the read once nobody wants it. */
    private inline fun release(path: String, letGo: (Reading) -> Reading) {
      while (true) {
        val all = shelf.readings.value
        val left = letGo(all[path] ?: return)
        if (shelf.readings.compareAndSet(all, if (left.isWanted) all + (path to left) else all - path)) {
          if (!left.isWanted) left.job.cancel()
          return
        }
      }
    }

    private suspend fun fetch(path: String): Answer<FileContent> {
      val answer = when (path.substringAfterLast('.', "").lowercase()) {
        in PICTURES -> cachedAsset(path, picture = true)
        in DOCUMENTS -> cachedAsset(path, picture = false)
        else -> text(path)
      }
      if (answer is Answer.Got) keep(path, answer.value)
      return answer
    }

    private suspend fun text(path: String): Answer<FileContent> {
      val held = shelf.files.value[path]?.content as? FileContent.Text
      val isElsewhere = !FileLinks.isInside(path)
      return askFor({ call(PlainRpcs.readProjectFile, ReadProjectFile(workspace.root, path, allowMissing = true)) }) { file ->
        when {
          file.exists == false -> Answer.Not(FileProblem.Missing)
          held != null && !held.partial && !file.truncated && held.outside == (isElsewhere || file.readOnly == true) && held.source.text == file.contents -> Answer.Got(held)
          else -> Answer.Got(FileContent.Text(SourceText(file.contents), file.byteLength, partial = file.truncated, outside = isElsewhere || file.readOnly == true))
        }
      }
    }

    /** All of a file the plain read cut short, or null when it cannot be had. [held] is still right while its revision is. */
    private suspend fun whole(path: String, start: FileContent.Text, held: FileContent.Text?): FileContent.Text? {
      val asset = (assetUrl(path, ATTACHMENT) as? Answer.Got)?.value ?: return null
      if (held != null && !held.partial && held.outside == start.outside && asset.fileRevision != null && held.revision == asset.fileRevision) return held
      val file = (download(asset, WHOLE_FILE_BYTES) as? Answer.Got)?.value ?: return null
      val bytes =
        try {
          blobs.read(file)
        } finally {
          withContext(NonCancellable) { blobs.delete(file) }
        }
      val text = bytes?.let(::textOf) ?: return null
      return FileContent.Text(SourceText(text), bytes.size.toLong(), partial = false, start.outside, asset.fileRevision)
    }

    private suspend fun cachedAsset(path: String, picture: Boolean): Answer<FileContent> {
      val asset =
        when (val url = assetUrl(path, if (picture) null else ATTACHMENT)) {
          is Answer.Not -> return url
          is Answer.Got -> url.value
        }
      val added = addedAtMs(env) ?: return Answer.Not(FileProblem.Offline)
      val name = pictureName(added, path) + pathHash(asset.fileRevision ?: asset.relativeUrl)
      val outside = !FileLinks.isInside(path)
      fun content(file: String) = if (picture) FileContent.Picture(file, outside) else FileContent.Document(file, outside)
      blobs.cached(name)?.let { return Answer.Got(content(it)) }
      return when (val file = download(asset, if (picture) PICTURE_BYTES else DOCUMENT_BYTES)) {
        is Answer.Not -> file
        is Answer.Got -> withContext(NonCancellable) { kept(file.value, name)?.let { Answer.Got(content(it)) } ?: Answer.Not(FileProblem.Failed) }
      }
    }

    /** Where the picture at [file] is now, or null when it could not be kept or its host was forgotten meanwhile. */
    private suspend fun kept(file: String, name: String): String? {
      val picture = blobs.keep(file, name) ?: return null
      if (shelves.value[Place(env, workspace.root)] === shelf) return picture
      blobs.delete(picture)
      return null
    }

    private suspend fun assetUrl(path: String, disposition: String?): Answer<AssetUrl> =
      ask({ call(PlainRpcs.hostFileUrl, HostFileUrlQuery(HostFileResource(MEDIA_FILE, workspace.thread, FileLinks.absolute(workspace.root, path), disposition))) }) { it }

    private suspend fun download(asset: AssetUrl, maxBytes: Long): Answer<String> {
      val base = origin(env) ?: return Answer.Not(FileProblem.Offline)
      return try {
        blobs.download(base + asset.relativeUrl, maxBytes)?.let { Answer.Got(it) } ?: Answer.Not(FileProblem.Unshowable)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        Answer.Not(FileProblem.NoAnswer)
      }
    }

    private fun pictureName(added: Long, path: String): String = "${ImageService.fetchedPrefix(env, added)}file_${pathHash("${workspace.root}\n$path")}_"

    private fun keep(path: String, content: FileContent) {
      shelf.files.update { it + (path to Held(content, clock.incrementAndFetch(), elapsedMs())) }
      bound()
    }

    private suspend inline fun <R, T> ask(call: suspend HostPort.() -> Outcome<R>, read: (R) -> T): Answer<T> = askFor(call) { Answer.Got(read(it)) }

    private suspend inline fun <R, T> askFor(call: suspend HostPort.() -> Outcome<R>, read: (R) -> Answer<T>): Answer<T> {
      val lane = port(env) ?: return Answer.Not(FileProblem.Offline)
      return when (val outcome = lane.call()) {
        is Outcome.Ok -> read(outcome.value)
        is Outcome.Refused -> Answer.Not(problemOf(outcome))
        Outcome.Offline -> Answer.Not(FileProblem.Offline)
        Outcome.Unconfirmed -> Answer.Not(FileProblem.NoAnswer)
        Outcome.NotPermitted -> Answer.Not(FileProblem.NotPermitted)
        is Outcome.Unreadable -> Answer.Not(FileProblem.Failed)
      }
    }
  }

  private companion object {
    const val SEARCH_LIMIT = 200L
    const val MAX_QUERY = 256
    const val TYPING_PAUSE_MS = 60L
    const val QUERIES_KEPT = 32

    /** A tap opens what its own finger already fetched, so the host is not asked twice for one touch. */
    const val JUST_READ_MS = 1_500L
    const val FILES_KEPT = 12
    const val CHARS_KEPT = 12L * 1024 * 1024
    const val ENTRIES_KEPT = 20_000
    const val WHOLE_FILE_BYTES = 8L * 1024 * 1024
    const val DOCUMENT_BYTES = 50L * 1024 * 1024
    const val PICTURE_BYTES = 32L * 1024 * 1024
    const val MEDIA_FILE = "media-file"
    const val ATTACHMENT = "attachment"
    const val DIRECTORY = "directory"

    fun entryOf(entry: ProjectEntry) = FileEntry(entry.path, isFolder = entry.kind == DIRECTORY, ignored = entry.ignored == true)

    val PICTURES = setOf("png", "jpg", "jpeg", "jfif", "gif", "webp", "bmp", "ico", "heic", "heif", "avif", "apng")

    val DOCUMENTS = setOf("pdf", "zip", "csv", "tsv", "epub", "mp3", "mp4", "m4a", "wav", "flac", "ogg", "webm", "mov", "mkv", "avi", "aac")

    /** What was seen before is still worth showing when the host only could not be asked. */
    val FileProblem.isPassing: Boolean
      get() = this == FileProblem.Offline || this == FileProblem.NoAnswer || this == FileProblem.NotPermitted

    fun textOf(bytes: ByteArray): String? =
      try {
        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").takeIf { '\u0000' !in it }
      } catch (invalid: CharacterCodingException) {
        null
      }

    fun pathHash(text: String): String {
      var hash = -3750763034362895579L
      for (char in text) hash = (hash xor char.code.toLong()) * 1099511628211L
      return hash.toULong().toString(16)
    }

    fun problemOf(refused: Outcome.Refused): FileProblem {
      val error = refused.error.orEmpty()
      val (failure, operation) = fieldsOf(error)
      return when {
        failure == "binary_file" -> FileProblem.Binary
        failure == "path_not_file" -> FileProblem.NotAFile
        failure == "workspace_path_outside_root" || failure == "resolved_path_outside_root" -> FileProblem.Forbidden
        failure?.startsWith("workspace_root_") == true || operation == "realpath-workspace-root" -> FileProblem.WorkspaceMissing
        "EACCES" in error || "EPERM" in error -> FileProblem.Forbidden
        refused.tag == "AssetWorkspaceAssetNotFoundError" -> FileProblem.Missing
        refused.tag == "AssetPreviewTypeValidationError" -> FileProblem.Unshowable
        else -> FileProblem.Failed
      }
    }

    fun fieldsOf(error: String): Pair<String?, String?> {
      var failure: String? = null
      var operation: String? = null
      try {
        val reader = JsonReader(error)
        if (reader.isObject()) {
          reader.readMembers(ProblemKeys) { key ->
            when {
              !reader.isString() -> reader.skipValue()
              key == ProblemKeys.failure -> failure = reader.readString()
              key == ProblemKeys.operation -> operation = reader.readString()
              else -> reader.skipValue()
            }
          }
        }
      } catch (fault: WireFault) {
        return null to null
      }
      return failure to operation
    }
  }

  private object ProblemKeys : KeyTable("file error") {
    val failure = key("failure")
    val operation = key("operation")
  }
}
