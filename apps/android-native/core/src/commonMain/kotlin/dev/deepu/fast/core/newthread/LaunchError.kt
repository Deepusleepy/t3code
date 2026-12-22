package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.evidence.JsonTree

/**
 * A host's error to a launch. A host can answer with one after it made the thread, for example when it cannot read back what it
 * just stored, so only some errors prove that nothing was started. [words] is what the host says went wrong.
 */
internal class LaunchError private constructor(private val cause: String?, private val operation: String?, private val under: String?, val words: String?) {
  /**
   * Whether this proves that no launch of the thread was accepted. [sentBefore] says the same request may have arrived earlier:
   * then only the orchestrator's own no to it counts, since every check before that says nothing of the earlier one. [tried]
   * says another request for the same thread went first: then a no the host only repeats may be to a thread that exists.
   */
  fun provesNothingStarted(sentBefore: Boolean, tried: Boolean): Boolean =
    when {
      operation == CREATE && under == REPEATED -> !tried
      operation == CREATE && under in REJECTIONS -> true
      sentBefore -> false
      operation != null -> operation in BEFORE_CREATE
      else -> cause in CHECKS
    }

  /** Whether the host could not start a new worktree from the branch it was asked to. */
  val refusesBase: Boolean
    get() = cause == NO_SUCH_BASE || cause == NO_BASE

  companion object {
    private const val NO_SUCH_BASE = "ThreadLaunchBaseRefError"
    private const val NO_BASE = "ThreadLaunchBaseRefRequiredError"
    private const val CREATE = "create-thread"
    private const val REPEATED = "OrchestratorCommandPreviouslyRejectedError"
    private const val LAUNCH_ERROR = "ThreadLaunchError"

    /** Upstream's `dispatchWasNotAccepted` for a command that creates a thread. */
    private val REJECTIONS =
      setOf(
        "OrchestratorCommandRejectedError", "OrchestratorProviderAdapterError", "OrchestratorThreadAboveModeLimitError", "OrchestratorProviderSelectionBusyError",
        "OrchestratorRuntimeModeAboveCeilingError",
      )
    private val BEFORE_CREATE = setOf("resolve-project", "read-receipt", "provision-worktree")
    private val CHECKS =
      setOf(
        "ThreadManagementProviderInstanceDisabledError", "AttachmentClaimError", "TaskFolderError", NO_SUCH_BASE, NO_BASE,
        "ThreadLaunchBranchExistsError", "ThreadLaunchBranchConflictError", "ThreadLaunchNotRepositoryError", "ThreadLaunchRepositoryUnusableError",
      )
    private val OPERATION = Regex("failed during ([a-z-]+)\\.$")

    fun of(raw: String?): LaunchError {
      val error = raw?.let(JsonTree::parse) as? JsonTree.Obj
      val cause = error?.get("cause") as? JsonTree.Obj
      val name = cause?.string("name")
      val said = error?.string("message")
      if (name != LAUNCH_ERROR) return LaunchError(name, null, null, said)
      val under = cause["cause"]
      val why = (under as? JsonTree.Str)?.value ?: (under as? JsonTree.Obj)?.string("message")
      return LaunchError(name, cause.string("message")?.let { OPERATION.find(it) }?.groupValues?.get(1) ?: "", (under as? JsonTree.Obj)?.string("name"), why ?: said)
    }
  }
}
