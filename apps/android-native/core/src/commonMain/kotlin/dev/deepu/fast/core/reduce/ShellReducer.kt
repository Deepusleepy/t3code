package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue

sealed interface ShellReduction {
  data class Applied(val state: ShellState) : ShellReduction

  /** Nothing to change: a completion marker, or a delta at or below the applied sequence. */
  data object Unchanged : ShellReduction

  /** The held list cannot absorb this value. The stream must ask for a fresh snapshot. */
  data object SnapshotRequired : ShellReduction
}

/**
 * Pure reduction of the thread list. The list holds active membership only: an archive move and a
 * removal both drop the row and never say the thread is deleted.
 */
object ShellReducer {
  fun reduce(state: ShellState?, value: ShellStreamValue): ShellReduction =
    when (value) {
      is ShellStreamValue.Snapshot ->
        ShellReduction.Applied(ShellState(value.projects, value.threads, value.olderSettled, emptyMap(), value.sequence))
      is ShellStreamValue.IdentityRefresh -> if (state == null) ShellReduction.Unchanged else refreshIdentities(state, value)
      is ShellStreamValue.Synchronized -> ShellReduction.Unchanged
      ShellStreamValue.SnapshotRequired -> ShellReduction.SnapshotRequired
      is ShellStreamValue.Cursor -> delta(state, value.sequence) { it }
      is ShellStreamValue.ProjectUpdated ->
        delta(state, value.sequence) {
          val id = value.project.id.value
          it.copy(projects = it.projects.put(id, keepIdentity(it.projects[id], value.project)))
        }
      is ShellStreamValue.ProjectRemoved -> delta(state, value.sequence) { it.copy(projects = it.projects.remove(value.projectId.value)) }
      is ShellStreamValue.ThreadUpdated ->
        delta(state, value.sequence) {
          val id = value.thread.id.value
          it.copy(threads = if (value.location == ShellLocation.Archive) it.threads.remove(id) else it.threads.put(id, value.thread))
        }
      is ShellStreamValue.ThreadRemoved ->
        delta(state, value.sequence) {
          if (value.location == ShellLocation.Archive) it else it.copy(threads = it.threads.remove(value.threadId.value))
        }
      is ShellStreamValue.ThreadPatched ->
        delta(state, value.sequence) {
          if (value.location == ShellLocation.Archive) return@delta it
          val id = value.threadId.value
          val held = it.threads[id] ?: return ShellReduction.SnapshotRequired
          it.copy(threads = it.threads.put(id, value.patch.applyTo(held)))
        }
    }

  private inline fun delta(state: ShellState?, sequence: Seq, change: (ShellState) -> ShellState): ShellReduction {
    if (state == null) return ShellReduction.SnapshotRequired
    if (sequence <= state.cursor) return ShellReduction.Unchanged
    return ShellReduction.Applied(change(state).copy(cursor = sequence))
  }

  private fun keepIdentity(previous: Project?, next: Project): Project {
    if (next.identityKnown || previous == null || !previous.identityKnown) return next
    if (previous.workspaceRoot != next.workspaceRoot) return next
    return next.copy(repositoryIdentity = previous.repositoryIdentity, identityKnown = true)
  }

  private fun refreshIdentities(state: ShellState, value: ShellStreamValue.IdentityRefresh): ShellReduction {
    var projects = state.projects
    for (incoming in value.projects) {
      if (incoming.workspaceRoot !in value.roots) continue
      val matching = ArrayList<Project>()
      projects.forEach { if (it.workspaceRoot == incoming.workspaceRoot) matching.add(it) }
      for (held in matching) projects = projects.put(held.id.value, held.copy(repositoryIdentity = incoming.repositoryIdentity, identityKnown = true))
    }
    return if (projects === state.projects) ShellReduction.Unchanged else ShellReduction.Applied(state.copy(projects = projects))
  }
}
