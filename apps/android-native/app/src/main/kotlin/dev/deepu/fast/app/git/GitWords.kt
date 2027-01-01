package dev.deepu.fast.app.git

import dev.deepu.fast.core.git.GitOperation
import dev.deepu.fast.core.git.GitStatus

internal object GitWords {
  const val title = "Git"
  const val close = "Close Git"
  const val refresh = "Refresh Git status"
  const val loading = "Checking Git status…"
  const val noRepo = "This folder is not a Git repository."
  const val detached = "Detached HEAD"
  const val readOnly = "Read only"
  const val push = "Push"
  const val pull = "Pull"
  const val commit = "Commit"
  const val commitPush = "Commit & Push"
  const val confirm = "Confirm push"
  const val cancel = "Cancel"
  const val message = "Commit message"
  const val commitScope = "Includes all changed and untracked files."
  const val invalidMessage = "Use up to 10,000 characters."
  const val quickCommit = "Quick commit"
  const val branches = "Branches"
  const val search = "Search branches"
  const val searching = "Finding branches…"
  const val empty = "No matching branches"
  const val more = "More branches"
  const val create = "Create branch"
  const val createAndSwitch = "Create and switch"
  const val name = "New branch name"
  const val invalidName = "Enter a valid Git branch name."
  const val current = "Current branch"
  const val occupied = "In another worktree"
  const val remote = "Remote"
  const val local = "Local"

  fun ahead(count: Int) = "$count ahead"
  fun behind(count: Int) = "$count behind"
  fun changes(status: GitStatus): String {
    val changed = when (status.changedFiles) {
      null -> if (status.dirty) "Uncommitted changes" else "Working tree clean"
      0 -> "Working tree clean"
      1 -> "1 changed file"
      else -> "${status.changedFiles} changed files"
    }
    return status.stagedFiles?.let { "$changed · $it staged" } ?: changed
  }

  fun progress(operation: GitOperation) = when (operation) {
    GitOperation.Checkout -> "Switching branches…"
    GitOperation.CreateWorktree -> "Creating worktree…"
    GitOperation.LinkWorktree -> "Linking worktree…"
    GitOperation.Create -> "Creating branch…"
    GitOperation.Commit -> "Committing…"
    GitOperation.CommitPush -> "Committing and pushing…"
    GitOperation.Pull -> "Pulling changes…"
    GitOperation.Push -> "Pushing changes…"
    GitOperation.CreatePr -> "Creating pull request…"
  }
}
