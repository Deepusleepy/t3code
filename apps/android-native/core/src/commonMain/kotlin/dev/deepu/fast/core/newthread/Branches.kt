package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.lane.wire.BranchList

/** A branch a new worktree can start from, by the name its host gives it. */
data class Branch(val name: String, val isCurrent: Boolean = false, val isDefault: Boolean = false, val isRemote: Boolean = false)

internal sealed interface BranchAnswer {
  data object Reading : BranchAnswer

  data object Failed : BranchAnswer

  data object NoRepository : BranchAnswer

  /** [branches] are the first the host lists, the current and the default one before all others. [hasMore] says it has others. */
  data class Repository(val branches: List<Branch>, val hasMore: Boolean, val hasRemote: Boolean) : BranchAnswer {
    /** Where the official apps start a new worktree when the user picked nothing. The default may only exist on the remote. */
    val base: Branch?
      get() = branches.firstOrNull { it.isDefault } ?: branches.firstOrNull { it.isCurrent && !it.isRemote }
  }
}

internal fun BranchList.answer(): BranchAnswer = if (isRepo) BranchAnswer.Repository(branches(), nextCursor != null, hasPrimaryRemote) else BranchAnswer.NoRepository

internal fun BranchList.branches(): List<Branch> = refs.map { Branch(it.name, it.current, it.isDefault, it.isRemote == true) }

internal const val BRANCHES_SHOWN = 30L
