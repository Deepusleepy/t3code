package dev.deepu.fast.core.changes

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.files.SourceText
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.runtime.HostTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

sealed interface ChangeScope {
  data class Turn(val number: Long? = null) : ChangeScope
  data object Uncommitted : ChangeScope
  data object Branch : ChangeScope
}

data class Turn(val number: Long, val run: RunId, val root: TurnCheckpoint, val repositories: Map<String, TurnCheckpoint>)

fun ThreadCheckpoints.turns(): List<Turn> {
  val scopesById = scopes.associateBy { it.id }
  val byRun = mutableMapOf<RunId, MutableMap<String, TurnCheckpoint>>()
  for (checkpoint in checkpoints) {
    val run = checkpoint.runId ?: continue
    val path = scopesById[checkpoint.scopeId]?.repositoryPath ?: continue
    if (checkpoint.status == "ready") byRun.getOrPut(run) { mutableMapOf() }[path] = checkpoint
  }
  return checkpoints.mapNotNull { root ->
    val run = root.runId ?: return@mapNotNull null
    val number = root.appRunOrdinal ?: return@mapNotNull null
    if (number < 1 || root.status == "stale" || scopesById[root.scopeId]?.repositoryPath != null) return@mapNotNull null
    val repositories = byRun[run].orEmpty()
    if (root.status != "ready" && repositories.values.none { it.changed }) return@mapNotNull null
    Turn(number, run, root, repositories)
  }.sortedByDescending { it.number }
}

private val TurnCheckpoint.changed get() = files.isNotEmpty() || (filesTotal?.count ?: 0) > 0

enum class Problem { Offline, Denied, Unsupported, NotRepository, NoTurn, MissingBase, Stale, Failed }

sealed interface Read<out T> {
  class Ready<T>(val value: T) : Read<T>
  class Failed(val problem: Problem) : Read<Nothing>
}

private suspend inline fun <T, R> ToolResult<T>.read(transform: (T) -> Read<R>): Read<R> = when (this) {
  is ToolResult.Ok -> transform(value)
  ToolResult.Denied -> Read.Failed(Problem.Denied)
  ToolResult.Unsupported -> Read.Failed(Problem.Unsupported)
  ToolResult.Stale -> Read.Failed(Problem.Stale)
  ToolResult.Disconnected -> Read.Failed(Problem.Offline)
  is ToolResult.Refused -> Read.Failed(when {
    tag.contains("Denied", true) || tag.contains("Forbidden", true) -> Problem.Denied
    tag.contains("NotRepository", true) || message?.contains("not a git repository", true) == true -> Problem.NotRepository
    else -> Problem.Failed
  })
  else -> Read.Failed(Problem.Failed)
}

data class Revision(val id: String, val base: String?, val head: String?, val mergeBase: String?, val hash: String)
private fun DiffSource.revision() = Revision(id, baseRef, headRef, mergeBase, diffHash)

class ChangeFile(val info: DiffFile, val patch: Patch?)
class Repository(val name: String, val root: String, val relative: String, val revision: Revision, val files: List<ChangeFile>)
class Review(val scope: ChangeScope, val repositories: List<Repository>, val truncated: Boolean, val turn: Turn? = null)

private fun Patch.file(): ChangeFile {
  val additions = hunks.sumOf { hunk -> hunk.lines.count { it.old == null } }
  val deletions = hunks.sumOf { hunk -> hunk.lines.count { it.new == null } }
  return ChangeFile(DiffFile(path, previous, if (deleted) "deleted" else null, additions, deletions, null), this)
}

internal suspend fun turnReview(workspace: Workspace, turn: Turn, diff: TurnDiff): Review {
  val budget = PatchBudget()
  val repositories = mutableListOf<Repository>()
  suspend fun add(name: String, root: String, relative: String, raw: String, checkpoint: TurnCheckpoint?) {
    val revision = Revision(checkpoint?.id ?: turn.run.value, null, checkpoint?.ref, null, turn.run.value)
    val files = budget.parse(raw).map { it.file() }
    if (files.isNotEmpty()) repositories += Repository(name, root, relative, revision, files)
  }
  add(workspace.root.substringAfterLast('/'), workspace.root, "", diff.diff, turn.root)
  for (repo in diff.repositories) {
    add(repo.name, repo.repositoryPath, repo.relativePath, repo.diff, turn.repositories[repo.repositoryPath])
  }
  val returned = diff.repositories.filter { it.diff.isNotBlank() }.mapTo(mutableSetOf()) { it.repositoryPath }
  val missing = turn.repositories.any { (path, checkpoint) -> checkpoint.changed && path !in returned }
  val missingRoot = turn.root.changed && diff.diff.isBlank()
  return Review(ChangeScope.Turn(turn.number), repositories, missing || missingRoot || budget.truncated, turn)
}

