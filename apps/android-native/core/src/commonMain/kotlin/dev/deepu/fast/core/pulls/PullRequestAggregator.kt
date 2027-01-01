package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef

enum class PullsFilter { All, Open, Draft, NeedsReview, MergedOrClosed }
enum class PullsSort { Updated, Created, Oldest }

data class PullRequestFilter(
  val state: PullsFilter = PullsFilter.Open,
  val repository: String? = null,
  val computer: EnvironmentId? = null,
  val sort: PullsSort = PullsSort.Updated,
  val authored: Boolean = false,
) {
  internal fun matches(entry: PullRequestEntry): Boolean {
    if (repository != null && !entry.ref.key.repository.equals(repository, true) && !entry.ref.key.repositoryKey.equals(repository, true)) return false
    if (authored && (entry.viewer == null || !entry.viewer.equals(entry.author?.login, true))) return false
    return when (state) {
      PullsFilter.All -> true
      PullsFilter.Open -> entry.open
      PullsFilter.Draft -> entry.state == PullRequestState.Draft
      PullsFilter.NeedsReview -> entry.open && entry.viewerReviewRequested
      PullsFilter.MergedOrClosed -> !entry.open
    }
  }
}

data class PullRequestSource(
  val environment: EnvironmentId,
  val page: PullRequestList,
  val online: Boolean,
  val projects: Map<ProjectId, String> = emptyMap(),
  val stale: Boolean = false,
)

data class PullRequestRow(
  val entry: PullRequestEntry,
  val online: Boolean,
  val stale: Boolean,
  val sources: List<PullRequestRef>,
  val linkedThreads: List<ThreadRef>,
)

internal fun List<PullRequestEntry>.newestEntries() = sortedByDescending { it.updatedAt }.distinctBy { it.key }

object PullRequestAggregator {
  fun rows(
    sources: List<PullRequestSource>,
    filter: PullRequestFilter = PullRequestFilter(),
    links: List<ThreadPullRequestLink> = emptyList(),
    filters: PullFilters = PullFilters(),
  ): List<PullRequestRow> {
    val selected = sources.filter { filter.computer == null || it.environment == filter.computer }
    val byKey = links.asSequence().filter { it.source != "stack-dismissed" }
      .groupBy { it.key.canonical }
    val coverage = coverage(selected)
    val scoped = filter.authored || filter.state == PullsFilter.NeedsReview || filters.involvement != PullInvolvement.All
    val groups = mutableMapOf<PullRequestKey, MutableList<Candidate>>()
    for (source in selected) {
      val failed = source.page.errors.mapTo(mutableSetOf()) { it.projectId }
      for (original in source.page.entries) {
        if (original.ref.environment != source.environment) continue
        val key = original.key
        val viewer = original.viewer ?: source.page.viewers[key.host]
        val entry = if (viewer != original.viewer) original.copy(viewer = viewer) else original
        val stale = source.stale || !source.online || entry.ref.projectId in failed
        val covered = coverage[key.repositoryKey]
        if (stale && covered != null && (!scoped || viewer?.lowercase() in covered)) continue
        if (!filter.matches(entry) || !filters.matches(entry)) continue
        groups.getOrPut(key) { mutableListOf() }.add(Candidate(entry, source.online, stale))
      }
    }
    val rows = groups.map { (key, candidates) ->
      candidates.sortWith(preference)
      val best = candidates.first()
      val refs = byKey[key].orEmpty().sortedWith(
        compareByDescending<ThreadPullRequestLink> { it.thread.environmentId == best.entry.ref.environment }
          .thenByDescending { it.reviewTarget }.thenByDescending { it.linkedAt }
          .thenBy { it.thread.environmentId.value }.thenBy { it.thread.threadId.value },
      ).map { it.thread }.distinct()
      PullRequestRow(best.entry, best.online, best.stale, candidates.map { it.entry.ref }.distinct(), refs)
    }
    val order = when (filter.sort) {
      PullsSort.Updated -> compareByDescending<PullRequestRow> { it.entry.updatedAt }
      PullsSort.Created -> compareByDescending { it.entry.createdAt }
      PullsSort.Oldest -> compareBy { it.entry.updatedAt }
    }
    return rows.sortedWith(order.thenBy { it.entry.key.repositoryKey }.thenBy { it.entry.key.number })
  }

  fun linkedThreads(threads: List<LinkedThread>, visible: (ThreadRef) -> Boolean = { true }): List<ThreadRef> =
    threads.filter { !it.archivedAt.isPresent && visible(it.ref) }
      .sortedBy { it.settled }.map { it.ref }.distinct()

  private data class Candidate(val entry: PullRequestEntry, val online: Boolean, val stale: Boolean)

  private val preference = compareBy<Candidate> { it.stale }.thenByDescending { it.online }
    .thenByDescending { it.entry.updatedAt }.thenBy { it.entry.ref.environment.value }.thenBy { it.entry.ref.projectId.value }

  private fun coverage(sources: List<PullRequestSource>): Map<String, Set<String>> {
    val covered = mutableMapOf<String, MutableSet<String>>()
    for (source in sources) {
      if (!source.online || source.stale) continue
      val page = source.page
      val failed = page.errors.mapTo(mutableSetOf()) { it.projectId }
      val projects = source.projects.mapNotNull { (id, canonical) ->
        val key = canonical.lowercase()
        if ('/' !in key) return@mapNotNull null
        val provider = page.providers.find { id in it.projectIds } ?: page.providers.find { it.host.equals(key.substringBefore('/'), true) }
        val host = provider?.host?.lowercase() ?: key.substringBefore('/')
        Triple(id, "${host}/${key.substringAfter('/')}", provider)
      }
      val failedKeys = projects.filter { it.first in failed }.mapTo(mutableSetOf()) { it.second }
      for ((_, key, provider) in projects) {
        if (provider?.configured != true || key in failedKeys) continue
        val viewers = covered.getOrPut(key) { mutableSetOf() }
        page.viewers[provider.host.lowercase()]?.let { viewers.add(it.lowercase()) }
      }
    }
    return covered
  }
}
