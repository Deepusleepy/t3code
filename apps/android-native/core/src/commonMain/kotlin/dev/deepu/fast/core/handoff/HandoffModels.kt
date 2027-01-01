package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.present.ProjectCheckout

data class HandoffFolder(val id: ProjectId, val title: String, val path: String, internal val fromPeer: Boolean = false)

data class HandoffTarget(
  val environmentId: EnvironmentId,
  val label: String,
  val folders: List<HandoffFolder>,
  val suggested: ProjectId?,
  val unavailable: String? = null,
  val reason: String? = null,
  val scratch: Boolean = false,
)

sealed interface HandoffState {
  data object Loading : HandoffState
  data class AwaitingAdoption(val error: String? = null) : HandoffState
  data object Adopting : HandoffState
  data class Choosing(
    val targets: List<HandoffTarget>,
    val requestId: String? = null,
    internal val checkedItemId: String? = requestId,
  ) : HandoffState
  data class Starting(val label: String) : HandoffState
  sealed interface Move : HandoffState {
    val id: String
    val label: String
  }
  data class Pending(override val id: String, override val label: String) : Move
  data class Departing(override val id: String, override val label: String, val confirming: Boolean) : Move
  data class Moved(override val id: String, override val label: String, val destination: ThreadRef) : Move
  data class Failed(val message: String, val id: String? = null) : HandoffState
  data object Cancelling : HandoffState
  data object Cancelled : HandoffState
}

internal data class HandoffOption(
  val environmentId: EnvironmentId,
  val label: String,
  val projectId: ProjectId?,
  val reason: String?,
  val selectionRequired: Boolean,
  val choices: List<HandoffFolder>,
  val scratch: Boolean = false,
)

internal data class StartMove(val threadId: ThreadId, val environmentId: EnvironmentId, val projectId: ProjectId?, val requestId: String?)
internal data class MoveRequest(val threadId: ThreadId, val itemId: String)
internal data class RequestStatus(val request: MoveRequest, val pending: Boolean)
internal data class CancelMove(val threadId: ThreadId, val handoffId: String)
internal data class Transfer(val environmentId: EnvironmentId, val state: HandoffState)
internal data class SourceThread(val id: ThreadId, val transfer: Transfer?, val fenced: Boolean)

internal fun HandoffOption.target(
  source: ProjectCheckout,
  projects: List<Project>,
  scratchRoot: String?,
): HandoffTarget {
  fun unavailable(message: String) = HandoffTarget(environmentId, label, emptyList(), null, message)
  if (environmentId == source.ref.environmentId) return unavailable("This is the current computer.")
  if (reason != null && !selectionRequired) return unavailable(reason)

  if (scratch && projectId == null && reason == null && !selectionRequired && choices.isEmpty()) {
    return HandoffTarget(environmentId, label, emptyList(), null, scratch = true)
  }

  val folders = choices.associateByTo(linkedMapOf()) { it.id }
  val checkouts = mutableMapOf<ProjectId, ProjectCheckout>()
  for (project in projects) {
    val checkout = project.checkout(environmentId, scratchRoot)
    if (checkout.isScratch || checkout.archived) continue
    val folder = folders.getOrPut(project.id) {
      HandoffFolder(project.id, project.title, project.workspaceRoot, project.id == projectId)
    }
    if (folder.path == project.workspaceRoot && checkout.canonicalKey != null && checkout.relativeFolder != null) {
      checkouts[project.id] = checkout
    }
  }
  if (projectId != null && projectId !in folders) {
    folders[projectId] = HandoffFolder(projectId, "Repository on $label", projectId.value, fromPeer = true)
  }
  if (folders.isEmpty()) return unavailable(reason ?: "Add a project on this computer first.")

  val suggested = when {
    projectId != null && !selectionRequired && choices.all { it.id == projectId } -> projectId
    source.relativeFolder == null || checkouts.size != folders.size -> null
    else -> checkouts.values.singleOrNull {
      it.canonicalKey == source.canonicalKey && source.relativeFolder.equals(it.relativeFolder, ignoreCase = source.windows || it.windows)
    }?.ref?.projectId
  }
  return HandoffTarget(environmentId, label, folders.values.toList(), suggested, reason = reason)
}
