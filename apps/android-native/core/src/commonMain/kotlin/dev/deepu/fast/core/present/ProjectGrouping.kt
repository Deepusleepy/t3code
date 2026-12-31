package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef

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
  val workspacePath: String? = null,
) {
  internal val physicalKey = "\u0000physical:${ref.environmentId.value.length}:${ref.environmentId.value}:" +
    (workspacePath ?: "\u0000${ref.projectId.value}")

  fun scopeKey(mode: ProjectGroupingMode = ProjectGroupingMode.Repository): String {
    if (isScratch) return "\u0000no-project"
    if (mode == ProjectGroupingMode.Separate || canonicalKey.isNullOrBlank() || '\u0000' in canonicalKey) return physicalKey
    if (mode != ProjectGroupingMode.RepositoryPath || relativeFolder.isNullOrEmpty()) return canonicalKey
    val path = if (windows) relativeFolder.lowercase() else relativeFolder
    return "$canonicalKey::$path"
  }
}

private val freshness = compareBy<ProjectCheckout>({ it.updatedAtMs }, { it.ref.projectId.value })

internal fun List<ProjectCheckout>.resolvedCheckout(): ProjectCheckout {
  if (size == 1) return first()
  val winner = maxWith(freshness)
  if (winner.canonicalKey != null) return winner
  val repo = filter { it.canonicalKey != null }.maxWithOrNull(freshness) ?: return winner
  return winner.copy(canonicalKey = repo.canonicalKey, repositoryName = repo.repositoryName, relativeFolder = repo.relativeFolder)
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
    if (project.pinned) pinned = true
    if (project.title != first.title) sharedTitle = false
    if (!project.archived) latestProject = maxOf(latestProject, project.updatedAtMs)
    if (representativeOrder.compare(project, representative) < 0) representative = project
  }

  fun build(): LogicalProjectScope {
    val title = when {
      first.isScratch -> "No project"
      sharedTitle || key != representative.canonicalKey -> representative.title
      else -> representative.repositoryName ?: representative.title
    }
    val activity = when {
      !representative.archived && latestThread != Long.MIN_VALUE -> latestThread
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
  folderSendTimes: Map<ThreadRef, Long> = emptyMap(),
): List<LogicalProjectScope> {
  val groups = HashMap<String, ScopeBuilder>()
  val index = ProjectIndex<ScopeBuilder>()
  val registrations = projects.groupBy { it.physicalKey }
  val checkouts = registrations.values.map { it.resolvedCheckout() }
  val spellings = if (mode == ProjectGroupingMode.RepositoryPath) posixFolders(checkouts) else emptyMap()
  for (project in checkouts) {
    val host = project.ref.environmentId
    if (host.value in disabledEnvironmentIds || environmentId != null && environmentId != host) continue
    val key = project.folderKey(mode, spellings)
    val group = groups.getOrPut(key) { ScopeBuilder(key, project) }
    group.add(project)
    for (alias in registrations.getValue(project.physicalKey)) {
      group.members.add(alias.ref)
      index[alias.ref] = group
    }
  }
  for (row in rows) {
    val group = index[row] ?: continue
    group.latestThread = maxOf(group.latestThread, row.folderSendTimeMs(folderSendTimes))
  }
  return groups.values.map { it.build() }.sortedWith(activityOrder)
}

private fun posixFolders(projects: List<ProjectCheckout>): Map<String, Set<String>> {
  val spellings = HashMap<String, MutableSet<String>>()
  for (project in projects) {
    if (project.windows || project.isScratch || project.relativeFolder.isNullOrEmpty() || project.canonicalKey == null) continue
    val folded = "${project.canonicalKey}::${project.relativeFolder.lowercase()}"
    spellings.getOrPut(folded) { linkedSetOf() }.add(project.relativeFolder)
  }
  return spellings
}

private fun ProjectCheckout.folderKey(mode: ProjectGroupingMode, spellings: Map<String, Set<String>>): String {
  val key = scopeKey(mode)
  if (spellings.isEmpty() || isScratch || key == physicalKey || relativeFolder.isNullOrEmpty()) return key
  val folded = "$canonicalKey::${relativeFolder.lowercase()}"
  val matches = spellings[folded] ?: return folded
  if (matches.size == 1) return folded
  val path = if (!windows || relativeFolder in matches) relativeFolder else matches.min()
  return "$canonicalKey::$path"
}
