package dev.deepu.fast.core.git

data class GitStatus(
  val isRepo: Boolean,
  val branch: String?,
  val isDefault: Boolean,
  val hasUpstream: Boolean,
  val ahead: Int,
  val behind: Int,
  val dirty: Boolean,
  val changedFiles: Int?,
  val stagedFiles: Int?,
  val root: String?,
  val files: List<String> = emptyList(),
  val isProtected: Boolean = false,
) {
  val guarded get() = isDefault || isProtected
  fun accepts(paths: Set<String>?) = files.isNotEmpty() && (paths == null || paths.isNotEmpty() && files.containsAll(paths))
}

data class GitBranch(val name: String, val remote: Boolean, val current: Boolean, val worktree: String?)

internal data class GitPage(val refs: List<GitBranch>, val next: Int?)

enum class GitOperation { Checkout, Create, CreateWorktree, LinkWorktree, Commit, CommitPush, Push, Pull, CreatePr }

sealed interface GitAction {
  val operation: GitOperation

  data class Checkout(val branch: GitBranch) : GitAction {
    override val operation = GitOperation.Checkout
  }

  data class Create(val name: String) : GitAction {
    override val operation = GitOperation.Create
  }

  data class CreateWorktree(val name: String) : GitAction {
    override val operation = GitOperation.CreateWorktree
  }

  data object RetryLink : GitAction { override val operation = GitOperation.LinkWorktree }

  data class Commit(val message: String?, val push: Boolean = false, val paths: Set<String>? = null) : GitAction {
    override val operation = if (push) GitOperation.CommitPush else GitOperation.Commit
  }

  data object Push : GitAction { override val operation = GitOperation.Push }
  data object Pull : GitAction { override val operation = GitOperation.Pull }
  data object CreatePr : GitAction { override val operation = GitOperation.CreatePr }
}

data class CreatedWorktree(val path: String, val branch: String)

data class GitResult(val operation: GitOperation, val message: String, val prUrl: String? = null)

data class GitDraft(val message: String = "", val excluded: Set<String> = emptySet()) {
  fun paths(files: List<String>): Set<String>? {
    if (files.isEmpty()) return emptySet()
    if (files.none { it in excluded }) return null
    return files.toSet() - excluded
  }
}

data class GitState(
  val status: GitStatus? = null,
  val draft: GitDraft = GitDraft(),
  val refreshing: Boolean = false,
  val statusError: String? = null,
  val query: String = "",
  val branches: List<GitBranch> = emptyList(),
  val next: Int? = null,
  val searching: Boolean = false,
  val branchError: String? = null,
  val canWrite: Boolean = false,
  val canSwitch: Boolean = false,
  val busy: GitOperation? = null,
  val progress: String? = null,
  val result: GitResult? = null,
  val error: String? = null,
  val unlinked: CreatedWorktree? = null,
  val worktreeBlocker: String? = null,
) {
  val ready get() = canWrite && status?.isRepo == true && !refreshing && statusError == null && busy == null
}

fun validCommitMessage(message: String): Boolean = message.trim().length in 1..10_000 && '\u0000' !in message

fun validBranchName(name: String): Boolean =
  name.isNotEmpty() && name != "HEAD" && name != "@" && !name.startsWith('-') && !name.endsWith('.') &&
    ".." !in name && "@{" !in name && name.none { it <= ' ' || it == '\u007f' || it in "~^:?*[\\" } &&
    name.split('/').none { it.isEmpty() || it.startsWith('.') || it.endsWith(".lock") }
