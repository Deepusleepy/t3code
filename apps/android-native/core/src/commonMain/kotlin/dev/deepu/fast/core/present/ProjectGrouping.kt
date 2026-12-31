package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId

enum class ProjectGroupingMode { Repository, RepositoryPath, Separate }

data class ProjectRef(val environmentId: EnvironmentId, val projectId: ProjectId)

data class ProjectCheckout(
  val ref: ProjectRef,
  val title: String,
  val updatedAtMs: Long,
  val canonicalKey: String? = null,
  val repositoryName: String? = null,
  val relativeFolder: String? = null,
  val windows: Boolean = false,
  val isScratch: Boolean = false,
  val archived: Boolean = false,
  val pinned: Boolean = false,
) {
  fun scopeKey(mode: ProjectGroupingMode = ProjectGroupingMode.Repository): String {
    if (isScratch) return "\u0000no-project"
    if (mode == ProjectGroupingMode.Separate || canonicalKey.isNullOrBlank() || '\u0000' in canonicalKey) {
      val host = ref.environmentId.value
      return "\u0000physical:${host.length}:$host:${ref.projectId.value}"
    }
    if (mode != ProjectGroupingMode.RepositoryPath || relativeFolder.isNullOrEmpty()) return canonicalKey
    val path = if (windows) relativeFolder.lowercase() else relativeFolder
    return "$canonicalKey::$path"
  }
}

data class LogicalProjectScope(
  val key: String,
  val title: String,
  val representative: ProjectCheckout,
  val members: Set<ProjectRef>,
  val latestActivityMs: Long,
  val hasNonArchived: Boolean,
  val pinned: Boolean,
)

private class ScopeBuilder(val key: String, val first: ProjectCheckout) {
  val members = linkedSetOf<ProjectRef>()
  var representative = first
  var pinned = false
  var sharedTitle = true
  var latestProject = Long.MIN_VALUE
  var latestThread = Long.MIN_VALUE

  fun add(project: ProjectCheckout) {
    members.add(project.ref)
    if (project.title != first.title) sharedTitle = false
    if (!project.archived) {
      if (project.pinned) pinned = true
      latestProject = maxOf(latestProject, project.updatedAtMs)
    }
    if (representativeOrder.compare(project, representative) < 0) representative = project
  }

  fun build(): LogicalProjectScope {
    val title = when {
      first.isScratch -> "No project"
      sharedTitle || key != representative.canonicalKey -> representative.title
      else -> representative.repositoryName ?: representative.title
    }
    val activity = when {
      latestThread != Long.MIN_VALUE -> latestThread
      latestProject != Long.MIN_VALUE -> latestProject
      else -> representative.updatedAtMs
    }
    return LogicalProjectScope(key, title, representative, members, activity, !representative.archived, pinned)
  }
}

private val representativeOrder = compareBy<ProjectCheckout>(
  { it.archived }, { it.relativeFolder != "" }, { it.ref.environmentId.value }, { it.ref.projectId.value },
)

private val activityOrder = compareByDescending<LogicalProjectScope> { it.latestActivityMs }.thenBy { it.title }.thenBy { it.key }

internal class ProjectIndex<T> {
  private val byHost = HashMap<String, MutableMap<String, T>>()

  operator fun set(ref: ProjectRef, value: T) {
    byHost.getOrPut(ref.environmentId.value) { HashMap() }[ref.projectId.value] = value
  }

  operator fun get(row: ThreadListRow): T? = byHost[row.ref.environmentId.value]?.get(row.projectId.value)
}

fun logicalProjectScopes(
  projects: List<ProjectCheckout>,
  rows: List<ThreadListRow>,
  mode: ProjectGroupingMode = ProjectGroupingMode.Repository,
  disabledEnvironmentIds: Set<String> = emptySet(),
  environmentId: EnvironmentId? = null,
): List<LogicalProjectScope> {
  val groups = HashMap<String, ScopeBuilder>()
  val index = ProjectIndex<ScopeBuilder>()
  for (project in projects) {
    val host = project.ref.environmentId
    if (host.value in disabledEnvironmentIds || environmentId != null && environmentId != host) continue
    val key = project.scopeKey(mode)
    val group = groups.getOrPut(key) { ScopeBuilder(key, project) }
    group.add(project)
    if (!project.archived) index[project.ref] = group
  }
  for (row in rows) {
    val group = index[row] ?: continue
    group.latestThread = maxOf(group.latestThread, row.updatedAtEpochMs)
  }
  return groups.values.map { it.build() }.sortedWith(activityOrder)
}