internal suspend fun DiffPreview.review(scope: ChangeScope): Read<Review> {
  if (sources.isEmpty()) return Read.Failed(if (incomplete) Problem.Failed else Problem.NotRepository)
  val budget = PatchBudget()
  val repos = mutableListOf<Repository>()
  var partial = incomplete
  for (source in sources) {
    if (source.kind == DiffKind.BranchRange && source.baseRef == null && source.files.isEmpty() && source.diff.isEmpty() && !source.truncated) return Read.Failed(Problem.MissingBase)
    partial = partial || source.truncated
    val files = if (source.patchesDeferred) {
      source.files.takeWhile { budget.takeFile() }.map { ChangeFile(it, null) }
    } else {
      val patches = budget.parse(source.diff)
      val byPath = patches.associateBy { it.path }
      if (source.files.isEmpty()) patches.map { it.file() } else {
        val listed = source.files.take(1_000)
        if (listed.size < source.files.size) partial = true
        listed.map { file ->
          val patch = byPath[file.path]
          if (patch == null) partial = true
          ChangeFile(file, patch ?: Patch(file.path, file.previousPath, false, emptyList(), SourceText(""), Omission.Missing, null))
        }
      }
    }
    repos += Repository(source.title, cwd, "", source.revision(), files)
  }
  return Read.Ready(Review(scope, repos, partial || budget.truncated))
}

class Changes(private val tools: HostTools, val workspace: Workspace) {
  private val loads = Semaphore(2)

  suspend fun turns() = tools.checkpoints(workspace).read { withContext(Dispatchers.Default) { Read.Ready(it.turns()) } }

  suspend fun open(scope: ChangeScope, turns: List<Turn> = emptyList()): Read<Review> = withContext(Dispatchers.Default) {
    when (scope) {
      is ChangeScope.Turn -> {
        val turn = turns.firstOrNull { scope.number == null || it.number == scope.number } ?: return@withContext Read.Failed(Problem.NoTurn)
        tools.turnDiff(workspace, turn.number).read { Read.Ready(turnReview(workspace, turn, it)) }
      }
      else -> tools.preview(workspace, scope.kind()).read { it.review(scope) }
    }
  }

  suspend fun patch(review: Review, repo: Repository, file: ChangeFile): Read<Patch> {
    file.patch?.let { return Read.Ready(it) }
    val revision = repo.revision
    return loads.withPermit {
      withContext(Dispatchers.Default) {
        tools.preview(workspace, review.scope.kind(), file.info, revision.base, revision.mergeBase).read { reply ->
          val source = reply.sources.singleOrNull { it.id == revision.id } ?: return@read Read.Failed(Problem.Stale)
          if (source.baseRef != revision.base || source.mergeBase != revision.mergeBase) return@read Read.Failed(Problem.Stale)
          val placeholder = review.scope == ChangeScope.Branch && !revision.mergeBase.isNullOrBlank() && !revision.head.isNullOrBlank() && source.headRef == "HEAD"
          if (source.headRef != revision.head && !placeholder) return@read Read.Failed(Problem.Stale)
          val actual = source.files.singleOrNull { it.path == file.info.path }
          if (source.files.isNotEmpty() && (actual == null || actual.previousPath != file.info.previousPath ||
              actual.fingerprint != null && file.info.fingerprint != null && actual.fingerprint != file.info.fingerprint)) return@read Read.Failed(Problem.Stale)
          val budget = PatchBudget()
          val patch = budget.parse(source.diff, file.info.path).singleOrNull { it.path == file.info.path }
          when {
            source.truncated || reply.incomplete || budget.truncated -> Read.Ready(Patch(file.info.path, file.info.previousPath, false, emptyList(), SourceText(""), Omission.Truncated, null))
            patch == null || patch.previous != null && patch.previous != file.info.previousPath -> Read.Failed(Problem.Stale)
            else -> Read.Ready(patch)
          }
        }
      }
    }
  }

  suspend fun revalidate(review: Review, repo: Repository, file: ChangeFile, shown: Patch): Problem? = withContext(Dispatchers.Default) {
    val turns = if (review.turn == null) emptyList() else when (val result = turns()) {
      is Read.Failed -> return@withContext result.problem
      is Read.Ready -> result.value
    }
    val fresh = when (val result = open(review.scope, turns)) {
      is Read.Failed -> return@withContext result.problem
      is Read.Ready -> result.value
    }
    if (review.turn != fresh.turn) return@withContext Problem.Stale
    val folder = fresh.repositories.singleOrNull { it.root == repo.root && it.revision == repo.revision && it.relative == repo.relative } ?: return@withContext Problem.Stale
    val changed = folder.files.singleOrNull { it.info == file.info } ?: return@withContext Problem.Stale
    when (val result = patch(fresh, folder, changed)) {
      is Read.Failed -> result.problem
      is Read.Ready -> if (result.value.sameContent(shown) && tools.workspace(workspace.thread) == workspace) null else Problem.Stale
    }
  }
}

private fun ChangeScope.kind() = when (this) {
  ChangeScope.Uncommitted -> DiffKind.WorkingTree
  ChangeScope.Branch -> DiffKind.BranchRange
  is ChangeScope.Turn -> error("Turn changes come from checkpoints")
}
