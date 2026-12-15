package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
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
 * Pure reduction of the thread list, following the reference client (client-runtime shellReducer.ts).
 * The list holds active membership only: a removal, or a delta that places a thread anywhere but the
 * active list, drops the row and never says the thread is deleted.
 */
object ShellReducer {
  fun reduce(state: ShellState?, value: ShellStreamValue): ShellReduction =
    when (value) {
      is ShellStreamValue.Snapshot ->
        ShellReduction.Applied(ShellState(retainIdentities(state, value.projects), value.threads, value.olderSettled, emptyMap(), value.sequence))
      is ShellStreamValue.IdentityRefresh -> if (state == null) ShellReduction.Unchanged else refreshIdentities(state, value)
      is ShellStreamValue.Synchronized -> ShellReduction.Unchanged
      ShellStreamValue.SnapshotRequired -> ShellReduction.SnapshotRequired
      is ShellStreamValue.Cursor -> delta(state, value.sequence) { it }
      is ShellStreamValue.ProjectUpdated ->
        delta(state, value.sequence) {
          val id = value.project.id.value
          it.copy(projects = it.projects.put(id, retainIdentity(it.projects[id], value.project)))
        }
      is ShellStreamValue.ProjectRemoved -> delta(state, value.sequence) { it.copy(projects = it.projects.remove(value.projectId.value)) }
      is ShellStreamValue.ThreadUpdated ->
        delta(state, value.sequence) {
          val id = value.thread.id.value
          it.copy(threads = if (value.location == ShellLocation.Active) it.threads.put(id, value.thread) else it.threads.remove(id))
        }
      is ShellStreamValue.ThreadRemoved -> delta(state, value.sequence) { it.copy(threads = it.threads.remove(value.threadId.value)) }
      is ShellStreamValue.ThreadPatched ->
        delta(state, value.sequence) {
          val id = value.threadId.value
          if (value.location != ShellLocation.Active) return@delta it.copy(threads = it.threads.remove(id))
          val held = it.threads[id] ?: return ShellReduction.SnapshotRequired
          it.copy(threads = it.threads.put(id, value.patch.applyTo(held)))
        }
    }

  private inline fun delta(state: ShellState?, sequence: Seq, change: (ShellState) -> ShellState): ShellReduction {
    if (state == null) return ShellReduction.SnapshotRequired
    if (sequence <= state.cursor) return ShellReduction.Unchanged
    return ShellReduction.Applied(change(state).copy(cursor = sequence))
  }

  /** Identity resolves late: a row without one keeps the identity held for the same project at the same root. */
  private fun retainIdentity(previous: Project?, next: Project): Project {
    val held = previous?.repositoryIdentity ?: return next
    if (next.repositoryIdentity != null || previous.workspaceRoot != next.workspaceRoot) return next
    return next.copy(repositoryIdentity = held)
  }

  private fun retainIdentities(state: ShellState?, projects: RecordMap<Project>): RecordMap<Project> {
    if (state == null) return projects
    var out = projects
    projects.forEach { project ->
      val kept = retainIdentity(state.projects[project.id.value], project)
      if (kept !== project) out = out.put(project.id.value, kept)
    }
    return out
  }

  /**
   * Enriches held projects only, matched by id and root. A resolved root takes the refreshed identity
   * exactly, null included; any other root only fills an identity still missing.
   */
  private fun refreshIdentities(state: ShellState, value: ShellStreamValue.IdentityRefresh): ShellReduction {
    var projects = state.projects
    for (incoming in value.projects) {
      val held = projects[incoming.id.value] ?: continue
      if (held.workspaceRoot != incoming.workspaceRoot) continue
      val identity = incoming.repositoryIdentity
      val next =
        when {
          incoming.workspaceRoot in value.roots -> identity
          held.repositoryIdentity == null && identity != null -> identity
          else -> continue
        }
      if (next != held.repositoryIdentity) projects = projects.put(held.id.value, held.copy(repositoryIdentity = next))
    }
    return if (projects === state.projects) ShellReduction.Unchanged else ShellReduction.Applied(state.copy(projects = projects))
  }
}
