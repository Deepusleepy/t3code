package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.newthread.matchDraftProject
import dev.deepu.fast.core.present.ProjectCheckout

data class HandoffFolder(val id: ProjectId, val title: String, val path: String, internal val fromPeer: Boolean = false)

data class HandoffTarget(
  val environmentId: EnvironmentId,
  val label: String,
  val folders: List<HandoffFolder>,
  val suggested: ProjectId?,
  val scratch: Boolean,
  val unavailable: String?,
)

sealed interface HandoffState {
  data object Loading : HandoffState
  data class Choosing(val targets: List<HandoffTarget>) : HandoffState
  data class Starting(val label: String) : HandoffState
  data class Pending(val id: String, val label: String) : HandoffState
  data class Departing(val label: String, val confirming: Boolean) : HandoffState
  data class Moved(val label: String, val destination: ThreadRef) : HandoffState
  data class Failed(val message: String, val id: String? = null) : HandoffState
  data object Cancelling : HandoffState
  data object Cancelled : HandoffState
}

internal data class HandoffOptions(val options: List<HandoffOption>, val scratch: Boolean)
internal data class HandoffOption(
  val environmentId: EnvironmentId,
  val label: String,
  val projectId: ProjectId?,
  val reason: String?,
  val selectionRequired: Boolean,
  val choices: List<HandoffFolder>,
)

internal data class StartMove(val threadId: ThreadId, val environmentId: EnvironmentId, val projectId: ProjectId?)
internal data class CancelMove(val threadId: ThreadId, val handoffId: String)
internal data class Transfer(val environmentId: EnvironmentId, val state: HandoffState)
internal data class SourceThread(val id: ThreadId, val transfer: Transfer?, val fenced: Boolean)

internal fun HandoffOption.target(
  source: ProjectCheckout,
  scratch: Boolean,
  online: Boolean,
  projects: List<Project>,
  scratchRoot: String?,
): HandoffTarget {
  fun target(folders: List<HandoffFolder> = emptyList(), match: ProjectId? = null, blocked: String? = null) =
    HandoffTarget(environmentId, label, folders, match, scratch, blocked)

  if (environmentId == source.ref.environmentId) return target(blocked = "This is the current computer.")
  if (!online) return target(blocked = "This computer is offline.")
  if (reason != null && !selectionRequired) return target(blocked = reason)
  if (scratch) return target()

  val checkouts = projects.map { it.checkout(environmentId, scratchRoot) }
  val excluded = checkouts.filter { it.isScratch || it.archived }.mapTo(mutableSetOf()) { it.ref.projectId }
  val folders = (choices + projects.map { HandoffFolder(it.id, it.title, it.workspaceRoot) })
    .distinctBy { it.id }.filterNot { it.id in excluded }
  if (folders.isEmpty()) return target(blocked = reason ?: "Add a project on this computer first.")
  val match = matchDraftProject(source, environmentId, checkouts.filter { it.ref.projectId !in excluded })
    ?.takeIf { it.canonicalKey != null && it.canonicalKey == source.canonicalKey }
  val suggested = projectId?.takeIf { id -> folders.any { it.id == id } } ?: match?.ref?.projectId
  return target(folders, suggested)
}
