package dev.deepu.fast.core.sync

import dev.deepu.fast.core.net.MalformedWire
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.net.withAll
import kotlinx.serialization.json.JsonObject

/** The thread-list projection of one environment. Mutated only on the writer. */
class ShellState {
  var sequence: Long? = null
  val projects = LinkedHashMap<String, JsonObject>()
  val threads = LinkedHashMap<String, JsonObject>()
  val archived = LinkedHashMap<String, JsonObject>()
  val dirtyProjects = HashSet<String>()
  val dirtyThreads = HashSet<String>()
  var replaced = false
  var olderSettledTotalCount: Int = 0
  var olderSettledLoadedCount: Int = 0
  var olderSettledCutoffAt: String? = null

  val remainingOlderSettledCount: Int
    get() = (olderSettledTotalCount - olderSettledLoadedCount).coerceAtLeast(0)

  fun clearChanges() {
    dirtyProjects.clear()
    dirtyThreads.clear()
    replaced = false
  }
}

sealed interface ShellOutcome {
  data object Applied : ShellOutcome

  data object Ignored : ShellOutcome

  data class Synchronized(val throughSequence: Long?) : ShellOutcome

  data object SnapshotRequired : ShellOutcome
}

object ShellReducer {
  /**
   * Applies one `subscribeShell` stream value. [resumedWithoutSnapshot] says whether this stream
   * resumed from retained rows and has not seen an authoritative snapshot.
   */
  fun apply(state: ShellState, rawValue: JsonObject): ShellOutcome {
    val value = WireCompaction.expandShellStreamItem(rawValue)
    val applied = state.sequence
    fun isStale(sequence: Long) = applied != null && sequence <= applied
    return when (val kind = value.requireString("kind")) {
      "snapshot" -> {
        if (value.containsKey("resolvedRepositoryIdentityRoots")) {
          enrichIdentities(state, value)
          return ShellOutcome.Applied
        }
        val snapshot = value.obj("snapshot") ?: throw MalformedWire("shell snapshot without body")
        val sequence = snapshot.long("snapshotSequence") ?: throw MalformedWire("snapshot without sequence")
        val projects = snapshot.array("projects") ?: throw MalformedWire("snapshot without projects")
        val threads = snapshot.array("threads") ?: throw MalformedWire("snapshot without threads")
        val archived = snapshot.array("archivedThreads").orEmpty()
        state.projects.clear()
        state.threads.clear()
        state.archived.clear()
        for (project in projects) (project as JsonObject).let { state.projects[it.requireString("id")] = it }
        for (thread in threads) (thread as JsonObject).let { state.threads[it.requireString("id")] = it }
        for (thread in archived) (thread as JsonObject).let { state.archived[it.requireString("id")] = it }
        val older = snapshot.obj("olderSettled")
        state.olderSettledTotalCount = older?.long("totalCount")?.toInt() ?: 0
        state.olderSettledLoadedCount = 0
        state.olderSettledCutoffAt = older?.string("cutoffAt")
        state.sequence = sequence
        state.replaced = true
        ShellOutcome.Applied
      }
      "project.updated" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isStale(sequence)) return ShellOutcome.Ignored
        val project = value.obj("project") ?: throw MalformedWire("project.updated without project")
        val id = project.requireString("id")
        state.projects[id] = state.projects[id]?.let { keepIdentity(it, project) } ?: project
        state.dirtyProjects.add(id)
        state.sequence = sequence
        ShellOutcome.Applied
      }
      "project.removed" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isStale(sequence)) return ShellOutcome.Ignored
        val id = value.requireString("projectId")
        state.projects.remove(id)
        state.dirtyProjects.add(id)
        state.sequence = sequence
        ShellOutcome.Applied
      }
      "thread.updated" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isStale(sequence)) return ShellOutcome.Ignored
        val thread = value.obj("thread") ?: throw MalformedWire("thread.updated without thread")
        val id = thread.requireString("id")
        if (value.string("location") == "archive") {
          state.threads.remove(id)
          state.archived[id] = thread
        } else {
          state.archived.remove(id)
          state.threads[id] = thread
        }
        state.dirtyThreads.add(id)
        state.sequence = sequence
        ShellOutcome.Applied
      }
      "thread.patched" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isStale(sequence)) return ShellOutcome.Ignored
        val id = value.requireString("threadId")
        val patch = value.obj("patch") ?: throw MalformedWire("thread.patched without patch")
        val target = if (value.string("location") == "archive") state.archived else state.threads
        val existing = target[id]
        if (existing == null) {
          if (value.string("location") == "archive") {
            state.sequence = sequence
            return ShellOutcome.Applied
          }
          return ShellOutcome.SnapshotRequired
        }
        target[id] = existing.withAll(patch)
        state.dirtyThreads.add(id)
        state.sequence = sequence
        ShellOutcome.Applied
      }
      "thread.removed" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("delta without sequence")
        if (isStale(sequence)) return ShellOutcome.Ignored
        val id = value.requireString("threadId")
        if (value.string("location") == "archive") state.archived.remove(id) else state.threads.remove(id)
        state.dirtyThreads.add(id)
        state.sequence = sequence
        ShellOutcome.Applied
      }
      "cursor" -> {
        val sequence = value.long("sequence") ?: throw MalformedWire("cursor without sequence")
        if (!isStale(sequence)) state.sequence = sequence
        ShellOutcome.Applied
      }
      "synchronized" -> ShellOutcome.Synchronized(value.long("throughSequence"))
      "snapshot-required" -> ShellOutcome.SnapshotRequired
      else -> throw MalformedWire("unknown shell kind $kind")
    }
  }

  private fun keepIdentity(previous: JsonObject, next: JsonObject): JsonObject {
    if (next.containsKey("repositoryIdentity")) return next
    val identity = previous["repositoryIdentity"] ?: return next
    if (previous.string("workspaceRoot") != next.string("workspaceRoot")) return next
    return next.withAll(mapOf("repositoryIdentity" to identity))
  }

  private fun enrichIdentities(state: ShellState, value: JsonObject) {
    val roots = value.array("resolvedRepositoryIdentityRoots").orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.toSet()
    val incoming = value.obj("snapshot")?.array("projects").orEmpty().mapNotNull { it as? JsonObject }
    for (project in incoming) {
      val root = project.string("workspaceRoot") ?: continue
      if (root !in roots) continue
      val identity = project["repositoryIdentity"] ?: kotlinx.serialization.json.JsonNull
      for ((id, held) in state.projects) {
        if (held.string("workspaceRoot") == root) {
          state.projects[id] = held.withAll(mapOf("repositoryIdentity" to identity))
          state.dirtyProjects.add(id)
        }
      }
    }
  }
}
